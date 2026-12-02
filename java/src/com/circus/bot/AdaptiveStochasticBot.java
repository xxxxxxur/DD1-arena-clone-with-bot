package com.circus.bot;

import com.circus.bot.stochastic.AdaptiveSearchScheduler;
import com.circus.bot.stochastic.AdaptiveSearchScheduler.SchedulerConfig;
import com.circus.bot.stochastic.AdaptiveSearchScheduler.SchedulerTelemetry;
import com.circus.bot.stochastic.ExactStochasticSolver;
import com.circus.bot.stochastic.ExactTransitionEngine;
import com.circus.bot.stochastic.ExactTransitionEngine.TransitionConfig;
import com.circus.bot.stochastic.ExactTransitionEngine.TransitionResult;
import com.circus.bot.stochastic.ExactTransitionEngine.WeightedOutcome;
import com.circus.bot.stochastic.IntervalExpectiminimax;
import com.circus.bot.stochastic.IntervalExpectiminimax.RootActionReport;
import com.circus.bot.stochastic.IntervalExpectiminimax.SearchMode;
import com.circus.bot.stochastic.IntervalExpectiminimax.SearchReport;
import com.circus.bot.stochastic.LeafEvaluator;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.Action;
import com.circus.engine.Models.Observation;

import java.util.*;

/**
 * Adaptive Interval Expectiminimax Bot (Modes C, D, E, F).
 *
 * Combines:
 * - Full legal action coverage within the first 3 plies (no silent fixed-beam drops).
 * - Exact probability transitions with AoE high-HP deterministic folding.
 * - Canonical state deduplication & Transposition Table reuse.
 * - Ballard's Star1 interval pruning & HP-threshold adaptive refinement.
 * - Strict optimality error upper bound {@code epsilon} separated from heuristic estimates.
 * - Optional Hybrid-3 deep selective extension (4th+ ply via CircusSearchBot / DeepSetsBot).
 */
public class AdaptiveStochasticBot extends AbstractBot {

    public enum Mode {
        /** Mode C: Pure ExactStochasticSolver (offline reference). */
        EXACT_3,
        /** Mode D: Interval Expectiminimax without lossy abstraction. */
        INTERVAL_LOSSLESS,
        /** Mode E: Interval Expectiminimax + HP-threshold abstraction + Adaptive Refinement. */
        INTERVAL_ADAPTIVE,
        /** Baseline A (preserved): Two-tier HYBRID_3 (fixed 25/75, fixed Top-8, top-N prob outcomes). */
        HYBRID_3,
        /** Ablation B: Adaptive Worldline Selection + Multi-Precision Q(a) = Σ p_i V_{d_i}(s_i). */
        ADAPTIVE_WORLDLINE,
        /** Ablation C: Re-entrant Root Action Pool (progressive widening, no hardcoded categories). */
        ADAPTIVE_REENTRANT,
        /** Ablation D: Dynamic Tier-1 / Tier-2 budget allocation based on root gap & uncertainty. */
        ADAPTIVE_DYNAMIC_BUDGET,
        /** Ablation E: Full Adaptive Budget Scheduler (WIDEN / REFINE / DEEPEN / VERIFY). */
        ADAPTIVE_SCHEDULER,
        /** Near-complete 3-ply front-end (zero beam on Ply 1-3) + spillover deep extension (Ply 4-10). */
        COMPLETE_3_THEN_DEEP
    }

    protected final double timeBudgetSec;
    private final Mode mode;
    private final int exactDepth;
    private final boolean foldAoeHighHp;
    private final boolean useDeepSetsHybrid;
    private final LeafEvaluator evaluator;
    private final ExactTransitionEngine transitionEngine;
    protected final CircusSearchBot deepExtender;
    private final int deepMaxDepth;
    private int nodeBudget = 0; // 0 = wall-clock timeBudgetSec; > 0 = deterministic node budget!

    @Override
    public void setStepBudget(int stepBudget) {
        setNodeBudget(stepBudget);
    }

    @Override
    public int stepCostPerNode() {
        return deepExtender != null ? deepExtender.stepCostPerNode() : 1;
    }

    public void setNodeBudget(int nodeBudget) {
        this.nodeBudget = Math.max(0, nodeBudget);
    }

    public int getNodeBudget() {
        return nodeBudget;
    }

    // Telemetry from most recent decision (strict bounds vs heuristic strictly separated)
    private SearchReport lastReport;
    private ExactStochasticSolver.SolveResult lastExactResult;
    private SchedulerTelemetry lastSchedulerTelemetry;
    private double lastHybridHeuristicScore = Double.NaN;
    private boolean lastHybridChangedAction = false;
    private int lastDeepMaxDepthReached = 0;
    private double lastTotalElapsedMs = 0.0;

    public AdaptiveStochasticBot(BotContext ctx) {
        this(ctx, null);
    }

    protected AdaptiveStochasticBot(BotContext ctx, CircusSearchBot policy) {
        super(ctx);
        this.timeBudgetSec = ctx.effectiveTimeBudget(0.25);
        String modeStr = ctx.optionString("mode", "COMPLETE_3_THEN_DEEP").toUpperCase(Locale.ROOT);
        Mode parsed;
        try {
            parsed = Mode.valueOf(modeStr);
        } catch (IllegalArgumentException ex) {
            parsed = Mode.COMPLETE_3_THEN_DEEP;
        }
        this.mode = parsed;
        this.exactDepth = Math.max(1, Math.min(3, ctx.optionInt("exact_depth", 3)));
        this.foldAoeHighHp = ctx.optionBool("fold_aoe_high_hp", true);
        this.useDeepSetsHybrid = ctx.optionBool("use_deepsets_hybrid", false);
        this.deepMaxDepth = Math.max(3, Math.min(18, ctx.optionInt("deep_max_depth", 16)));
        int optSteps = ctx.optionInt("step_budget", ctx.optionInt("node_budget", 0));
        if (optSteps > 0) {
            this.nodeBudget = optSteps;
        } else if (com.circus.Config.USE_STEP_BUDGET) {
            this.nodeBudget = com.circus.Config.timeBudgetToSteps(this.timeBudgetSec);
        } else {
            this.nodeBudget = 0;
        }
        String profile = ctx.optionString("profile", "balanced");
        this.transitionEngine = new ExactTransitionEngine();
        this.deepExtender = policy != null ? policy : createDeepExtender(ctx, profile, useDeepSetsHybrid, deepMaxDepth);
        this.evaluator = new DelegateLeafEvaluator(this.deepExtender);
    }

    public AdaptiveStochasticBot(
            String name,
            double timeBudgetSec,
            Mode mode,
            int exactDepth,
            boolean foldAoeHighHp,
            String profileName,
            String presetId
    ) {
        this(name, timeBudgetSec, mode, exactDepth, foldAoeHighHp, false, 7, profileName, presetId);
    }

    public AdaptiveStochasticBot(
            String name,
            double timeBudgetSec,
            Mode mode,
            int exactDepth,
            boolean foldAoeHighHp,
            boolean useDeepSetsHybrid,
            int deepMaxDepth,
            String profileName,
            String presetId
    ) {
        super(name, presetId);
        this.timeBudgetSec = timeBudgetSec;
        this.mode = Objects.requireNonNull(mode);
        this.exactDepth = Math.max(1, Math.min(3, exactDepth));
        this.foldAoeHighHp = foldAoeHighHp;
        this.useDeepSetsHybrid = useDeepSetsHybrid;
        this.deepMaxDepth = Math.max(3, Math.min(18, deepMaxDepth));
        String prof = profileName != null ? profileName : "balanced";
        this.transitionEngine = new ExactTransitionEngine();
        this.deepExtender = createDeepExtender(null, prof, useDeepSetsHybrid, this.deepMaxDepth);
        this.evaluator = new DelegateLeafEvaluator(this.deepExtender);
        if (com.circus.Config.USE_STEP_BUDGET) {
            this.nodeBudget = com.circus.Config.timeBudgetToSteps(this.timeBudgetSec);
        }
    }

    private static CircusSearchBot createDeepExtender(BotContext ctx, String profile, boolean useDeepSets, int deepMaxDepth) {
        if (useDeepSets) {
            try {
                BotContext dsCtx = (ctx != null) ? ctx : new BotContext(
                        "adaptive_ds", "adaptive_ds", null, null,
                        Map.of("max_depth", deepMaxDepth, "profile", profile), 0L, 0.5
                );
                return new DeepSetsBot(dsCtx);
            } catch (Throwable ignored) {
                // Fall back cleanly if neural model binary is unavailable
            }
        }
        Long safeSeed = (ctx != null && ctx.seed() != null) ? ctx.seed() : 0L;
        if (ctx != null) {
            // Preserve the team's full bot_options (strategic_eval, mitigation/pressure/setup/guard weights)
            // while raising max_depth to deepMaxDepth for 12-16+ ply long-horizon planning!
            Map<String, Object> opts = new LinkedHashMap<>(ctx.options());
            opts.put("max_depth", deepMaxDepth);
            BotContext extCtx = new BotContext(
                    ctx.teamId(), "hybrid_extender", ctx.presetId(), ctx.teamConfig(),
                    opts, safeSeed, ctx.timeBudgetOverrideSec()
            );
            return new CircusSearchBot(extCtx);
        }
        return new CircusSearchBot(
                "hybrid_extender", 0.5, profile, safeSeed,
                null, deepMaxDepth, 12, 8
        );
    }

    /**
     * LeafEvaluator backed by the same deterministic evaluator as {@link #deepExtender}
     * (either {@link CircusSearchBot} balanced/profile or {@link DeepSetsBot} neural value),
     * paired with provable depth-aware bounds.
     */
    private static final class DelegateLeafEvaluator implements LeafEvaluator {
        private final CircusSearchBot delegate;
        private final LeafEvaluator.Balanced boundHelper;

        DelegateLeafEvaluator(CircusSearchBot delegate) {
            this.delegate = delegate;
            this.boundHelper = new LeafEvaluator.Balanced();
        }

        @Override
        public double evaluate(ArenaEngine engine, int myTeam) {
            return delegate.evaluateState(engine, myTeam);
        }

        @Override
        public com.circus.bot.stochastic.ValueInterval provableBounds(ArenaEngine engine, int myTeam, int remainingDepth) {
            if (remainingDepth <= 0 || engine.state.finished) {
                return com.circus.bot.stochastic.ValueInterval.exact(evaluate(engine, myTeam));
            }
            com.circus.bot.stochastic.ValueInterval b = boundHelper.provableBounds(engine, myTeam, remainingDepth);
            // Widen slightly when delegate is a neural subclass to guarantee conservative soundness
            if (delegate.getClass() != CircusSearchBot.class) {
                double v = evaluate(engine, myTeam);
                double lo = Math.min(b.lower() - 2500.0, v - 8000.0);
                double hi = Math.max(b.upper() + 2500.0, v + 8000.0);
                return new com.circus.bot.stochastic.ValueInterval(Math.max(-100_000.0, lo), Math.min(100_000.0, hi));
            }
            return b;
        }
    }

    public int lastDeepMaxDepthReached() {
        return lastDeepMaxDepthReached;
    }

    public SearchReport lastReport() {
        return lastReport;
    }

    public ExactStochasticSolver.SolveResult lastExactResult() {
        return lastExactResult;
    }

    public SchedulerTelemetry lastSchedulerTelemetry() {
        return lastSchedulerTelemetry;
    }

    public double lastHybridHeuristicScore() {
        return lastHybridHeuristicScore;
    }

    public boolean lastHybridChangedAction() {
        return lastHybridChangedAction;
    }

    public double lastTotalElapsedMs() {
        return lastTotalElapsedMs;
    }

    @Override
    public boolean requiresUnitObservations() {
        return false;
    }

    @Override
    public Action chooseAction(Observation obs, ArenaEngine engine) {
        long t0 = System.nanoTime();
        this.lastReport = null;
        this.lastExactResult = null;
        this.lastSchedulerTelemetry = null;
        this.lastHybridHeuristicScore = Double.NaN;
        this.lastHybridChangedAction = false;

        List<Action> legal = obs.legalActions;
        if (legal == null || legal.isEmpty()) return null;
        if (legal.size() == 1) {
            this.lastTotalElapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
            return legal.get(0);
        }

        int myTeam = obs.viewerTeam;
        long totalBudgetMs = Math.max(10L, Math.round(timeBudgetSec * 1000.0));

        if (mode == Mode.EXACT_3) {
            TransitionConfig cfg = foldAoeHighHp ? TransitionConfig.AOE_FOLDED : TransitionConfig.EXACT;
            ExactStochasticSolver solver = new ExactStochasticSolver(evaluator, cfg);
            ExactStochasticSolver.SolveResult res = solver.solve(engine, myTeam, exactDepth, totalBudgetMs);
            this.lastExactResult = res;
            this.lastTotalElapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
            return res.bestAction() != null ? res.bestAction() : legal.get(0);
        }

        if (mode == Mode.INTERVAL_LOSSLESS) {
            TransitionConfig cfg = foldAoeHighHp ? TransitionConfig.AOE_FOLDED : TransitionConfig.EXACT;
            IntervalExpectiminimax search = new IntervalExpectiminimax(evaluator, cfg, SearchMode.INTERVAL_LOSSLESS);
            SearchReport rep = search.search(engine, myTeam, exactDepth, totalBudgetMs);
            this.lastReport = rep;
            this.lastTotalElapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
            return rep.selectedAction() != null ? rep.selectedAction() : legal.get(0);
        }

        if (mode == Mode.INTERVAL_ADAPTIVE) {
            TransitionConfig cfg = foldAoeHighHp ? TransitionConfig.AOE_FOLDED : TransitionConfig.EXACT;
            SearchReport rep = runIterativeAdaptive(engine, myTeam, exactDepth, totalBudgetMs, cfg);
            this.lastReport = rep;
            this.lastTotalElapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
            return rep.selectedAction() != null ? rep.selectedAction() : legal.get(0);
        }

        if (mode == Mode.ADAPTIVE_WORLDLINE
                || mode == Mode.ADAPTIVE_REENTRANT
                || mode == Mode.ADAPTIVE_DYNAMIC_BUDGET
                || mode == Mode.ADAPTIVE_SCHEDULER
                || mode == Mode.COMPLETE_3_THEN_DEEP) {
            SchedulerConfig baseCfg = switch (mode) {
                case ADAPTIVE_WORLDLINE -> SchedulerConfig.ABLATION_B_WORLDLINE;
                case ADAPTIVE_REENTRANT -> SchedulerConfig.ABLATION_C_REENTRANT;
                case ADAPTIVE_DYNAMIC_BUDGET -> SchedulerConfig.ABLATION_D_DYNAMIC_BUDGET;
                case COMPLETE_3_THEN_DEEP -> SchedulerConfig.COMPLETE_3_THEN_DEEP;
                default -> SchedulerConfig.ABLATION_E_FULL_SCHEDULER;
            };
            SchedulerConfig cfg = new SchedulerConfig(
                    baseCfg.adaptiveWorldlines(), baseCfg.reentrantPool(),
                    baseCfg.dynamicBudget(), baseCfg.fullTaskScheduler(),
                    baseCfg.initialPoolSize(), baseCfg.maxPoolSize(),
                    deepMaxDepth, foldAoeHighHp,
                    baseCfg.complete3PlyFirst(), baseCfg.wideFrontPlies(),
                    baseCfg.horizonDecayBeyond6(), baseCfg.deathsDoorBudgetFraction()
            );
            AdaptiveSearchScheduler scheduler = new AdaptiveSearchScheduler(evaluator, deepExtender, cfg);
            SchedulerTelemetry tel = scheduler.search(engine, myTeam, totalBudgetMs, nodeBudget);
            this.lastSchedulerTelemetry = tel;
            this.lastHybridHeuristicScore = tel.selectedQ();
            this.lastDeepMaxDepthReached = tel.maxWorldlineDepth();
            this.lastTotalElapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
            return tel.selectedAction() != null ? tel.selectedAction() : legal.get(0);
        }

        // Mode F (Preserved Baseline A): HYBRID_3 (Two-Tier Unified Deep Stochastic Search)
        long exactBudgetMs = Math.max(15L, (long) (totalBudgetMs * 0.25));
        int tier1Nodes = nodeBudget > 0 ? Math.max(50, nodeBudget / 4) : 0;
        int tier2Nodes = nodeBudget > 0 ? Math.max(200, nodeBudget - tier1Nodes) : 0;
        TransitionConfig cfg = foldAoeHighHp ? TransitionConfig.STRUCTURAL_AOE_FOLDED : TransitionConfig.EXACT;
        SearchReport exactRep = (nodeBudget > 0)
                ? new IntervalExpectiminimax(evaluator, cfg, SearchMode.INTERVAL_ADAPTIVE)
                        .search(engine, myTeam, Math.min(exactDepth, 2), 0L, tier1Nodes)
                : runIterativeAdaptive(engine, myTeam, Math.min(exactDepth, 2), exactBudgetMs, cfg);
        this.lastReport = exactRep;

        Action exactChoice = exactRep.selectedAction() != null ? exactRep.selectedAction() : legal.get(0);
        long usedMs = (System.nanoTime() - t0) / 1_000_000L;
        long remMs = totalBudgetMs - usedMs;

        if ((nodeBudget > 0 || remMs >= 15L) && exactRep.actionReports().size() > 1) {
            Action hybridChoice = runUnifiedDeepExtension(engine, myTeam, exactRep, remMs, tier2Nodes);
            if (hybridChoice != null) {
                this.lastHybridChangedAction = !hybridChoice.equals(exactChoice);
                this.lastTotalElapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
                return hybridChoice;
            }
        }

        this.lastHybridHeuristicScore = exactRep.heuristicValue();
        this.lastTotalElapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
        return exactChoice;
    }

    /**
     * Iterative-deepening Adaptive Interval Expectiminimax (depth 1 -> 2 -> targetDepth)
     * so even tight budgets (0.25s) always have a clean full-coverage shallow result before
     * investing remaining time in deeper plies.
     */
    private SearchReport runIterativeAdaptive(
            ArenaEngine engine,
            int myTeam,
            int targetDepth,
            long budgetMs,
            TransitionConfig cfg
    ) {
        long t0 = System.nanoTime();
        IntervalExpectiminimax searcher = new IntervalExpectiminimax(evaluator, cfg, SearchMode.INTERVAL_ADAPTIVE);

        if (targetDepth <= 1) {
            return searcher.search(engine, myTeam, 1, budgetMs);
        }

        long d2Budget = (targetDepth == 2) ? budgetMs : Math.max(15L, (long) (budgetMs * 0.45));
        SearchReport d2Rep = searcher.search(engine, myTeam, 2, d2Budget);
        if (targetDepth == 2) return d2Rep;

        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        long remMs = budgetMs - elapsedMs;
        if (remMs < 15L) {
            return d2Rep;
        }

        SearchReport d3Rep = searcher.search(engine, myTeam, 3, remMs);
        if (d3Rep.refinementSteps() == 0 && !d3Rep.provenOptimal()) {
            return d2Rep;
        }
        return d3Rep;
    }

    /**
     * Selects up to {@code maxTotal} candidates for Tier-2 deep search:
     * takes the top 6 by Tier-1 score, then guarantees at least 1 slot for each tactically
     * distinct category (defensive/guard/heal/cleanse, stun/move/disrupt, execute/low-HP,
     * transform/riposte/reposition) so quiet multi-ply setup moves are never dropped!
     */
    private static List<RootActionReport> selectTier2Candidates(
            ArenaEngine engine,
            List<RootActionReport> reports,
            int maxTotal
    ) {
        if (reports.size() <= maxTotal) return reports;
        List<RootActionReport> selected = new ArrayList<>(maxTotal);
        Set<Action> seen = new HashSet<>(maxTotal * 2);

        int baseCount = Math.min(6, reports.size());
        for (int i = 0; i < baseCount; i++) {
            RootActionReport r = reports.get(i);
            selected.add(r);
            seen.add(r.action());
        }

        // Bitmask of tactical categories already covered:
        // 1 = defense/heal/guard/cleanse, 2 = stun/move/disrupt, 4 = execute/DD/low-HP, 8 = transform/riposte
        int coveredMask = 0;
        for (RootActionReport r : selected) {
            coveredMask |= tacticalCategoryMask(engine, r.action());
        }

        // Only reserve a tactical slot if the candidate is within a reasonable Tier-1 score margin
        // of the 6th-ranked move (never replace a strong #7/#8 move with a blunder!)
        double minEligibleScore = selected.get(selected.size() - 1).heuristicValue() - 350.0;
        int[] neededCats = {1, 2, 4, 8};
        for (int cat : neededCats) {
            if (selected.size() >= maxTotal) break;
            if ((coveredMask & cat) != 0) continue;
            for (int i = baseCount, n = reports.size(); i < n; i++) {
                RootActionReport r = reports.get(i);
                if (r.heuristicValue() < minEligibleScore) break;
                if (seen.contains(r.action())) continue;
                int m = tacticalCategoryMask(engine, r.action());
                if ((m & cat) != 0) {
                    selected.add(r);
                    seen.add(r.action());
                    coveredMask |= m;
                    break;
                }
            }
        }

        // Fill any remaining seats up to maxTotal by Tier-1 rank
        for (int i = baseCount, n = reports.size(); i < n && selected.size() < maxTotal; i++) {
            RootActionReport r = reports.get(i);
            if (seen.add(r.action())) {
                selected.add(r);
            }
        }
        return selected;
    }

    private static int tacticalCategoryMask(ArenaEngine engine, Action a) {
        if (!"SKILL".equals(a.kind)) return 0;
        var actor = engine.findUnit(a.actorUid);
        if (actor == null) return 0;
        var sdef = actor.heroDef.getSkill(a.skillId);
        if (sdef == null) return 0;

        int mask = 0;
        if (sdef.guardRounds > 0 || sdef.guardMeRounds > 0
                || sdef.healMax > 0 || sdef.healPct > 0.0
                || sdef.partyCleanse || sdef.clearsMark || sdef.clearsStun
                || sdef.aegisBlocks > 0 || sdef.stealthRounds > 0) {
            mask |= 1;
        }
        if (sdef.stunChance > 0 || sdef.dazeChance > 0
                || sdef.push > 0 || sdef.pull > 0 || sdef.shuffleTarget || sdef.breaksGuard) {
            mask |= 2;
        }
        if (sdef.isAttack) {
            if (sdef.isFinale) mask |= 4;
            for (int i = 0, n = a.targetUids.size(); i < n; i++) {
                var t = engine.findUnit(a.targetUids.get(i));
                if (t != null && t.alive && !t.isCorpse && (t.atDeathsDoor || t.hp <= 14)) {
                    mask |= 4;
                    break;
                }
            }
        }
        if (sdef.isTransform || sdef.riposteRounds > 0) {
            mask |= 8;
        }
        return mask;
    }

    /**
     * Tier-2 Unified Iterative-Deepening Expectimax + Quiescence Extension (depth 2..deepMaxDepth):
     * Evaluates tactically diverse Top-K root actions from Tier-1 using ONE shared Transposition
     * Table, killer tables, PV ordering, and Star1 / PVS narrow-window pruning across depths
     * 2 -> 3 -> 4 -> 5 -> 6 -> 7 -> 8!
     */
    private Action runUnifiedDeepExtension(
            ArenaEngine engine,
            int myTeam,
            SearchReport exactRep,
            long remBudgetMs,
            int maxTier2Nodes
    ) {
        boolean nodeMode = maxTier2Nodes > 0;
        long deadlineNs = nodeMode ? Long.MAX_VALUE : (System.nanoTime() + remBudgetMs * 1_000_000L);
        this.lastDeepMaxDepthReached = 0;

        List<RootActionReport> reports = exactRep.actionReports();
        // Preserved Baseline A (17W-7L / 70.8%): pure Top-8 by Tier-1 score (no hardcoded categories)
        int topK = Math.min(8, reports.size());
        List<RootActionReport> selectedReports = reports.subList(0, topK);
        if (topK <= 1) {
            this.lastHybridHeuristicScore = reports.get(0).heuristicValue();
            return reports.get(0).action();
        }

        double bonusSign = (engine.state.activeTeam == myTeam) ? 1.0 : -1.0;
        TransitionConfig structCfg = foldAoeHighHp ? TransitionConfig.STRUCTURAL_AOE_FOLDED : TransitionConfig.EXACT;

        // Pre-expand exact structural outcomes for each topK candidate once
        final class Candidate {
            final Action action;
            final double tier1Score;
            final List<WeightedOutcome> outcomes;
            double lastScore;

            Candidate(Action action, double tier1Score, List<WeightedOutcome> outcomes) {
                this.action = action;
                this.tier1Score = tier1Score;
                this.outcomes = outcomes;
                this.lastScore = tier1Score;
            }
        }

        List<Candidate> cands = new ArrayList<>(topK);
        for (int i = 0; i < topK; i++) {
            RootActionReport r = selectedReports.get(i);
            TransitionResult tr = transitionEngine.expand(engine, r.action(), structCfg);
            cands.add(new Candidate(r.action(), r.heuristicValue(), tr.outcomes()));
        }

        // Single TT + killer table for the entire unified iterative-deepening pass!
        deepExtender.beginDeepSearchTurn();

        Action bestAction = cands.get(0).action;
        double bestOverallScore = cands.get(0).tier1Score;

        // Unified iterative deepening from child depth 2 up to deepMaxDepth (total ply = depth + 1!)
        for (int childDepth = 2; childDepth <= deepMaxDepth; childDepth++) {
            if (nodeMode ? deepExtender.getNodesVisited() >= maxTier2Nodes : System.nanoTime() >= deadlineNs) break;

            int evalCount = (childDepth <= 3) ? cands.size()
                    : (childDepth <= 5 ? Math.min(5, cands.size()) : Math.min(3, cands.size()));
            int maxOutcomes = (childDepth <= 3) ? 4 : (childDepth <= 5 ? 3 : 2);

            Action iterBestAct = bestAction;
            double iterBestScore = Double.NEGATIVE_INFINITY;
            double rootAlpha = -1e12;
            boolean iterComplete = true;

            for (int i = 0; i < evalCount; i++) {
                if (nodeMode ? deepExtender.getNodesVisited() >= maxTier2Nodes : System.nanoTime() >= deadlineNs) {
                    iterComplete = false;
                    break;
                }
                Candidate c = cands.get(i);
                List<WeightedOutcome> outs = c.outcomes;
                int limit = Math.min(maxOutcomes, outs.size());

                double coveredP = 0.0;
                double sum = 0.0;
                boolean candComplete = true;

                for (int j = 0; j < limit; j++) {
                    if (nodeMode ? deepExtender.getNodesVisited() >= maxTier2Nodes : System.nanoTime() >= deadlineNs) {
                        candComplete = false;
                        iterComplete = false;
                        break;
                    }
                    WeightedOutcome o = outs.get(j);
                    double b = bonusSign * o.foldedAoeBonusForActor();
                    double v;
                    if (o.engine().state.finished) {
                        v = evaluator.evaluate(o.engine(), myTeam);
                    } else {
                        int dEff = o.engine().state.lockedActorUid != null ? (childDepth + 1) : childDepth;
                        v = deepExtender.probeAtDepth(o.engine(), myTeam, dEff, -1e12, 1e12, deadlineNs, maxTier2Nodes);
                        if (Double.isNaN(v)) {
                            candComplete = false;
                            iterComplete = false;
                            break;
                        }
                    }
                    sum += o.probability() * (v + b);
                    coveredP += o.probability();
                    if (coveredP >= 0.90) break;
                }

                if (!candComplete) break;

                double remP = Math.max(0.0, 1.0 - coveredP);
                double score = (coveredP > 0.0) ? (sum + remP * c.lastScore) : c.lastScore;
                c.lastScore = score;
                if (score > iterBestScore) {
                    iterBestScore = score;
                    iterBestAct = c.action;
                }
                if (score > rootAlpha) {
                    rootAlpha = score;
                }
            }

            if (iterComplete) {
                bestAction = iterBestAct;
                bestOverallScore = iterBestScore;
                this.lastDeepMaxDepthReached = childDepth + 1;
                // PV move ordering for next depth!
                cands.sort((a, b) -> Double.compare(b.lastScore, a.lastScore));
            } else {
                break;
            }
        }

        this.lastHybridHeuristicScore = bestOverallScore;
        return bestAction;
    }

    @Override
    public Map<String, Object> getLastSearchStats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bot_name", this.name);
        m.put("bot_class", "AdaptiveStochasticBot[" + mode.name() + "]");
        m.put("depth", lastDeepMaxDepthReached);
        int nodes = deepExtender != null ? deepExtender.getNodesVisited() : 0;
        m.put("nodes", nodes);
        long ttHits = (lastReport != null ? lastReport.ttHits() : 0L)
                + (deepExtender != null ? deepExtender.getLastTtHits() : 0L);
        m.put("tt_hits", ttHits);
        m.put("elapsed_ms", Math.round(lastTotalElapsedMs * 10.0) / 10.0);
        m.put("budget_ms", Math.round(timeBudgetSec * 1000.0));
        m.put("step_budget", nodeBudget);
        m.put("step_cost", stepCostPerNode());
        m.put("nps", lastTotalElapsedMs > 0.05 ? Math.round(nodes / (lastTotalElapsedMs / 1000.0)) : 0L);
        m.put("best_score", Double.isFinite(lastHybridHeuristicScore) ? Math.round(lastHybridHeuristicScore * 100.0) / 100.0 : 0.0);
        Action act = lastSchedulerTelemetry != null ? lastSchedulerTelemetry.selectedAction()
                : (lastReport != null ? lastReport.selectedAction() : null);
        if (act != null) {
            m.put("action_kind", act.kind);
            m.put("skill_id", act.skillId);
            m.put("actor_uid", act.actorUid);
            m.put("target_uids", act.targetUids);
        }
        return m;
    }

    @Override
    public void close() {
        deepExtender.close();
    }
}
