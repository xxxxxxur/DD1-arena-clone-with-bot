package com.circus.bot.stochastic;

import com.circus.bot.CircusSearchBot;
import com.circus.bot.stochastic.ExactTransitionEngine.ModelFidelity;
import com.circus.bot.stochastic.ExactTransitionEngine.TransitionConfig;
import com.circus.bot.stochastic.ExactTransitionEngine.TransitionResult;
import com.circus.bot.stochastic.ExactTransitionEngine.WeightedOutcome;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.Action;

import java.util.*;

/**
 * Adaptive Budget-Allocated Search Scheduler (Ablations B, C, D, E).
 *
 * Key design principles:
 * 1. Full probability mass preservation: {@code Q(a) = Σ p_i * V_{d_i}(s_i) + foldedAoeBonus},
 *    where {@code Σ p_i == 1.0} always (never drops tail worldlines, never re-normalizes).
 * 2. Depth-parity fairness: deepens worldlines in 2-ply steps ({@code 0 -> 2 -> 4 -> 6 -> 8})
 *    so worldlines at different depths share the same active-team parity (minimizing odd/even
 *    ply horizon bias).
 * 3. Strict value epistemology via {@link SearchValue} (never mixes bounds / aborted probes
 *    into point estimates or PV ordering).
 * 4. Independent task scheduling across {@code WIDEN}, {@code REFINE}, {@code DEEPEN},
 *    and {@code VERIFY} to minimize root decision error within the real-time budget.
 */
public final class AdaptiveSearchScheduler {

    public enum TaskType {
        WIDEN,
        REFINE,
        DEEPEN,
        VERIFY
    }

    public record SchedulerConfig(
            boolean adaptiveWorldlines,
            boolean reentrantPool,
            boolean dynamicBudget,
            boolean fullTaskScheduler,
            int initialPoolSize,
            int maxPoolSize,
            int maxDeepDepth,
            boolean foldAoeHighHp,
            boolean complete3PlyFirst,
            int wideFrontPlies,
            boolean horizonDecayBeyond6,
            double deathsDoorBudgetFraction
    ) {
        public SchedulerConfig(
                boolean adaptiveWorldlines, boolean reentrantPool, boolean dynamicBudget,
                boolean fullTaskScheduler, int initialPoolSize, int maxPoolSize,
                int maxDeepDepth, boolean foldAoeHighHp
        ) {
            this(adaptiveWorldlines, reentrantPool, dynamicBudget, fullTaskScheduler,
                    initialPoolSize, maxPoolSize, maxDeepDepth, foldAoeHighHp, false, 0, false, 0.0);
        }

        public SchedulerConfig(
                boolean adaptiveWorldlines, boolean reentrantPool, boolean dynamicBudget,
                boolean fullTaskScheduler, int initialPoolSize, int maxPoolSize,
                int maxDeepDepth, boolean foldAoeHighHp,
                boolean complete3PlyFirst, int wideFrontPlies
        ) {
            this(adaptiveWorldlines, reentrantPool, dynamicBudget, fullTaskScheduler,
                    initialPoolSize, maxPoolSize, maxDeepDepth, foldAoeHighHp,
                    complete3PlyFirst, wideFrontPlies, false, 0.0);
        }

        /** Ablation B: Adaptive worldline selection + multi-precision Q(a), fixed Top-8, fixed 25/75. */
        public static final SchedulerConfig ABLATION_B_WORLDLINE = new SchedulerConfig(
                true, false, false, false, 8, 8, 8, true, false, 0, false, 0.0
        );
        /** Ablation C: Re-entrant root action pool (progressive widening, no hardcoded categories). */
        public static final SchedulerConfig ABLATION_C_REENTRANT = new SchedulerConfig(
                true, true, false, false, 8, 14, 8, true, false, 0, false, 0.0
        );
        /** Ablation D: Dynamic Tier-1 / Tier-2 budget allocation based on root gap & uncertainty. */
        public static final SchedulerConfig ABLATION_D_DYNAMIC_BUDGET = new SchedulerConfig(
                true, true, true, false, 8, 14, 8, true, false, 0, false, 0.0
        );
        /** Ablation E: Full adaptive scheduler dynamically dispatching WIDEN / REFINE / DEEPEN / VERIFY. */
        public static final SchedulerConfig ABLATION_E_FULL_SCHEDULER = new SchedulerConfig(
                true, true, true, true, 8, 14, 8, true, false, 0, false, 0.0
        );
        /**
         * Near-complete 3-ply front-end (Ply 1 = 100% root, Ply 2 = 100% all enemy replies,
         * Ply 3 = wide 14+ move coverage, zero LMR) + dedicated Death's Door worldline budget
         * (25% when DD is active: heal/execute/guard/stun) + spillover long-horizon planning
         * (Ply 4..16) with exponential score weight decay beyond 6 plies!
         */
        public static final SchedulerConfig COMPLETE_3_THEN_DEEP = new SchedulerConfig(
                true, false, false, false, 8, 8, 16, true, true, 1, true, 0.20
        );
    }

    public record SchedulerTelemetry(
            Action selectedAction,
            double selectedQ,
            ModelFidelity transitionFidelity,
            int totalLegalActions,
            int finalActivePoolSize,
            int poolReentries,
            int widenTasks,
            int refineTasks,
            int deepenTasks,
            int verifyTasks,
            double widenMs,
            double refineMs,
            double deepenMs,
            double verifyMs,
            double initMs,
            double totalMs,
            int lowProbWorldlinesDeepened,
            int maxWorldlineDepth,
            double selectedTotalProbMass,
            double topGap
    ) {}

    public static final class ActionCandidate {
        public final Action action;
        public final double bonusSign;
        public final List<WorldlineState> worldlines;
        public final double ddRootBonus;
        public final boolean hasDeathsDoorWorldline;
        public ModelFidelity fidelity;
        public boolean inActivePool;
        public boolean widenedChecked;
        public boolean refinedToFullDamagePmf;
        public double aggregateQ;
        public double totalUncertainty;
        public double exact1Q;

        public ActionCandidate(
                Action action,
                double bonusSign,
                List<WorldlineState> worldlines,
                ModelFidelity fidelity,
                double ddRootBonus
        ) {
            this.action = action;
            this.bonusSign = bonusSign;
            this.worldlines = worldlines;
            this.ddRootBonus = ddRootBonus;
            boolean anyDdWl = false;
            for (int i = 0, n = worldlines.size(); i < n; i++) {
                if (worldlines.get(i).deathsDoorWorldline) {
                    anyDdWl = true;
                    break;
                }
            }
            this.hasDeathsDoorWorldline = anyDdWl;
            this.fidelity = fidelity;
            this.inActivePool = false;
            this.widenedChecked = false;
            this.refinedToFullDamagePmf = (fidelity != ModelFidelity.STRUCTURAL_AOE_FOLDED_MODEL);
            recompute();
            this.exact1Q = this.aggregateQ;
        }

        /**
         * Exact multi-precision value aggregation across ALL worldlines (full probability mass):
         * {@code Q(a) = Σ p_i * (V_eff(s_i) + bonusSign * foldedAoeBonus_i)}.
         *
         * Applies {@code depth0CalibrationOffset} (the empirically observed mean shift from
         * depth-0 to depth-2 across searched worldlines) to unsearched non-terminal depth-0
         * worldlines so depth-0 optimism never biases comparisons against depth-2+ candidates!
         * When {@code horizonDecay} is true, worldlines deepened beyond 6 plies smoothly decay
         * their long-horizon delta relative to their near-horizon ({@code d <= 6}) anchor.
         */
        public void recompute(double depth0CalibrationOffset, boolean horizonDecay) {
            double q = 0.0;
            double unc = 0.0;
            for (int i = 0, n = worldlines.size(); i < n; i++) {
                WorldlineState w = worldlines.get(i);
                double v = w.effectiveValue(horizonDecay);
                if (!w.isTerminal() && w.depthSearched == 0) {
                    v += depth0CalibrationOffset;
                }
                q += w.probability * (v + bonusSign * w.foldedAoeBonusForActor);
                unc += w.probability * w.valueUncertainty();
            }
            this.aggregateQ = q;
            this.totalUncertainty = unc;
        }

        public void recompute(double depth0CalibrationOffset) {
            recompute(depth0CalibrationOffset, false);
        }

        public void recompute() {
            recompute(0.0, false);
        }

        public double totalProbabilityMass() {
            double s = 0.0;
            for (int i = 0, n = worldlines.size(); i < n; i++) s += worldlines.get(i).probability;
            return s;
        }

        public int maxDepth() {
            int m = 0;
            for (int i = 0, n = worldlines.size(); i < n; i++) {
                if (worldlines.get(i).depthSearched > m) m = worldlines.get(i).depthSearched;
            }
            return m;
        }

        public int minDepth() {
            int m = Integer.MAX_VALUE;
            for (int i = 0, n = worldlines.size(); i < n; i++) {
                WorldlineState w = worldlines.get(i);
                if (!w.isTerminal() && w.depthSearched < m) m = w.depthSearched;
            }
            return m == Integer.MAX_VALUE ? 0 : m;
        }
    }

    private final LeafEvaluator evaluator;
    private final CircusSearchBot deepExtender;
    private final ExactTransitionEngine transitionEngine;
    private final SchedulerConfig config;

    public AdaptiveSearchScheduler(
            LeafEvaluator evaluator,
            CircusSearchBot deepExtender,
            SchedulerConfig config
    ) {
        this.evaluator = Objects.requireNonNull(evaluator);
        this.deepExtender = Objects.requireNonNull(deepExtender);
        this.transitionEngine = new ExactTransitionEngine();
        this.config = Objects.requireNonNull(config);
    }

    public SchedulerTelemetry search(ArenaEngine engine, int myTeam, long totalBudgetMs) {
        return search(engine, myTeam, totalBudgetMs, 0);
    }

    public SchedulerTelemetry search(ArenaEngine engine, int myTeam, long totalBudgetMs, int totalNodeBudget) {
        long t0 = System.nanoTime();
        boolean nodeMode = totalNodeBudget > 0;
        long deadlineNs = nodeMode ? Long.MAX_VALUE : (t0 + Math.max(10L, totalBudgetMs) * 1_000_000L);

        int activeTeam = engine.state.activeTeam;
        List<Action> legal = engine.getLegalActions(activeTeam);
        if (legal.isEmpty()) {
            return new SchedulerTelemetry(null, evaluator.evaluate(engine, myTeam), ModelFidelity.EXACT_GAME,
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1.0, 0.0);
        }
        if (legal.size() == 1) {
            return new SchedulerTelemetry(legal.get(0), evaluator.evaluate(engine, myTeam), ModelFidelity.EXACT_GAME,
                    1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (System.nanoTime() - t0) / 1_000_000.0, 0, 0, 1.0, 0.0);
        }

        double bonusSign = (activeTeam == myTeam) ? 1.0 : -1.0;
        TransitionConfig initCfg = config.foldAoeHighHp()
                ? TransitionConfig.STRUCTURAL_AOE_FOLDED
                : TransitionConfig.EXACT;
        ModelFidelity initFidelity = initCfg.modelFidelity();

        // 1. Expand ALL legal root actions (100% coverage, exact full probability mass Σ p_i = 1.0)
        // Skip pointless PASS/SURRENDER when real tactical actions are available.
        boolean hasNonPass = false;
        for (int i = 0, n = legal.size(); i < n; i++) {
            String k = legal.get(i).kind;
            if (!"PASS".equals(k) && !"SURRENDER".equals(k)) {
                hasNonPass = true;
                break;
            }
        }
        List<ActionCandidate> all = new ArrayList<>(legal.size());
        boolean ddSituationActive = false;
        for (int i = 0, n = legal.size(); i < n; i++) {
            Action a = legal.get(i);
            if (hasNonPass && ("PASS".equals(a.kind) || "SURRENDER".equals(a.kind))) continue;
            TransitionResult tr = transitionEngine.expand(engine, a, initCfg);
            List<WorldlineState> wls = new ArrayList<>(tr.outcomes().size());
            for (WeightedOutcome o : tr.outcomes()) {
                wls.add(new WorldlineState(engine, o, myTeam, evaluator, initFidelity));
            }
            double ddRootBonus = CircusSearchBot.deathsDoorDecisiveBonus(engine, activeTeam, a);
            ActionCandidate cand = new ActionCandidate(a, bonusSign, wls, initFidelity, ddRootBonus);
            if (cand.hasDeathsDoorWorldline || ddRootBonus > 0.0) {
                ddSituationActive = true;
            }
            all.add(cand);
        }

        boolean useHorizonDecay = config.horizonDecayBeyond6();
        boolean runDdPhase = ddSituationActive && config.deathsDoorBudgetFraction() > 0.0;

        // Order all legal actions by Exact-1 multi-precision Q(a)
        all.sort((a, b) -> Double.compare(b.aggregateQ, a.aggregateQ));
        double initMs = (System.nanoTime() - t0) / 1_000_000.0;

        // Initialize active pool:
        // In COMPLETE_3_THEN_DEEP mode, Phase 1 widens root coverage across almost ALL legal actions
        // (up to 32 actions at >=30k steps, 20 at >=15k, 12 at >=5k) at full-coverage 3-ply first,
        // then narrows to Top-8 3-ply survivors (+ protected decisive DD moves) for Phase 1.5 & Phase 2!
        int phase1PoolSize;
        if (config.complete3PlyFirst()) {
            int cap = (!nodeMode || totalNodeBudget >= 30_000) ? 32
                    : (totalNodeBudget >= 15_000 ? 20 : 12);
            phase1PoolSize = Math.min(cap, all.size());
        } else {
            phase1PoolSize = Math.min(config.initialPoolSize(), all.size());
        }
        List<ActionCandidate> activePool = new ArrayList<>(Math.max(phase1PoolSize + 4, config.maxPoolSize()));
        for (int i = 0; i < phase1PoolSize; i++) {
            all.get(i).inActivePool = true;
            activePool.add(all.get(i));
        }
        // Ensure decisive DD actions (heal/execute/guard/stun) outside top phase1PoolSize are still evaluated
        if (runDdPhase && phase1PoolSize < all.size()) {
            int addedDd = 0;
            for (int i = phase1PoolSize, n = all.size(); i < n && addedDd < 4; i++) {
                ActionCandidate c = all.get(i);
                if (c.ddRootBonus >= 420.0) {
                    c.inActivePool = true;
                    activePool.add(c);
                    addedDd++;
                }
            }
        }

        // Prepare shared TT & killer tables once for this root turn
        deepExtender.beginDeepSearchTurn();

        int widenTasks = 0, refineTasks = 0, deepenTasks = 0, verifyTasks = 0;
        double widenMs = 0, refineMs = 0, deepenMs = 0, verifyMs = 0;
        int poolReentries = 0;
        int lowProbDeepened = 0;

        // Track empirical depth-0 -> depth-2 shift to eliminate depth-0 optimism bias!
        double depth2ShiftSum = 0.0;
        int depth2ShiftCount = 0;
        double depth0CalOffset = 0.0;

        // 2. Phase 1: Initial parity-consistent depth-2 sweep (= 3 ply total: Root + Ply 2 + Ply 3!)
        // Keeps full 60% Phase-1 3-ply coverage when DD is active (60% Phase 1 + 20% DD + 20% Long-Horizon),
        // or 65% Phase 1 + 35% Long-Horizon when no DD is active.
        double ddFrac = runDdPhase ? Math.min(0.30, Math.max(0.0, config.deathsDoorBudgetFraction())) : 0.0;
        double phase1Frac = runDdPhase ? Math.max(0.55, 0.65 - ddFrac * 0.25) : 0.65;
        int phase1NodeCap = (config.complete3PlyFirst() && nodeMode)
                ? Math.max(1000, (int) (totalNodeBudget * phase1Frac))
                : totalNodeBudget;
        long phase1DeadlineNs = (config.complete3PlyFirst() && !nodeMode)
                ? (t0 + (long) ((deadlineNs - t0) * phase1Frac))
                : deadlineNs;

        for (int i = 0; i < activePool.size() && !isBudgetExhausted(nodeMode, phase1NodeCap, phase1DeadlineNs); i++) {
            ActionCandidate c = activePool.get(i);
            double coveredP = 0.0;
            int deepenedForCand = 0;
            for (int j = 0, wn = c.worldlines.size(); j < wn && deepenedForCand < 3; j++) {
                if (isBudgetExhausted(nodeMode, phase1NodeCap, phase1DeadlineNs)) break;
                WorldlineState w = c.worldlines.get(j);
                coveredP += w.probability;
                if (w.isTerminal() || w.depthSearched >= 2) {
                    if (coveredP >= 0.92) break;
                    continue;
                }
                long ts = System.nanoTime();
                boolean ok = deepenWorldline(w, myTeam, 2, phase1DeadlineNs, phase1NodeCap, c.fidelity);
                double dt = (System.nanoTime() - ts) / 1_000_000.0;
                deepenMs += dt;
                deepenTasks++;
                if (ok) {
                    deepenedForCand++;
                    depth2ShiftSum += (w.currentValue.value() - w.shallowValue);
                    depth2ShiftCount++;
                    depth0CalOffset = depth2ShiftSum / depth2ShiftCount;
                    if (w.probability < 0.20) lowProbDeepened++;
                }
                if (coveredP >= 0.92) break;
            }
        }
        // Clamp depth0CalOffset to moderate range so a single terminal swing never skews unsearched tails
        depth0CalOffset = Math.max(-350.0, Math.min(350.0, depth0CalOffset));
        for (ActionCandidate c : activePool) {
            c.recompute(depth0CalOffset, useHorizonDecay);
        }

        // After Phase 1 near-complete 3-ply sweep, narrow to Top-8 true 3-ply survivors for Phase 1.5 / Phase 2!
        // When DD is active, retain up to 4 decisive DD candidates (heal/execute/guard/stun) within a safe margin.
        if (config.complete3PlyFirst() && activePool.size() > config.initialPoolSize()) {
            activePool.sort((a, b) -> Double.compare(b.aggregateQ, a.aggregateQ));
            int keep = config.initialPoolSize();
            List<ActionCandidate> protectedDd = null;
            if (runDdPhase) {
                double cutoffQ = activePool.get(keep - 1).aggregateQ - 650.0;
                protectedDd = new ArrayList<>(4);
                for (int i = keep; i < activePool.size() && protectedDd.size() < 4; i++) {
                    ActionCandidate c = activePool.get(i);
                    if (c.ddRootBonus >= 420.0 && c.aggregateQ >= cutoffQ) {
                        protectedDd.add(c);
                    }
                }
            }
            for (int i = keep; i < activePool.size(); i++) {
                activePool.get(i).inActivePool = false;
            }
            activePool.subList(keep, activePool.size()).clear();
            if (protectedDd != null) {
                for (ActionCandidate c : protectedDd) {
                    c.inActivePool = true;
                    activePool.add(c);
                }
            }
        }

        // 2.5. Phase 1.5: Dedicated Death's Door Worldline Search (within 6-ply full-weight horizon)
        // Deepens Death's Door worldlines breadth-first by depth (d=4 then d=6) across top
        // candidates and decisive DD moves (heal, execute, guard, stun) so contenders are compared
        // at balanced depths without optimism skew!
        if (runDdPhase && !isBudgetExhausted(nodeMode, totalNodeBudget, deadlineNs)) {
            int ddNodesAllowed = nodeMode ? Math.max(400, (int) (totalNodeBudget * ddFrac)) : 0;
            int ddNodeCap = nodeMode ? Math.min(totalNodeBudget, deepExtender.getNodesVisited() + ddNodesAllowed) : 0;
            long ddTimeAllowedNs = !nodeMode ? (long) ((deadlineNs - t0) * ddFrac) : 0L;
            long ddDeadlineNs = !nodeMode ? Math.min(deadlineNs, System.nanoTime() + ddTimeAllowedNs) : deadlineNs;

            for (int targetDd = 4; targetDd <= WorldlineState.HORIZON_FULL_WEIGHT_DEPTH; targetDd += 2) {
                if (isBudgetExhausted(nodeMode, ddNodeCap, ddDeadlineNs)) break;
                activePool.sort((a, b) -> Double.compare(b.aggregateQ, a.aggregateQ));
                double bestQ = activePool.get(0).aggregateQ;
                int limit = Math.min(activePool.size(), targetDd == 4 ? 6 : 4);
                boolean aborted = false;
                for (int i = 0; i < limit && !aborted; i++) {
                    if (isBudgetExhausted(nodeMode, ddNodeCap, ddDeadlineNs)) break;
                    ActionCandidate c = activePool.get(i);
                    double gap = Math.max(0.0, bestQ - c.aggregateQ);
                    if (i >= 3 && gap > 750.0 && c.ddRootBonus < 420.0) continue;
                    // Deepen up to 2 highest-priority DD worldlines per candidate at this depth
                    int doneForCand = 0;
                    for (int pass = 0; pass < 2 && doneForCand < 2; pass++) {
                        if (isBudgetExhausted(nodeMode, ddNodeCap, ddDeadlineNs)) {
                            aborted = true;
                            break;
                        }
                        WorldlineState bestW = null;
                        double bestP = 0.0;
                        for (int j = 0, wn = c.worldlines.size(); j < wn; j++) {
                            WorldlineState w = c.worldlines.get(j);
                            if (w.isTerminal() || !w.deathsDoorWorldline || w.ddDepthSearched >= targetDd) continue;
                            double p = w.ddSearchPriority(targetDd);
                            if (p > bestP) {
                                bestP = p;
                                bestW = w;
                            }
                        }
                        if (bestW == null) break;
                        long ts = System.nanoTime();
                        boolean ok = deepenDeathsDoorWorldline(bestW, myTeam, targetDd, ddDeadlineNs, ddNodeCap, c.fidelity);
                        verifyMs += (System.nanoTime() - ts) / 1_000_000.0;
                        verifyTasks++;
                        if (ok) {
                            doneForCand++;
                            if (bestW.probability < 0.20) lowProbDeepened++;
                            c.recompute(depth0CalOffset, useHorizonDecay);
                        } else {
                            aborted = true;
                            break;
                        }
                    }
                }
                if (aborted) break;
            }
        }

        // 3. Main Adaptive Budget-Allocation Loop until budget exhausted
        int maxWidenChecks = config.dynamicBudget() ? 4 : 3;
        while (!isBudgetExhausted(nodeMode, totalNodeBudget, deadlineNs)) {
            activePool.sort((a, b) -> Double.compare(b.aggregateQ, a.aggregateQ));
            double bestQ = activePool.get(0).aggregateQ;
            double secondQ = activePool.size() > 1 ? activePool.get(1).aggregateQ : (bestQ - 1000.0);
            double rootGap = Math.max(0.0, bestQ - secondQ);

            // Compute best candidate task for each of the 4 task types
            TaskChoice bestWiden = (config.reentrantPool()
                    && widenTasks < maxWidenChecks
                    && activePool.size() < config.maxPoolSize())
                    ? pickWidenTask(all, activePool, bestQ, depth0CalOffset) : null;
            TaskChoice bestVerify = (config.fullTaskScheduler() || config.adaptiveWorldlines())
                    ? pickVerifyTask(activePool, bestQ) : null;
            TaskChoice bestRefine = (config.fullTaskScheduler() && config.foldAoeHighHp())
                    ? pickRefineTask(activePool, bestQ, rootGap) : null;
            TaskChoice bestDeepen = pickDeepenTask(activePool, bestQ, rootGap);

            // Choose highest-score task according to enabled scheduler mode
            TaskChoice chosen = selectNextTask(bestWiden, bestVerify, bestRefine, bestDeepen, rootGap);
            if (chosen == null) break;

            long ts = System.nanoTime();
            switch (chosen.type) {
                case WIDEN -> {
                    ActionCandidate c = chosen.candidate;
                    c.widenedChecked = true;
                    WorldlineState w = c.worldlines.get(0);
                    if (!w.isTerminal() && w.depthSearched < 2) {
                        boolean ok = deepenWorldline(w, myTeam, 2, deadlineNs, totalNodeBudget, c.fidelity);
                        if (ok) {
                            depth2ShiftSum += (w.currentValue.value() - w.shallowValue);
                            depth2ShiftCount++;
                            depth0CalOffset = depth2ShiftSum / depth2ShiftCount;
                        }
                    }
                    c.recompute(depth0CalOffset, useHorizonDecay);
                    int topHalfIdx = Math.min(3, activePool.size() - 1);
                    double reentryBar = activePool.get(topHalfIdx).aggregateQ - 40.0;
                    if (c.aggregateQ >= reentryBar) {
                        c.inActivePool = true;
                        activePool.add(c);
                        poolReentries++;
                    }
                    widenMs += (System.nanoTime() - ts) / 1_000_000.0;
                    widenTasks++;
                }
                case VERIFY -> {
                    ActionCandidate c = chosen.candidate;
                    WorldlineState w = chosen.worldline;
                    int nextD = Math.max(2, nextEvenDepth(w.depthSearched, config.maxDeepDepth()));
                    boolean ok = deepenWorldline(w, myTeam, nextD, deadlineNs, totalNodeBudget, c.fidelity);
                    if (ok && w.probability < 0.20) lowProbDeepened++;
                    c.recompute(depth0CalOffset, useHorizonDecay);
                    verifyMs += (System.nanoTime() - ts) / 1_000_000.0;
                    verifyTasks++;
                    if (!ok) break;
                }
                case REFINE -> {
                    ActionCandidate c = chosen.candidate;
                    refineActionTransitionFidelity(engine, c, myTeam, depth0CalOffset);
                    refineMs += (System.nanoTime() - ts) / 1_000_000.0;
                    refineTasks++;
                }
                case DEEPEN -> {
                    ActionCandidate c = chosen.candidate;
                    WorldlineState w = chosen.worldline;
                    int nextD = nextEvenDepth(w.depthSearched, config.maxDeepDepth());
                    boolean ok = deepenWorldline(w, myTeam, nextD, deadlineNs, totalNodeBudget, c.fidelity);
                    if (ok && w.probability < 0.20) lowProbDeepened++;
                    c.recompute(depth0CalOffset, useHorizonDecay);
                    deepenMs += (System.nanoTime() - ts) / 1_000_000.0;
                    deepenTasks++;
                    if (!ok) break;
                }
            }
        }

        // Final calibrated recompute across active pool
        for (ActionCandidate c : activePool) {
            c.recompute(depth0CalOffset, useHorizonDecay);
        }
        activePool.sort((a, b) -> Double.compare(b.aggregateQ, a.aggregateQ));
        ActionCandidate winner = activePool.get(0);
        double secondQ = activePool.size() > 1 ? activePool.get(1).aggregateQ : winner.aggregateQ;
        double totalMs = (System.nanoTime() - t0) / 1_000_000.0;

        int maxD = 0;
        for (ActionCandidate c : activePool) {
            if (c.maxDepth() > maxD) maxD = c.maxDepth();
        }

        return new SchedulerTelemetry(
                winner.action,
                winner.aggregateQ,
                winner.fidelity,
                all.size(),
                activePool.size(),
                poolReentries,
                widenTasks,
                refineTasks,
                deepenTasks,
                verifyTasks,
                widenMs,
                refineMs,
                deepenMs,
                verifyMs,
                initMs,
                totalMs,
                lowProbDeepened,
                maxD,
                winner.totalProbabilityMass(),
                winner.aggregateQ - secondQ
        );
    }

    private record TaskChoice(TaskType type, ActionCandidate candidate, WorldlineState worldline, double score) {}

    private long computeDynamicTier1Deadline(long t0, long deadlineNs, List<ActionCandidate> all) {
        long totalNs = deadlineNs - t0;
        if (all.size() <= 2) return t0 + (long) (totalNs * 0.15);
        double gap = all.get(0).exact1Q - all.get(1).exact1Q;
        // Tight root race -> invest more in Tier-1 verification (up to 35%); clear leader -> 18%
        double frac = (gap < 120.0) ? 0.35 : (gap > 500.0 ? 0.18 : 0.25);
        return t0 + (long) (totalNs * frac);
    }

    private TaskChoice pickWidenTask(
            List<ActionCandidate> all,
            List<ActionCandidate> activePool,
            double bestQ,
            double depth0CalOffset
    ) {
        ActionCandidate best = null;
        double bestScore = 0.0;
        int topHalfIdx = Math.min(3, activePool.size() - 1);
        double targetBar = activePool.get(topHalfIdx).aggregateQ;

        for (int i = 0, n = all.size(); i < n; i++) {
            ActionCandidate c = all.get(i);
            if (c.inActivePool || c.widenedChecked) continue;
            double calExact1 = c.exact1Q + depth0CalOffset;
            // Only probe outside actions whose calibrated 1-ply + uncertainty can plausibly challenge top half
            if (calExact1 + 0.8 * c.totalUncertainty < targetBar - 150.0) continue;
            double gapPenalty = 1.0 / (1.0 + Math.max(0.0, bestQ - calExact1) / 200.0);
            double sc = c.totalUncertainty * gapPenalty * 0.28;
            if (sc > bestScore) {
                bestScore = sc;
                best = c;
            }
        }
        return best != null ? new TaskChoice(TaskType.WIDEN, best, null, bestScore) : null;
    }

    private TaskChoice pickVerifyTask(List<ActionCandidate> activePool, double bestQ) {
        // Focus VERIFY on top 3 competitive candidates whose danger/miss/resist worldlines aren't yet depth >= 2
        int topCheck = Math.min(3, activePool.size());
        ActionCandidate bestC = null;
        WorldlineState bestW = null;
        double bestScore = 0.0;

        for (int i = 0; i < topCheck; i++) {
            ActionCandidate c = activePool.get(i);
            if (i > 0 && bestQ - c.aggregateQ > 450.0) continue;
            double candWeight = (i == 0) ? 1.5 : 1.0;
            for (int j = 0, wn = c.worldlines.size(); j < wn; j++) {
                WorldlineState w = c.worldlines.get(j);
                double vp = w.verifyPriority() * candWeight;
                if (vp > bestScore) {
                    bestScore = vp;
                    bestC = c;
                    bestW = w;
                }
            }
        }
        return (bestW != null && bestScore > 1.0) ? new TaskChoice(TaskType.VERIFY, bestC, bestW, bestScore) : null;
    }

    private TaskChoice pickRefineTask(List<ActionCandidate> activePool, double bestQ, double rootGap) {
        // Only spend REFINE budget (expanding full non-lethal damage PMF) when top 2 candidates are very close!
        if (rootGap > 180.0) return null;
        int topCheck = Math.min(2, activePool.size());
        for (int i = 0; i < topCheck; i++) {
            ActionCandidate c = activePool.get(i);
            if (!c.refinedToFullDamagePmf && c.worldlines.size() >= 2 && c.maxDepth() >= 2) {
                double sc = (200.0 - rootGap) * 0.8;
                return new TaskChoice(TaskType.REFINE, c, null, sc);
            }
        }
        return null;
    }

    private TaskChoice pickDeepenTask(List<ActionCandidate> activePool, double bestQ, double rootGap) {
        ActionCandidate bestC = null;
        WorldlineState bestW = null;
        double bestScore = 0.0;

        // Dynamic budget focus: when rootGap is large (>350), concentrate deep search on top 3;
        // when rootGap is tight (<150), spread across top 6 so close contenders are fairly deepened!
        int focusLimit = activePool.size();
        if (config.dynamicBudget()) {
            focusLimit = (rootGap > 350.0) ? Math.min(3, activePool.size())
                    : (rootGap > 150.0 ? Math.min(5, activePool.size()) : Math.min(7, activePool.size()));
        }

        for (int i = 0; i < focusLimit; i++) {
            ActionCandidate c = activePool.get(i);
            double gap = Math.max(0.0, bestQ - c.aggregateQ);
            double compWeight = (i == 0) ? 1.45 : (1.2 / (1.0 + gap / 220.0));
            if (i > 0 && gap < 300.0 && c.maxDepth() < activePool.get(0).maxDepth()) {
                compWeight *= 1.35;
            }
            // In COMPLETE_3_THEN_DEEP Phase 2, concentrate deep 6..16 ply planning on Top-4 3-ply survivors
            if (config.complete3PlyFirst() && i >= 4 && c.maxDepth() >= 4) {
                continue;
            }

            for (int j = 0, wn = c.worldlines.size(); j < wn; j++) {
                WorldlineState w = c.worldlines.get(j);
                double p = w.deepenPriority(config.maxDeepDepth(), config.horizonDecayBeyond6()) * compWeight;
                if (p > bestScore) {
                    bestScore = p;
                    bestC = c;
                    bestW = w;
                }
            }
        }
        return bestW != null ? new TaskChoice(TaskType.DEEPEN, bestC, bestW, bestScore) : null;
    }

    private TaskChoice selectNextTask(
            TaskChoice widen,
            TaskChoice verify,
            TaskChoice refine,
            TaskChoice deepen,
            double rootGap
    ) {
        TaskChoice best = deepen;
        if (verify != null && (best == null || verify.score > best.score)) {
            best = verify;
        }
        if (widen != null && (best == null || widen.score > best.score)) {
            best = widen;
        }
        if (refine != null && (best == null || refine.score > best.score)) {
            best = refine;
        }
        return best;
    }

    private boolean isBudgetExhausted(boolean nodeMode, int totalNodeBudget, long deadlineNs) {
        if (nodeMode) return deepExtender.getNodesVisited() >= totalNodeBudget;
        return System.nanoTime() >= deadlineNs;
    }

    /**
     * Deepens one concrete worldline to {@code targetDepth} using full-window probeAtDepth
     * (never uses unverified cutoffs; updates only this worldline's contribution in Q(a)).
     */
    private boolean deepenWorldline(
            WorldlineState w,
            int myTeam,
            int targetDepth,
            long deadlineNs,
            int totalNodeBudget,
            ModelFidelity fidelity
    ) {
        if (w.isTerminal() || targetDepth <= w.depthSearched) return false;
        long ts = System.nanoTime();
        int nodesBefore = deepExtender.getNodesVisited();
        ArenaEngine child = w.outcome.engine();
        int dEff = child.state.lockedActorUid != null ? (targetDepth + 1) : targetDepth;
        // Phase 1 (targetDepth <= 2 = 3-ply total) uses wideFrontPlies for near-complete 3-ply;
        // Phase 2 (targetDepth >= 4) uses aggressively tapered deep pruning to reach 10-16+ ply!
        int effWide = (targetDepth <= 2) ? config.wideFrontPlies() : 0;
        boolean taperedDeep = config.complete3PlyFirst() && targetDepth >= 4;
        double v = deepExtender.probeAtDepth(child, myTeam, dEff, -1e12, 1e12, deadlineNs, totalNodeBudget, effWide, taperedDeep);
        double costMetric = (totalNodeBudget > 0)
                ? Math.max(1.0, (deepExtender.getNodesVisited() - nodesBefore) / 100.0)
                : (System.nanoTime() - ts) / 1_000_000.0;
        if (Double.isNaN(v)) {
            return false; // Aborted by budget -> do NOT overwrite currentValue!
        }
        w.updateEstimate(SearchValue.heuristicDeep(v, targetDepth, fidelity), costMetric);
        return true;
    }

    /**
     * Deepens a Death's Door worldline using dedicated DD-focused search (prioritizing DD heal,
     * execute, guard, guard-break, stun, and cross-round DD quiescence within the 6-ply horizon).
     */
    private boolean deepenDeathsDoorWorldline(
            WorldlineState w,
            int myTeam,
            int targetDepth,
            long deadlineNs,
            int totalNodeBudget,
            ModelFidelity fidelity
    ) {
        if (w.isTerminal() || targetDepth <= w.ddDepthSearched) return false;
        long ts = System.nanoTime();
        int nodesBefore = deepExtender.getNodesVisited();
        ArenaEngine child = w.outcome.engine();
        int dEff = child.state.lockedActorUid != null ? (targetDepth + 1) : targetDepth;
        double v = deepExtender.probeAtDepth(child, myTeam, dEff, -1e12, 1e12, deadlineNs, totalNodeBudget, 0, false, true);
        double costMetric = (totalNodeBudget > 0)
                ? Math.max(1.0, (deepExtender.getNodesVisited() - nodesBefore) / 100.0)
                : (System.nanoTime() - ts) / 1_000_000.0;
        if (Double.isNaN(v)) {
            return false;
        }
        w.ddDepthSearched = Math.max(w.ddDepthSearched, targetDepth);
        w.updateEstimate(SearchValue.heuristicDeep(v, targetDepth, fidelity), costMetric);
        return true;
    }

    /**
     * REFINE task: upgrades an action's transition model from {@code STRUCTURAL_AOE_FOLDED}
     * to {@code AOE_FOLDED} (full discrete damage/heal PMF), transferring existing deep estimates
     * for matching canonical states and initializing new split states cleanly.
     */
    private void refineActionTransitionFidelity(ArenaEngine engine, ActionCandidate c, int myTeam, double depth0CalOffset) {
        c.refinedToFullDamagePmf = true;
        TransitionConfig finerCfg = TransitionConfig.AOE_FOLDED;
        TransitionResult tr = transitionEngine.expand(engine, c.action, finerCfg);
        if (tr.outcomes().size() <= c.worldlines.size()) {
            c.fidelity = finerCfg.modelFidelity();
            return;
        }

        // Preserve already-computed deep values by CanonicalStateKey!
        Map<CanonicalStateKey, WorldlineState> prevByKey = new HashMap<>(c.worldlines.size() * 2);
        for (WorldlineState w : c.worldlines) {
            prevByKey.put(w.outcome.key(), w);
        }

        List<WorldlineState> upgraded = new ArrayList<>(tr.outcomes().size());
        for (WeightedOutcome o : tr.outcomes()) {
            WorldlineState old = prevByKey.get(o.key());
            if (old != null) {
                WorldlineState nw = new WorldlineState(engine, o, myTeam, evaluator, finerCfg.modelFidelity());
                if (old.depthSearched > 0) {
                    nw.updateEstimate(
                            SearchValue.heuristicDeep(old.currentValue.value(), old.depthSearched, finerCfg.modelFidelity()),
                            old.lastCostMs
                    );
                }
                upgraded.add(nw);
            } else {
                upgraded.add(new WorldlineState(engine, o, myTeam, evaluator, finerCfg.modelFidelity()));
            }
        }
        c.worldlines.clear();
        c.worldlines.addAll(upgraded);
        c.fidelity = finerCfg.modelFidelity();
        c.recompute(depth0CalOffset, config.horizonDecayBeyond6());
    }

    private static int nextEvenDepth(int currentDepth, int maxDepth) {
        int next = (currentDepth < 2) ? 2 : (currentDepth + 2);
        return Math.min(next, maxDepth);
    }
}
