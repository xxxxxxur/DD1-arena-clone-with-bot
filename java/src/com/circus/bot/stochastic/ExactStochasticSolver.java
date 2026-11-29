package com.circus.bot.stochastic;

import com.circus.bot.stochastic.ExactTransitionEngine.TransitionConfig;
import com.circus.bot.stochastic.ExactTransitionEngine.TransitionResult;
import com.circus.bot.stochastic.ExactTransitionEngine.WeightedOutcome;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.Action;

import java.util.*;

/**
 * Exact finite-depth Expectiminimax reference solver (Mode C).
 *
 * Guarantees:
 * - Complete legal action coverage at every node (no fixed beam width, no LMR).
 * - Exact probability transitions via {@link ExactTransitionEngine} (no expected-damage
 *   substitution, no single Monte Carlo rollout, no root static prior mixing).
 * - Correct MAX/MIN node assignment by {@code engine.state.activeTeam == myTeam}.
 * - Proper free-action handling ({@code lockedActorUid != null} does not consume a ply,
 *   guarded against recursion cycles).
 * - Lossless identical-state merging + exact Transposition Table reuse.
 */
public final class ExactStochasticSolver {
    private static final int MAX_FREE_ACTION_CHAIN = 4;

    public record ActionValue(Action action, double value, int rawPaths, int mergedOutcomes) {}

    public record SolveResult(
            Action bestAction,
            double rootValue,
            List<ActionValue> actionValues,
            int depth,
            long decisionNodes,
            long chanceTransitions,
            long rawPathsExpanded,
            long mergedOutcomesExpanded,
            long ttHits,
            double elapsedMs,
            boolean completed
    ) {}

    private record TtKey(CanonicalStateKey stateKey, int depth, int myTeam) {}

    private final LeafEvaluator evaluator;
    private final ExactTransitionEngine transitionEngine;
    private final TransitionConfig transitionConfig;
    private final Map<TtKey, Double> tt = new HashMap<>(1 << 16);

    private long decisionNodes;
    private long chanceTransitions;
    private long rawPathsExpanded;
    private long mergedOutcomesExpanded;
    private long ttHits;
    private long deadlineNs;
    private boolean timedOut;

    public ExactStochasticSolver(LeafEvaluator evaluator) {
        this(evaluator, TransitionConfig.EXACT);
    }

    public ExactStochasticSolver(LeafEvaluator evaluator, TransitionConfig transitionConfig) {
        this.evaluator = Objects.requireNonNull(evaluator);
        this.transitionEngine = new ExactTransitionEngine();
        this.transitionConfig = Objects.requireNonNull(transitionConfig);
    }

    /**
     * Solve {@code engine} from {@code myTeam}'s perspective to exact finite depth {@code depth}
     * (with optional wall-clock timeout in ms; pass {@code <= 0} for unlimited offline solving).
     */
    public SolveResult solve(ArenaEngine engine, int myTeam, int depth, long maxTimeMs) {
        long t0 = System.nanoTime();
        this.tt.clear();
        this.decisionNodes = 0;
        this.chanceTransitions = 0;
        this.rawPathsExpanded = 0;
        this.mergedOutcomesExpanded = 0;
        this.ttHits = 0;
        this.timedOut = false;
        this.deadlineNs = maxTimeMs > 0 ? (t0 + maxTimeMs * 1_000_000L) : Long.MAX_VALUE;

        if (engine.state.finished || depth <= 0) {
            double v = evaluator.evaluate(engine, myTeam);
            return new SolveResult(null, v, List.of(), depth, 1, 0, 0, 0, 0,
                    (System.nanoTime() - t0) / 1_000_000.0, true);
        }

        int activeTeam = engine.state.activeTeam;
        boolean maximizing = (activeTeam == myTeam);
        List<Action> legal = engine.getLegalActions(activeTeam);
        if (legal.isEmpty()) {
            double v = evaluator.evaluate(engine, myTeam);
            return new SolveResult(null, v, List.of(), depth, 1, 0, 0, 0, 0,
                    (System.nanoTime() - t0) / 1_000_000.0, true);
        }

        decisionNodes++;
        List<ActionValue> results = new ArrayList<>(legal.size());
        Action bestAction = legal.get(0);
        double bestVal = maximizing ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;

        for (Action act : legal) {
            if (checkTimeout()) break;
            TransitionResult tr = transitionEngine.expand(engine, act, transitionConfig);
            chanceTransitions++;
            rawPathsExpanded += tr.rawPaths();
            mergedOutcomesExpanded += tr.mergedOutcomes();

            double q = evalChance(tr, activeTeam, myTeam, depth, 0);
            results.add(new ActionValue(act, q, tr.rawPaths(), tr.mergedOutcomes()));

            if (maximizing) {
                if (q > bestVal) {
                    bestVal = q;
                    bestAction = act;
                }
            } else {
                if (q < bestVal) {
                    bestVal = q;
                    bestAction = act;
                }
            }
        }

        results.sort((a, b) -> maximizing
                ? Double.compare(b.value(), a.value())
                : Double.compare(a.value(), b.value()));

        double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
        return new SolveResult(
                bestAction, bestVal, results, depth,
                decisionNodes, chanceTransitions, rawPathsExpanded, mergedOutcomesExpanded, ttHits,
                elapsedMs, !timedOut
        );
    }

    private double evalChance(TransitionResult tr, int actorTeam, int myTeam, int depth, int freeChain) {
        double sum = 0.0;
        double bonusSign = (actorTeam == myTeam) ? 1.0 : -1.0;
        List<WeightedOutcome> outs = tr.outcomes();
        for (int i = 0, n = outs.size(); i < n; i++) {
            if (checkTimeout()) break;
            WeightedOutcome o = outs.get(i);
            ArenaEngine next = o.engine();
            boolean isFreeFollowup = next.state.lockedActorUid != null && freeChain < MAX_FREE_ACTION_CHAIN;
            int nextDepth = isFreeFollowup ? depth : (depth - 1);
            int nextFree = isFreeFollowup ? (freeChain + 1) : 0;
            double v = evalDecision(next, o.key(), myTeam, nextDepth, nextFree);
            sum += o.probability() * (v + bonusSign * o.foldedAoeBonusForActor());
        }
        return sum;
    }

    private double evalDecision(ArenaEngine engine, CanonicalStateKey key, int myTeam, int depth, int freeChain) {
        if (depth <= 0 || engine.state.finished) {
            return evaluator.evaluate(engine, myTeam);
        }
        TtKey ttKey = new TtKey(key, depth, myTeam);
        Double cached = tt.get(ttKey);
        if (cached != null) {
            ttHits++;
            return cached;
        }

        decisionNodes++;
        int activeTeam = engine.state.activeTeam;
        boolean maximizing = (activeTeam == myTeam);
        List<Action> legal = engine.getLegalActions(activeTeam);
        if (legal.isEmpty()) {
            double v = evaluator.evaluate(engine, myTeam);
            tt.put(ttKey, v);
            return v;
        }

        double best = maximizing ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        for (int i = 0, n = legal.size(); i < n; i++) {
            if (checkTimeout()) break;
            Action act = legal.get(i);
            TransitionResult tr = transitionEngine.expand(engine, act, transitionConfig);
            chanceTransitions++;
            rawPathsExpanded += tr.rawPaths();
            mergedOutcomesExpanded += tr.mergedOutcomes();

            double q = evalChance(tr, activeTeam, myTeam, depth, freeChain);
            if (maximizing) {
                if (q > best) best = q;
            } else {
                if (q < best) best = q;
            }
        }

        if (!timedOut) {
            tt.put(ttKey, best);
        }
        return best;
    }

    private boolean checkTimeout() {
        if (timedOut) return true;
        if (deadlineNs != Long.MAX_VALUE && (decisionNodes & 31L) == 0L) {
            if (System.nanoTime() >= deadlineNs) {
                timedOut = true;
                return true;
            }
        }
        return false;
    }
}
