package com.circus.bot.stochastic;

import com.circus.bot.stochastic.ExactTransitionEngine.TransitionConfig;
import com.circus.bot.stochastic.ExactTransitionEngine.TransitionResult;
import com.circus.bot.stochastic.ExactTransitionEngine.WeightedOutcome;
import com.circus.bot.stochastic.HpThresholdAnalyzer.OutcomeGroup;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.Action;

import java.util.*;

/**
 * Adaptive Interval Expectiminimax search engine with Ballard's Star1 probability pruning,
 * exact canonical Transposition Table, HP-threshold state abstraction, AoE high-HP folding,
 * and strict optimality error bounds (Phases 4, 5, 6 -> Modes D & E).
 */
public final class IntervalExpectiminimax {
    private static final int MAX_FREE_ACTION_CHAIN = 4;
    private static final double PROOF_EPS = 1e-7;

    public enum SearchMode {
        /** Mode D: Interval Star1 Expectiminimax on full lossless transitions (no abstraction). */
        INTERVAL_LOSSLESS,
        /** Mode E: Interval Star1 Expectiminimax + HP-threshold abstraction + Adaptive Refinement. */
        INTERVAL_ADAPTIVE
    }

    public record RootActionReport(
            Action action,
            ValueInterval bounds,
            double heuristicValue,
            int rawPaths,
            int mergedOutcomes,
            int totalGroups,
            int refinedGroups,
            double unexpandedProbMass
    ) {}

    public record SearchReport(
            Action selectedAction,
            /** Whether optimal under the active transition model ({@link #modelFidelity}) at {@link #searchDepth}. */
            boolean provenOptimal,
            int searchDepth,
            ExactTransitionEngine.ModelFidelity modelFidelity,
            ValueInterval rootInterval,
            /** Strict upper bound on finite-depth optimality error under {@link #modelFidelity}: max(0, max_{a!=sel} U(a) - L(sel)). */
            double strictEpsilon,
            /** Heuristic point estimate of the selected action (distinct from strict bounds). */
            double heuristicValue,
            double remainingUnexpandedProbMass,
            int unrefinedGroups,
            int refinementSteps,
            long decisionNodes,
            long chanceTransitions,
            long rawPathsExpanded,
            long mergedOutcomesExpanded,
            long ttProbes,
            long ttHits,
            double elapsedMs,
            List<RootActionReport> actionReports
    ) {
        public double ttHitRate() {
            return ttProbes > 0 ? (double) ttHits / ttProbes : 0.0;
        }

        /** True ONLY when proven optimal under the exact unapproximated original game transition model. */
        public boolean isProvenExactGameOptimal() {
            return provenOptimal && modelFidelity == ExactTransitionEngine.ModelFidelity.EXACT_GAME;
        }
    }

    private record TtKey(
            CanonicalStateKey stateKey,
            int depth,
            int myTeam,
            ExactTransitionEngine.ModelFidelity fidelity
    ) {}

    private static final class RootActionNode {
        final Action action;
        final int rawPaths;
        final int mergedOutcomes;
        final double bonusSign;
        final List<OutcomeGroup> groups;
        ValueInterval bounds;
        double heuristicValue;
        double unexpandedProbMass;
        int unrefinedCount;

        RootActionNode(Action action, int rawPaths, int mergedOutcomes, double bonusSign, List<OutcomeGroup> groups) {
            this.action = action;
            this.rawPaths = rawPaths;
            this.mergedOutcomes = mergedOutcomes;
            this.bonusSign = bonusSign;
            this.groups = groups;
            recompute();
        }

        void recompute() {
            double lo = 0.0;
            double hi = 0.0;
            double heur = 0.0;
            double unexp = 0.0;
            int unref = 0;
            for (int i = 0, n = groups.size(); i < n; i++) {
                OutcomeGroup g = groups.get(i);
                double bonus = bonusSign * g.avgFoldedAoeBonus;
                lo += g.totalProbability * (g.bounds.lower() + bonus);
                hi += g.totalProbability * (g.bounds.upper() + bonus);
                heur += g.totalProbability * (g.heuristicValue + bonus);
                if (!g.refined) {
                    unexp += g.totalProbability;
                    unref++;
                }
            }
            this.bounds = new ValueInterval(lo, hi);
            this.heuristicValue = heur;
            this.unexpandedProbMass = unexp;
            this.unrefinedCount = unref;
        }
    }

    private final LeafEvaluator evaluator;
    private final ExactTransitionEngine transitionEngine;
    private final TransitionConfig transitionConfig;
    private final SearchMode mode;
    private final Map<TtKey, ValueInterval> tt = new HashMap<>(1 << 16);

    private long deadlineNs;
    private long maxDecisionNodes; // <= 0 means wall-clock mode; > 0 means deterministic node budget!
    private boolean timeUp;
    private long decisionNodes;
    private long chanceTransitions;
    private long rawPathsExpanded;
    private long mergedOutcomesExpanded;
    private long ttProbes;
    private long ttHits;
    private int refinementSteps;

    public IntervalExpectiminimax(LeafEvaluator evaluator, TransitionConfig transitionConfig, SearchMode mode) {
        this.evaluator = Objects.requireNonNull(evaluator);
        this.transitionEngine = new ExactTransitionEngine();
        this.transitionConfig = Objects.requireNonNull(transitionConfig);
        this.mode = Objects.requireNonNull(mode);
    }

    public SearchReport search(ArenaEngine engine, int myTeam, int depth, long timeBudgetMs) {
        return search(engine, myTeam, depth, timeBudgetMs, 0L);
    }

    public SearchReport search(ArenaEngine engine, int myTeam, int depth, long timeBudgetMs, long maxDecisionNodes) {
        long t0 = System.nanoTime();
        this.tt.clear();
        this.maxDecisionNodes = maxDecisionNodes;
        this.deadlineNs = (maxDecisionNodes <= 0L && timeBudgetMs > 0)
                ? (t0 + timeBudgetMs * 1_000_000L) : Long.MAX_VALUE;
        this.timeUp = false;
        this.decisionNodes = 0;
        this.chanceTransitions = 0;
        this.rawPathsExpanded = 0;
        this.mergedOutcomesExpanded = 0;
        this.ttProbes = 0;
        this.ttHits = 0;
        this.refinementSteps = 0;

        if (engine.state.finished || depth <= 0) {
            double v = evaluator.evaluate(engine, myTeam);
            return new SearchReport(null, true, depth, transitionConfig.modelFidelity(), ValueInterval.exact(v), 0.0, v,
                    0.0, 0, 0, 1, 0, 0, 0, 0, 0, (System.nanoTime() - t0) / 1_000_000.0, List.of());
        }

        int activeTeam = engine.state.activeTeam;
        boolean maximizing = (activeTeam == myTeam);
        List<Action> legal = engine.getLegalActions(activeTeam);
        if (legal.isEmpty()) {
            double v = evaluator.evaluate(engine, myTeam);
            return new SearchReport(null, true, depth, transitionConfig.modelFidelity(), ValueInterval.exact(v), 0.0, v,
                    0.0, 0, 0, 1, 0, 0, 0, 0, 0, (System.nanoTime() - t0) / 1_000_000.0, List.of());
        }

        decisionNodes++;
        double bonusSign = maximizing ? 1.0 : -1.0;

        // 1. Expand ALL legal root actions (100% action coverage, zero silent beam drops!)
        List<RootActionNode> rootNodes = new ArrayList<>(legal.size());
        for (int i = 0, n = legal.size(); i < n; i++) {
            Action act = legal.get(i);
            TransitionResult tr = transitionEngine.expand(engine, act, transitionConfig);
            chanceTransitions++;
            rawPathsExpanded += tr.rawPaths();
            mergedOutcomesExpanded += tr.mergedOutcomes();

            List<OutcomeGroup> groups;
            if (mode == SearchMode.INTERVAL_ADAPTIVE) {
                groups = HpThresholdAnalyzer.groupOutcomes(engine, tr.outcomes(), myTeam, depth - 1, evaluator);
            } else {
                // Mode D (lossless): each merged outcome is its own singleton group
                groups = new ArrayList<>(tr.outcomes().size());
                for (WeightedOutcome o : tr.outcomes()) {
                    boolean isFree = o.engine().state.lockedActorUid != null;
                    int nextD = isFree ? depth : (depth - 1);
                    ValueInterval initB = evaluator.provableBounds(o.engine(), myTeam, nextD);
                    double heur = evaluator.evaluate(o.engine(), myTeam);
                    groups.add(new OutcomeGroup(List.of(o), o.probability(), o.foldedAoeBonusForActor(), true, initB, heur));
                }
            }
            rootNodes.add(new RootActionNode(act, tr.rawPaths(), tr.mergedOutcomes(), bonusSign, groups));
        }

        // Order root actions by heuristic 1-ply value so the likely best action is refined first!
        rootNodes.sort((a, b) -> maximizing
                ? Double.compare(b.heuristicValue, a.heuristicValue)
                : Double.compare(a.heuristicValue, b.heuristicValue));

        // 2. Adaptive Refinement / Best-First Branch-and-Bound loop
        boolean proven = false;
        while (!checkTimeUp()) {
            // Check strict optimality condition
            RootActionNode leader = selectBestBoundLeader(rootNodes, maximizing);
            if (isStrictlyProvenOptimal(rootNodes, leader, maximizing)) {
                proven = true;
                break;
            }

            // Pick highest-priority unrefined OutcomeGroup among competitive root actions
            RootActionNode targetAction = null;
            OutcomeGroup targetGroup = null;
            double bestPriority = -1.0;

            double cutoff = maximizing ? leader.bounds.lower() : leader.bounds.upper();

            for (int i = 0, n = rootNodes.size(); i < n; i++) {
                RootActionNode rn = rootNodes.get(i);
                if (rn.unrefinedCount == 0) continue;
                // Safe pruning: skip actions already strictly dominated by leader!
                if (maximizing && rn.bounds.upper() <= cutoff + PROOF_EPS && rn != leader) continue;
                if (!maximizing && rn.bounds.lower() >= cutoff - PROOF_EPS && rn != leader) continue;

                double actionWeight = (rn == leader) ? 1.6 : 1.0;
                for (int j = 0, gn = rn.groups.size(); j < gn; j++) {
                    OutcomeGroup g = rn.groups.get(j);
                    if (g.refined) continue;
                    double structBoost = g.structural ? 1.35 : 1.0;
                    double costDiscount = 1.0 / (1.0 + 0.15 * (g.members.size() - 1));
                    double prio = g.totalProbability * g.bounds.width() * actionWeight * structBoost * costDiscount;
                    if (prio > bestPriority) {
                        bestPriority = prio;
                        targetAction = rn;
                        targetGroup = g;
                    }
                }
            }

            if (targetGroup == null) {
                // All competitive groups refined!
                proven = isStrictlyProvenOptimal(rootNodes, selectBestBoundLeader(rootNodes, maximizing), maximizing);
                break;
            }

            // Refine targetGroup by evaluating its concrete member states at depth-1 with Star1!
            refineGroup(targetAction, targetGroup, leader, maximizing, myTeam, depth);
            targetAction.recompute();
            refinementSteps++;
        }

        // Re-check optimality after final refinement
        RootActionNode boundLeader = selectBestBoundLeader(rootNodes, maximizing);
        if (!proven) {
            proven = isStrictlyProvenOptimal(rootNodes, boundLeader, maximizing);
        }

        // Choose selected action: if proven optimal use boundLeader; otherwise pick highest heuristic
        // among competitive actions (with tie-break on tighter lower/upper bound)
        RootActionNode selected = proven ? boundLeader : selectBestHeuristicCompetitive(rootNodes, boundLeader, maximizing);

        // Compute strict optimality error upper bound epsilon
        double strictEpsilon = computeStrictEpsilon(rootNodes, selected, maximizing);
        ValueInterval rootInterval = computeRootInterval(rootNodes, maximizing);

        double remProb = 0.0;
        int unrefGroups = 0;
        List<RootActionReport> reports = new ArrayList<>(rootNodes.size());
        for (RootActionNode rn : rootNodes) {
            remProb += rn.unexpandedProbMass;
            unrefGroups += rn.unrefinedCount;
            reports.add(new RootActionReport(
                    rn.action, rn.bounds, rn.heuristicValue,
                    rn.rawPaths, rn.mergedOutcomes,
                    rn.groups.size(), rn.groups.size() - rn.unrefinedCount,
                    rn.unexpandedProbMass
            ));
        }

        // Sort reports by heuristic value for clear diagnostics
        reports.sort((a, b) -> maximizing
                ? Double.compare(b.heuristicValue(), a.heuristicValue())
                : Double.compare(a.heuristicValue(), b.heuristicValue()));

        double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
        return new SearchReport(
                selected.action,
                proven,
                depth,
                transitionConfig.modelFidelity(),
                rootInterval,
                strictEpsilon,
                selected.heuristicValue,
                remProb,
                unrefGroups,
                refinementSteps,
                decisionNodes,
                chanceTransitions,
                rawPathsExpanded,
                mergedOutcomesExpanded,
                ttProbes,
                ttHits,
                elapsedMs,
                reports
        );
    }

    private void refineGroup(
            RootActionNode actionNode,
            OutcomeGroup group,
            RootActionNode leader,
            boolean rootMax,
            int myTeam,
            int rootDepth
    ) {
        // Compute tight Star1 aspiration window for this group relative to the root cutoff
        double loSum = 0.0;
        double hiSum = 0.0;
        double heurSum = 0.0;
        boolean allComplete = true;

        for (int i = 0, n = group.members.size(); i < n; i++) {
            WeightedOutcome m = group.members.get(i);
            boolean isFree = m.engine().state.lockedActorUid != null;
            int nextDepth = isFree ? rootDepth : (rootDepth - 1);
            int nextFree = isFree ? 1 : 0;

            ValueInterval iv;
            if (checkTimeUp()) {
                iv = evaluator.provableBounds(m.engine(), myTeam, nextDepth);
                allComplete = false;
            } else {
                // Use full Star1 alpha-beta bounds at child decision node
                ValueInterval childBounds = evaluator.provableBounds(m.engine(), myTeam, nextDepth);
                iv = evalDecisionInterval(
                        m.engine(), m.key(), myTeam, nextDepth, nextFree,
                        childBounds.lower(), childBounds.upper()
                );
                if (timeUp) allComplete = false;
            }
            double w = m.probability() / Math.max(1e-15, group.totalProbability);
            loSum += w * iv.lower();
            hiSum += w * iv.upper();
            heurSum += w * iv.midpoint();
            if (allComplete) group.refinedMembersCount = i + 1;
        }

        group.bounds = new ValueInterval(loSum, hiSum);
        group.heuristicValue = heurSum;
        if (allComplete) {
            group.refined = true;
        }
    }

    /**
     * Star1 Interval Expectiminimax decision node evaluation with TT bound intersection.
     * Returns a provably valid {@link ValueInterval} guaranteed to contain the true finite-depth
     * value; when search completes without timeout and without cutoff, {@code lower == upper}.
     */
    private ValueInterval evalDecisionInterval(
            ArenaEngine engine,
            CanonicalStateKey key,
            int myTeam,
            int depth,
            int freeChain,
            double alpha,
            double beta
    ) {
        if (depth <= 0 || engine.state.finished) {
            return ValueInterval.exact(evaluator.evaluate(engine, myTeam));
        }

        TtKey ttKey = new TtKey(key, depth, myTeam, transitionConfig.modelFidelity());
        ttProbes++;
        ValueInterval cached = tt.get(ttKey);
        if (cached != null) {
            ttHits++;
            if (cached.isExact() || cached.lower() >= beta - PROOF_EPS || cached.upper() <= alpha + PROOF_EPS) {
                return cached;
            }
            if (cached.lower() > alpha) alpha = cached.lower();
            if (cached.upper() < beta) beta = cached.upper();
        }

        if (checkTimeUp()) {
            return cached != null ? cached : evaluator.provableBounds(engine, myTeam, depth);
        }

        decisionNodes++;
        int activeTeam = engine.state.activeTeam;
        boolean maximizing = (activeTeam == myTeam);
        List<Action> legal = orderActionsForPruning(engine, engine.getLegalActions(activeTeam));
        if (legal.isEmpty()) {
            ValueInterval exact = ValueInterval.exact(evaluator.evaluate(engine, myTeam));
            tt.put(ttKey, exact);
            return exact;
        }

        double nodeLower;
        double nodeUpper;

        if (maximizing) {
            nodeLower = Double.NEGATIVE_INFINITY;
            nodeUpper = Double.NEGATIVE_INFINITY;
            for (int i = 0, n = legal.size(); i < n; i++) {
                if (checkTimeUp()) {
                    ValueInterval fallback = evaluator.provableBounds(engine, myTeam, depth);
                    nodeLower = Math.max(nodeLower, fallback.lower());
                    nodeUpper = Math.max(nodeUpper, fallback.upper());
                    break;
                }
                Action act = legal.get(i);
                ValueInterval q = evalChanceStar1(engine, act, activeTeam, myTeam, depth, freeChain, alpha, beta);
                if (q.lower() > nodeLower) nodeLower = q.lower();
                if (q.upper() > nodeUpper) nodeUpper = q.upper();
                if (nodeLower > alpha) alpha = nodeLower;
                if (alpha >= beta - PROOF_EPS) {
                    // Beta cutoff: true value is >= nodeLower, upper bounded by provable node bound
                    ValueInterval pb = evaluator.provableBounds(engine, myTeam, depth);
                    nodeUpper = Math.max(nodeLower, pb.upper());
                    break;
                }
            }
        } else {
            nodeLower = Double.POSITIVE_INFINITY;
            nodeUpper = Double.POSITIVE_INFINITY;
            for (int i = 0, n = legal.size(); i < n; i++) {
                if (checkTimeUp()) {
                    ValueInterval fallback = evaluator.provableBounds(engine, myTeam, depth);
                    nodeLower = Math.min(nodeLower, fallback.lower());
                    nodeUpper = Math.min(nodeUpper, fallback.upper());
                    break;
                }
                Action act = legal.get(i);
                ValueInterval q = evalChanceStar1(engine, act, activeTeam, myTeam, depth, freeChain, alpha, beta);
                if (q.lower() < nodeLower) nodeLower = q.lower();
                if (q.upper() < nodeUpper) nodeUpper = q.upper();
                if (nodeUpper < beta) beta = nodeUpper;
                if (alpha >= beta - PROOF_EPS) {
                    // Alpha cutoff: true value is <= nodeUpper, lower bounded by provable node bound
                    ValueInterval pb = evaluator.provableBounds(engine, myTeam, depth);
                    nodeLower = Math.min(nodeUpper, pb.lower());
                    break;
                }
            }
        }

        ValueInterval res = new ValueInterval(nodeLower, nodeUpper);
        if (cached != null) {
            res = cached.intersect(res);
        }
        if (!timeUp) {
            tt.put(ttKey, res);
        }
        return res;
    }

    /**
     * Ballard's Star1 probability-weighted interval pruning at a chance node.
     */
    private ValueInterval evalChanceStar1(
            ArenaEngine engine,
            Action act,
            int actorTeam,
            int myTeam,
            int depth,
            int freeChain,
            double alpha,
            double beta
    ) {
        TransitionResult tr = transitionEngine.expand(engine, act, transitionConfig);
        chanceTransitions++;
        rawPathsExpanded += tr.rawPaths();
        mergedOutcomesExpanded += tr.mergedOutcomes();

        List<WeightedOutcome> outs = tr.outcomes();
        int n = outs.size();
        double bonusSign = (actorTeam == myTeam) ? 1.0 : -1.0;

        // Precompute conservative provable bounds for each outcome to power Star1 pruning!
        double[] childLo = new double[n];
        double[] childHi = new double[n];
        double remLoSum = 0.0;
        double remHiSum = 0.0;

        for (int i = 0; i < n; i++) {
            WeightedOutcome o = outs.get(i);
            boolean isFree = o.engine().state.lockedActorUid != null && freeChain < MAX_FREE_ACTION_CHAIN;
            int nextD = isFree ? depth : (depth - 1);
            ValueInterval pb = evaluator.provableBounds(o.engine(), myTeam, nextD);
            double b = bonusSign * o.foldedAoeBonusForActor();
            childLo[i] = pb.lower() + b;
            childHi[i] = pb.upper() + b;
            remLoSum += o.probability() * childLo[i];
            remHiSum += o.probability() * childHi[i];
        }

        double accLo = 0.0;
        double accHi = 0.0;

        for (int i = 0; i < n; i++) {
            WeightedOutcome o = outs.get(i);
            double p = o.probability();
            remLoSum -= p * childLo[i];
            remHiSum -= p * childHi[i];

            // Star1 cutoff check BEFORE recursing into child i!
            if (accLo + p * childLo[i] + remLoSum >= beta - PROOF_EPS) {
                return new ValueInterval(accLo + p * childLo[i] + remLoSum, accHi + p * childHi[i] + remHiSum);
            }
            if (accHi + p * childHi[i] + remHiSum <= alpha + PROOF_EPS) {
                return new ValueInterval(accLo + p * childLo[i] + remLoSum, accHi + p * childHi[i] + remHiSum);
            }

            if (checkTimeUp()) {
                return new ValueInterval(accLo + p * childLo[i] + remLoSum, accHi + p * childHi[i] + remHiSum);
            }

            // Star1 tightened [A_i, B_i] window for outcome i:
            double b = bonusSign * o.foldedAoeBonusForActor();
            double aI = Math.max(childLo[i] - b, (alpha - accHi - remHiSum) / p - b);
            double bI = Math.min(childHi[i] - b, (beta - accLo - remLoSum) / p - b);

            boolean isFree = o.engine().state.lockedActorUid != null && freeChain < MAX_FREE_ACTION_CHAIN;
            int nextD = isFree ? depth : (depth - 1);
            int nextFree = isFree ? (freeChain + 1) : 0;

            ValueInterval exactChild = evalDecisionInterval(o.engine(), o.key(), myTeam, nextD, nextFree, aI, bI);
            accLo += p * (exactChild.lower() + b);
            accHi += p * (exactChild.upper() + b);
        }

        return new ValueInterval(accLo, accHi);
    }

    private static RootActionNode selectBestBoundLeader(List<RootActionNode> nodes, boolean maximizing) {
        RootActionNode best = nodes.get(0);
        for (int i = 1, n = nodes.size(); i < n; i++) {
            RootActionNode c = nodes.get(i);
            if (maximizing) {
                if (c.bounds.lower() > best.bounds.lower()
                        || (Math.abs(c.bounds.lower() - best.bounds.lower()) <= PROOF_EPS && c.bounds.upper() > best.bounds.upper())) {
                    best = c;
                }
            } else {
                if (c.bounds.upper() < best.bounds.upper()
                        || (Math.abs(c.bounds.upper() - best.bounds.upper()) <= PROOF_EPS && c.bounds.lower() < best.bounds.lower())) {
                    best = c;
                }
            }
        }
        return best;
    }

    private static boolean isStrictlyProvenOptimal(List<RootActionNode> nodes, RootActionNode candidate, boolean maximizing) {
        for (int i = 0, n = nodes.size(); i < n; i++) {
            RootActionNode other = nodes.get(i);
            if (other == candidate) continue;
            if (maximizing) {
                if (candidate.bounds.lower() < other.bounds.upper() - PROOF_EPS) return false;
            } else {
                if (candidate.bounds.upper() > other.bounds.lower() + PROOF_EPS) return false;
            }
        }
        return true;
    }

    private static RootActionNode selectBestHeuristicCompetitive(
            List<RootActionNode> nodes,
            RootActionNode leader,
            boolean maximizing
    ) {
        double cutoff = maximizing ? leader.bounds.lower() : leader.bounds.upper();
        RootActionNode best = leader;
        for (int i = 0, n = nodes.size(); i < n; i++) {
            RootActionNode c = nodes.get(i);
            if (maximizing && c.bounds.upper() <= cutoff + PROOF_EPS && c != leader) continue;
            if (!maximizing && c.bounds.lower() >= cutoff - PROOF_EPS && c != leader) continue;
            if (maximizing) {
                if (c.heuristicValue > best.heuristicValue) best = c;
            } else {
                if (c.heuristicValue < best.heuristicValue) best = c;
            }
        }
        return best;
    }

    private static double computeStrictEpsilon(List<RootActionNode> nodes, RootActionNode selected, boolean maximizing) {
        if (nodes.size() <= 1) return 0.0;
        if (maximizing) {
            double maxOtherU = Double.NEGATIVE_INFINITY;
            for (RootActionNode n : nodes) {
                if (n != selected && n.bounds.upper() > maxOtherU) maxOtherU = n.bounds.upper();
            }
            return Math.max(0.0, maxOtherU - selected.bounds.lower());
        } else {
            double minOtherL = Double.POSITIVE_INFINITY;
            for (RootActionNode n : nodes) {
                if (n != selected && n.bounds.lower() < minOtherL) minOtherL = n.bounds.lower();
            }
            return Math.max(0.0, selected.bounds.upper() - minOtherL);
        }
    }

    private static ValueInterval computeRootInterval(List<RootActionNode> nodes, boolean maximizing) {
        if (maximizing) {
            double lo = Double.NEGATIVE_INFINITY;
            double hi = Double.NEGATIVE_INFINITY;
            for (RootActionNode n : nodes) {
                if (n.bounds.lower() > lo) lo = n.bounds.lower();
                if (n.bounds.upper() > hi) hi = n.bounds.upper();
            }
            return new ValueInterval(lo, hi);
        } else {
            double lo = Double.POSITIVE_INFINITY;
            double hi = Double.POSITIVE_INFINITY;
            for (RootActionNode n : nodes) {
                if (n.bounds.lower() < lo) lo = n.bounds.lower();
                if (n.bounds.upper() < hi) hi = n.bounds.upper();
            }
            return new ValueInterval(lo, hi);
        }
    }

    /**
     * Lossless move ordering for Star1 alpha-beta pruning: prioritizes Death's Door executes,
     * low-HP attacks, stuns, and skills ahead of moves/passes so cutoffs occur much earlier
     * without dropping any legal action.
     */
    private static List<Action> orderActionsForPruning(ArenaEngine engine, List<Action> legal) {
        if (legal.size() <= 2) return legal;
        List<Action> ordered = new ArrayList<>(legal);
        ordered.sort((a, b) -> Integer.compare(actionOrderScore(engine, b), actionOrderScore(engine, a)));
        return ordered;
    }

    private static int actionOrderScore(ArenaEngine engine, Action a) {
        if ("PASS".equals(a.kind)) return -100;
        if ("MOVE".equals(a.kind)) return -50;
        if (!"SKILL".equals(a.kind)) return 0;
        var actor = engine.findUnit(a.actorUid);
        if (actor == null) return 0;
        var sdef = actor.heroDef.getSkill(a.skillId);
        if (sdef == null) return 0;
        int score = 10;
        if (sdef.isTransform) return 40;
        if (sdef.isAttack) {
            score += 20;
            if (sdef.stunChance > 0) score += 35;
            if (sdef.isFinale) score += 50;
            for (int i = 0, n = a.targetUids.size(); i < n; i++) {
                var t = engine.findUnit(a.targetUids.get(i));
                if (t == null || !t.alive || t.isCorpse) continue;
                if (t.atDeathsDoor && t.hp <= 0) score += 120;
                else if (t.hp <= 12) score += 60;
                else if (t.hp <= 22) score += 25;
            }
        } else if (sdef.healMax > 0 || sdef.healPct > 0) {
            for (int i = 0, n = a.targetUids.size(); i < n; i++) {
                var t = engine.findUnit(a.targetUids.get(i));
                if (t != null && t.alive && !t.isCorpse && (t.atDeathsDoor || t.hp < t.maxHp / 2)) {
                    score += 80;
                }
            }
        }
        return score;
    }

    private boolean checkTimeUp() {
        if (timeUp) return true;
        if (maxDecisionNodes > 0L) {
            if (decisionNodes >= maxDecisionNodes) {
                timeUp = true;
                return true;
            }
            return false;
        }
        if (deadlineNs != Long.MAX_VALUE && (decisionNodes & 15L) == 0L) {
            if (System.nanoTime() >= deadlineNs) {
                timeUp = true;
                return true;
            }
        }
        return false;
    }
}
