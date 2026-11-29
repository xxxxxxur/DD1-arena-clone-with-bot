package com.circus.bot;

import com.circus.bot.AdaptiveStochasticBot.Mode;
import com.circus.bot.stochastic.AdaptiveSearchScheduler.SchedulerTelemetry;
import com.circus.bot.stochastic.ExactStochasticSolver;
import com.circus.bot.stochastic.ExactStochasticSolver.SolveResult;
import com.circus.bot.stochastic.ExactTransitionEngine.ModelFidelity;
import com.circus.bot.stochastic.ExactTransitionEngine.TransitionConfig;
import com.circus.bot.stochastic.IntervalExpectiminimax;
import com.circus.bot.stochastic.IntervalExpectiminimax.SearchMode;
import com.circus.bot.stochastic.IntervalExpectiminimax.SearchReport;
import com.circus.bot.stochastic.LeafEvaluator;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.*;
import com.circus.engine.Simulator;

import java.util.*;
import java.util.concurrent.*;

/**
 * Verification, compute-scaling (0.25s / 0.5s / 0.9s / 3.0s), and controlled A-E ablation suite
 * for adaptive budget-allocated stochastic search.
 */
public final class AdaptiveBudgetAblationTest {

    public static void main(String[] args) throws Exception {
        String runMode = args.length > 0 ? args[0] : "all";
        if ("verify".equals(runMode) || "all".equals(runMode)) {
            runInvariantChecks();
            runScalingBenchmark();
        }
        if ("ablation".equals(runMode) || "all".equals(runMode)) {
            double budget = args.length > 1 ? Double.parseDouble(args[1]) : 0.25;
            runAblationTournament(budget, 0);
        }
        if ("nodes".equals(runMode)) {
            int nodeBudget = args.length > 1 ? Integer.parseInt(args[1]) : 6000;
            runAblationTournament(0.25, nodeBudget);
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Assertion failed: " + msg);
    }

    private static void runInvariantChecks() {
        System.out.println("=== 1. Invariant & Epistemology Verification ===");
        TeamConfig t0 = TeamConfigStore.get("direct_kill").team().copy();
        TeamConfig t1 = TeamConfigStore.get("direct_kill").team().copy();
        ArenaEngine pos = new ArenaEngine(t0, t1, 42L);
        int myTeam = pos.state.activeTeam;
        int opp = 1 - myTeam;
        pos.state.teams[opp].get(0).hp = 0;
        pos.state.teams[opp].get(0).atDeathsDoor = true;
        pos.state.teams[myTeam].get(0).hp = 9; // Ally at lethal risk for VERIFY task!

        // Check ModelFidelity strictly distinguishes STRUCTURAL_AOE_FOLDED from EXACT_GAME
        LeafEvaluator eval = new LeafEvaluator.Balanced();
        IntervalExpectiminimax approxSearch = new IntervalExpectiminimax(
                eval, TransitionConfig.STRUCTURAL_AOE_FOLDED, SearchMode.INTERVAL_ADAPTIVE
        );
        SearchReport approxRep = approxSearch.search(pos, myTeam, 2, 250);
        check(approxRep.modelFidelity() == ModelFidelity.STRUCTURAL_AOE_FOLDED_MODEL,
                "Fidelity tagged as STRUCTURAL_AOE_FOLDED_MODEL");
        check(!approxRep.isProvenExactGameOptimal(),
                "Approximate model proof must NEVER report isProvenExactGameOptimal() == true");
        System.out.printf("  [PASS] ModelFidelity distinction: modelProven=%s, exactGameProven=%s, fidelity=%s, depth=%d%n",
                approxRep.provenOptimal(), approxRep.isProvenExactGameOptimal(),
                approxRep.modelFidelity(), approxRep.searchDepth());

        // Check full probability mass preservation & task scheduler execution in Ablation E
        AdaptiveStochasticBot botE = new AdaptiveStochasticBot(
                "SchedE", 0.50, Mode.ADAPTIVE_SCHEDULER, 3, true, false, 8, "balanced", null
        );
        Action a = botE.chooseAction(pos.getActionObservation(myTeam), pos);
        SchedulerTelemetry tel = botE.lastSchedulerTelemetry();
        check(a != null && tel != null, "Scheduler returned action and telemetry");
        check(Math.abs(tel.selectedTotalProbMass() - 1.0) < 1e-10,
                "Full probability mass preserved: " + tel.selectedTotalProbMass());
        check(tel.deepenTasks() + tel.verifyTasks() > 0, "Deepen/Verify tasks executed");
        System.out.printf("  [PASS] Full probability mass = %.12f | tasks: W=%d R=%d D=%d V=%d | reentries=%d lowProbDeep=%d maxD=%d | %.1fms%n%n",
                tel.selectedTotalProbMass(), tel.widenTasks(), tel.refineTasks(),
                tel.deepenTasks(), tel.verifyTasks(), tel.poolReentries(),
                tel.lowProbWorldlinesDeepened(), tel.maxWorldlineDepth(), tel.totalMs());
        botE.close();
    }

    private static void runScalingBenchmark() {
        System.out.println("=== 2. Compute Scaling Benchmark (0.25s / 0.50s / 0.90s / 3.00s) ===");
        LeafEvaluator eval = new LeafEvaluator.Balanced();
        // 2v2 endgame with Exact-2 ground truth + 4v4 direct_kill tactical position
        TeamConfig full0 = TeamConfigStore.get("direct_kill").team().copy();
        TeamConfig full1 = TeamConfigStore.get("direct_kill").team().copy();
        TeamConfig eg0 = new TeamConfig("EG0", List.of(full0.heroes.get(0), full0.heroes.get(1)));
        TeamConfig eg1 = new TeamConfig("EG1", List.of(full1.heroes.get(0), full1.heroes.get(1)));
        ArenaEngine eg = new ArenaEngine(eg0, eg1, 42L);
        eg.state.teams[0].get(0).hp = 12;
        eg.state.teams[0].get(1).hp = 18;
        eg.state.teams[1].get(0).hp = 9;
        eg.state.teams[1].get(1).hp = 22;
        int egTeam = eg.state.activeTeam;
        ExactStochasticSolver exact = new ExactStochasticSolver(eval, TransitionConfig.EXACT);
        SolveResult ex2 = exact.solve(eg, egTeam, 2, 15_000);
        System.out.printf("  [2v2 Exact-2 Ground Truth] best=%s val=%.2f (%.1fms)%n",
                ex2.bestAction(), ex2.rootValue(), ex2.elapsedMs());

        ArenaEngine pos4v4 = new ArenaEngine(full0.copy(), full1.copy(), 42L);
        int myTeam = pos4v4.state.activeTeam;
        int opp = 1 - myTeam;
        pos4v4.state.teams[opp].get(0).hp = 0;
        pos4v4.state.teams[opp].get(0).atDeathsDoor = true;
        pos4v4.state.teams[opp].get(1).hp = 11;
        pos4v4.state.teams[myTeam].get(0).hp = 10;

        double[] budgets = {0.25, 0.50, 0.90, 3.00};
        for (double b : budgets) {
            AdaptiveStochasticBot botA = new AdaptiveStochasticBot(
                    "HYBRID_3", b, Mode.HYBRID_3, 3, true, false, 8, "balanced", null
            );
            Action actA = botA.chooseAction(pos4v4.getActionObservation(myTeam), pos4v4);
            double msA = botA.lastTotalElapsedMs();
            int depthA = botA.lastDeepMaxDepthReached();
            botA.close();

            AdaptiveStochasticBot botE = new AdaptiveStochasticBot(
                    "SCHED_E", b, Mode.ADAPTIVE_SCHEDULER, 3, true, false, 8, "balanced", null
            );
            Action actE = botE.chooseAction(pos4v4.getActionObservation(myTeam), pos4v4);
            SchedulerTelemetry tel = botE.lastSchedulerTelemetry();
            botE.close();

            System.out.printf("  budget=%.2fs | HYBRID_3: act=%-26s maxD=%d (%.0fms) | SCHED_E: act=%-26s maxD=%d W/R/D/V=%d/%d/%d/%d re=%d lowP=%d (%.0fms)%n",
                    b, actA, depthA, msA,
                    actE, tel.maxWorldlineDepth(),
                    tel.widenTasks(), tel.refineTasks(), tel.deepenTasks(), tel.verifyTasks(),
                    tel.poolReentries(), tel.lowProbWorldlinesDeepened(), tel.totalMs());
        }
        System.out.println();
    }

    private record GameStat(
            String teamId,
            int result, // +1 win, -1 loss, 0 draw
            boolean sufferedFirstCasualty,
            List<Double> decisionMs,
            double widenMs,
            double refineMs,
            double deepenMs,
            double verifyMs,
            int reentries,
            int lowProbDeepened
    ) {}

    private static void runAblationTournament(double budget, int nodeBudget) throws Exception {
        int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
        String[] teams = {"direct_kill", "stun_kill", "iron_wall", "iron_hound", "bleed_damage_hybrid", "beginner_stress"};
        long[] seeds = {42L, 101L};

        Mode[] ablations = {
                Mode.HYBRID_3,               // A: Preserved Baseline
                Mode.ADAPTIVE_WORLDLINE,     // B: Adaptive Worldline + Multi-Precision Q(a)
                Mode.ADAPTIVE_REENTRANT,     // C: Re-entrant Root Action Pool
                Mode.ADAPTIVE_DYNAMIC_BUDGET,// D: Dynamic Tier-1/Tier-2 Split
                Mode.ADAPTIVE_SCHEDULER      // E: Full Task Scheduler (WIDEN/REFINE/DEEPEN/VERIFY)
        };
        String[] labels = {
                "A: HYBRID_3 (Preserved Baseline)",
                "B: ADAPTIVE_WORLDLINE (Multi-Precision Q)",
                "C: ADAPTIVE_REENTRANT (Re-entrant Pool)",
                "D: ADAPTIVE_DYNAMIC_BUDGET (Dynamic Split)",
                "E: ADAPTIVE_SCHEDULER (W/R/D/V Full)"
        };

        String budgetDesc = nodeBudget > 0
                ? ("DETERMINISTIC nodeBudget=" + nodeBudget + " nodes/move")
                : String.format("wall-clock budget=%.2fs/move", budget);
        System.out.printf("=== 3. Controlled Ablation Tournament vs CircusSearchBot(Balanced) (%s, 24 games/ablation) ===%n%n", budgetDesc);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int idx = 0; idx < ablations.length; idx++) {
                runSingleAblation(pool, labels[idx], ablations[idx], teams, seeds, budget, nodeBudget);
            }
        } finally {
            pool.shutdown();
        }
    }

    private static void runSingleAblation(
            ExecutorService pool,
            String label,
            Mode mode,
            String[] teamIds,
            long[] seeds,
            double budget,
            int nodeBudget
    ) throws Exception {
        long t0 = System.nanoTime();
        List<Future<GameStat>> futures = new ArrayList<>();

        for (String tid : teamIds) {
            TeamConfig baseTeam = TeamConfigStore.get(tid).team();
            for (long seed : seeds) {
                for (int side = 0; side < 2; side++) {
                    final int s = side;
                    futures.add(pool.submit(() -> playTrackedGame(tid, baseTeam, seed, s, mode, budget, nodeBudget)));
                }
            }
        }

        int wins = 0, losses = 0, draws = 0, firstCasualties = 0, gamesWithDeath = 0;
        double sumW = 0, sumR = 0, sumD = 0, sumV = 0;
        int sumRe = 0, sumLowP = 0;
        List<Double> allLat = new ArrayList<>(512);
        Map<String, int[]> perTeam = new LinkedHashMap<>();
        for (String tid : teamIds) perTeam.put(tid, new int[3]);

        for (Future<GameStat> f : futures) {
            GameStat g = f.get();
            int[] c = perTeam.get(g.teamId());
            if (g.result() > 0) { wins++; c[0]++; }
            else if (g.result() < 0) { losses++; c[1]++; }
            else { draws++; c[2]++; }
            if (g.sufferedFirstCasualty()) firstCasualties++;
            if (g.result() != 0 || g.sufferedFirstCasualty()) gamesWithDeath++;
            allLat.addAll(g.decisionMs());
            sumW += g.widenMs();
            sumR += g.refineMs();
            sumD += g.deepenMs();
            sumV += g.verifyMs();
            sumRe += g.reentries();
            sumLowP += g.lowProbDeepened();
        }

        Collections.sort(allLat);
        double p50 = percentile(allLat, 0.50);
        double p95 = percentile(allLat, 0.95);
        int total = wins + losses + draws;
        double scorePct = 100.0 * (wins + 0.5 * draws) / Math.max(1, total);
        double firstCasPct = 100.0 * firstCasualties / Math.max(1, gamesWithDeath);
        double sec = (System.nanoTime() - t0) / 1_000_000_000.0;

        System.out.println("--- " + label + " ---");
        StringBuilder sb = new StringBuilder("  Per-team: ");
        for (Map.Entry<String, int[]> e : perTeam.entrySet()) {
            sb.append(e.getKey()).append("=").append(e.getValue()[0]).append("-").append(e.getValue()[1]).append("  ");
        }
        System.out.println(sb);
        System.out.printf("  Score: %dW-%dL-%dD (%.1f%%) | FirstCasualty=%.1f%% | Lat P50=%.0fms P95=%.0fms | Reentries=%d LowP=%d | Tasks(s) W=%.1f R=%.1f D=%.1f V=%.1f | wall=%.1fs%n%n",
                wins, losses, draws, scorePct, firstCasPct, p50, p95,
                sumRe, sumLowP, sumW / 1000.0, sumR / 1000.0, sumD / 1000.0, sumV / 1000.0, sec);
    }

    private static GameStat playTrackedGame(
            String teamId,
            TeamConfig baseTeam,
            long seed,
            int adaptiveSide,
            Mode mode,
            double budget,
            int nodeBudget
    ) {
        AdaptiveStochasticBot adaptive = new AdaptiveStochasticBot(
                "Adaptive", budget, mode, 3, true, false, 8, "balanced", null
        );
        CircusSearchBot opp = new CircusSearchBot("Search", budget, "balanced", seed, null, 8, 12, 8);
        if (nodeBudget > 0) {
            adaptive.setNodeBudget(nodeBudget);
            opp.setNodeBudget(nodeBudget);
        }
        List<Double> lat = new ArrayList<>(32);
        double wMs = 0, rMs = 0, dMs = 0, vMs = 0;
        int re = 0, lowP = 0;
        Boolean sufferedFirstCas = null;

        try {
            ArenaEngine engine = new ArenaEngine(baseTeam.copy(), baseTeam.copy(), seed, 25);
            int maxTurns = 25 * 10;
            int turns = 0;
            while (!engine.state.finished && turns < maxTurns) {
                int active = engine.state.activeTeam;
                Observation obs = engine.getActionObservation(active);
                if (obs.legalActions.isEmpty()) break;
                Action act;
                if (active == adaptiveSide) {
                    act = adaptive.chooseAction(obs, engine);
                    lat.add(adaptive.lastTotalElapsedMs());
                    SchedulerTelemetry tel = adaptive.lastSchedulerTelemetry();
                    if (tel != null) {
                        wMs += tel.widenMs();
                        rMs += tel.refineMs();
                        dMs += tel.deepenMs();
                        vMs += tel.verifyMs();
                        re += tel.poolReentries();
                        lowP += tel.lowProbWorldlinesDeepened();
                    }
                } else {
                    act = opp.chooseAction(obs, engine);
                }
                engine.step(act);
                turns++;

                if (sufferedFirstCas == null) {
                    int myAlive = countLiving(engine, adaptiveSide);
                    int oppAlive = countLiving(engine, 1 - adaptiveSide);
                    if (myAlive < 4 || oppAlive < 4) {
                        sufferedFirstCas = (myAlive < oppAlive);
                    }
                }
            }
            int res = (engine.state.winner == null) ? 0 : (engine.state.winner == adaptiveSide ? 1 : -1);
            return new GameStat(teamId, res, Boolean.TRUE.equals(sufferedFirstCas), lat, wMs, rMs, dMs, vMs, re, lowP);
        } finally {
            adaptive.close();
            opp.close();
        }
    }

    private static int countLiving(ArenaEngine engine, int team) {
        int c = 0;
        for (UnitState u : engine.state.teams[team]) {
            if (u.alive && !u.isCorpse) c++;
        }
        return c;
    }

    private static double percentile(List<Double> sorted, double p) {
        if (sorted.isEmpty()) return 0.0;
        int idx = Math.min(sorted.size() - 1, Math.max(0, (int) Math.floor(p * (sorted.size() - 1))));
        return sorted.get(idx);
    }
}
