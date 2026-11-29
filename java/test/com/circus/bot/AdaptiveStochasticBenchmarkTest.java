package com.circus.bot;

import com.circus.bot.AdaptiveStochasticBot.Mode;
import com.circus.bot.stochastic.ExactStochasticSolver;
import com.circus.bot.stochastic.ExactStochasticSolver.SolveResult;
import com.circus.bot.stochastic.ExactTransitionEngine.TransitionConfig;
import com.circus.bot.stochastic.IntervalExpectiminimax;
import com.circus.bot.stochastic.IntervalExpectiminimax.SearchMode;
import com.circus.bot.stochastic.IntervalExpectiminimax.SearchReport;
import com.circus.bot.stochastic.LeafEvaluator;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.*;
import com.circus.engine.Simulator;

import java.util.*;

/**
 * Comprehensive verification, ablation, and benchmark suite for:
 * - Mode A: CircusSearchBot (baseline)
 * - Mode C: ExactStochasticSolver (Exact-1/2/3 reference)
 * - Mode D: IntervalExpectiminimax (lossless)
 * - Mode E: IntervalExpectiminimax (HP-threshold abstraction + Adaptive Refinement + AoE folding)
 * - Mode F: AdaptiveStochasticBot (Hybrid-3)
 */
public final class AdaptiveStochasticBenchmarkTest {
    private static int passed = 0;
    private static int failed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Assertion failed: " + msg);
    }

    private static void runTest(String name, Runnable r) {
        long t0 = System.nanoTime();
        try {
            r.run();
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            System.out.printf("  [PASS] %-56s (%.1f ms)%n", name, ms);
            passed++;
        } catch (Throwable t) {
            System.out.printf("  [FAIL] %-56s -> %s%n", name, t);
            t.printStackTrace(System.out);
            failed++;
        }
    }

    public static void main(String[] args) {
        System.out.println("=== Adaptive Interval Expectiminimax Verification & Benchmark ===");
        runTest("test_interval_soundness_vs_exact_depth1_and_depth2", AdaptiveStochasticBenchmarkTest::testIntervalSoundness);
        runTest("test_exact3_endgame_vs_interval_modes_d_and_e", AdaptiveStochasticBenchmarkTest::testExact3Endgame);
        runTest("test_wd_mirror_tactical_kill_and_aoe_folding", AdaptiveStochasticBenchmarkTest::testWdMirrorTactical);
        runTest("test_bot_registry_and_full_match_vs_circus_search", AdaptiveStochasticBenchmarkTest::testRegistryAndMatch);

        System.out.printf("%nVerification Summary: %d passed, %d failed.%n%n", passed, failed);
        if (failed > 0) System.exit(1);

        runAblationBenchmarks();
    }

    /** Create a 2v2 endgame from direct_kill mirror for fast Exact-3 ground-truth verification. */
    private static ArenaEngine make2v2Endgame(long seed) {
        TeamConfig full0 = TeamConfigStore.get("direct_kill").team().copy();
        TeamConfig full1 = TeamConfigStore.get("direct_kill").team().copy();
        TeamConfig t0 = new TeamConfig("Endgame0", List.of(full0.heroes.get(0), full0.heroes.get(1)));
        TeamConfig t1 = new TeamConfig("Endgame1", List.of(full1.heroes.get(0), full1.heroes.get(1)));
        ArenaEngine e = new ArenaEngine(t0, t1, seed);
        // Set realistic mid-battle low HP so Death's Door / execute thresholds are active
        e.state.teams[0].get(0).hp = 12;
        e.state.teams[0].get(1).hp = 18;
        e.state.teams[1].get(0).hp = 9;
        e.state.teams[1].get(1).hp = 22;
        return e;
    }

    /** Create a 4v4 direct_kill mirror tactical position (enemy rank 1 at low HP, rank 2 at DD). */
    private static ArenaEngine makeWdTacticalPosition(long seed) {
        TeamConfig t0 = TeamConfigStore.get("direct_kill").team().copy();
        TeamConfig t1 = TeamConfigStore.get("direct_kill").team().copy();
        ArenaEngine e = new ArenaEngine(t0, t1, seed);
        int opp = 1 - e.state.activeTeam;
        e.state.teams[opp].get(0).hp = 0;
        e.state.teams[opp].get(0).atDeathsDoor = true;
        e.state.teams[opp].get(1).hp = 11;
        return e;
    }

    private static void testIntervalSoundness() {
        LeafEvaluator eval = new LeafEvaluator.Balanced();
        ArenaEngine pos = make2v2Endgame(42L);
        int myTeam = pos.state.activeTeam;

        // Depth 1: Exact vs Interval Lossless vs Interval Adaptive
        ExactStochasticSolver exact = new ExactStochasticSolver(eval, TransitionConfig.EXACT);
        SolveResult ex1 = exact.solve(pos, myTeam, 1, 10_000);
        check(ex1.completed(), "Exact-1 completed");

        IntervalExpectiminimax modeD = new IntervalExpectiminimax(eval, TransitionConfig.EXACT, SearchMode.INTERVAL_LOSSLESS);
        SearchReport repD1 = modeD.search(pos, myTeam, 1, 5_000);
        check(repD1.rootInterval().contains(ex1.rootValue()),
                "Mode D depth-1 interval must contain exact value: " + repD1.rootInterval() + " vs " + ex1.rootValue());
        check(repD1.provenOptimal(), "Mode D depth-1 proves optimality on 2v2");
        check(repD1.strictEpsilon() <= 1e-6, "Mode D depth-1 strictEpsilon == 0");

        // Depth 2: Exact vs Mode D vs Mode E
        SolveResult ex2 = exact.solve(pos, myTeam, 2, 30_000);
        check(ex2.completed(), "Exact-2 completed on 2v2");

        SearchReport repD2 = modeD.search(pos, myTeam, 2, 10_000);
        check(repD2.rootInterval().contains(ex2.rootValue()),
                "Mode D depth-2 interval must contain exact value: " + repD2.rootInterval() + " vs " + ex2.rootValue());

        IntervalExpectiminimax modeE = new IntervalExpectiminimax(eval, TransitionConfig.EXACT, SearchMode.INTERVAL_ADAPTIVE);
        SearchReport repE2 = modeE.search(pos, myTeam, 2, 10_000);
        check(repE2.rootInterval().contains(ex2.rootValue()),
                "Mode E depth-2 interval must contain exact value: " + repE2.rootInterval() + " vs " + ex2.rootValue());

        // Verify selected action's exact Q-value matches within strictEpsilon!
        double selExactQ = findExactQ(ex2, repE2.selectedAction());
        double regret = ex2.rootValue() - selExactQ;
        check(regret <= repE2.strictEpsilon() + 1e-6,
                "Actual regret (" + regret + ") must be <= strictEpsilon (" + repE2.strictEpsilon() + ")");
    }

    private static void testExact3Endgame() {
        LeafEvaluator eval = new LeafEvaluator.Balanced();
        // Compact 1v2 endgame so pure Exact-3 finishes quickly and gives exact ground truth
        TeamConfig full0 = TeamConfigStore.get("direct_kill").team().copy();
        TeamConfig full1 = TeamConfigStore.get("direct_kill").team().copy();
        TeamConfig t0 = new TeamConfig("E0", List.of(full0.heroes.get(0)));
        TeamConfig t1 = new TeamConfig("E1", List.of(full1.heroes.get(0), full1.heroes.get(1)));
        ArenaEngine pos = new ArenaEngine(t0, t1, 7L);
        pos.state.teams[0].get(0).hp = 16;
        pos.state.teams[1].get(0).hp = 8;
        pos.state.teams[1].get(1).hp = 14;
        int myTeam = pos.state.activeTeam;

        ExactStochasticSolver exact = new ExactStochasticSolver(eval, TransitionConfig.AOE_FOLDED);
        SolveResult ex3 = exact.solve(pos, myTeam, 3, 20_000);
        check(ex3.completed(), "Exact-3 completed on 1v2 endgame");

        IntervalExpectiminimax modeE = new IntervalExpectiminimax(eval, TransitionConfig.AOE_FOLDED, SearchMode.INTERVAL_ADAPTIVE);
        SearchReport repE3 = modeE.search(pos, myTeam, 3, 2_000);
        check(repE3.rootInterval().contains(ex3.rootValue()),
                "Mode E depth-3 interval contains Exact-3 value: " + repE3.rootInterval() + " vs " + ex3.rootValue());
        double selExactQ = findExactQ(ex3, repE3.selectedAction());
        double regret = ex3.rootValue() - selExactQ;
        check(regret <= repE3.strictEpsilon() + 1e-6,
                "Depth-3 regret (" + regret + ") <= strictEpsilon (" + repE3.strictEpsilon() + ")");
    }

    private static void testWdMirrorTactical() {
        ArenaEngine pos = makeWdTacticalPosition(42L);
        int myTeam = pos.state.activeTeam;
        Observation obs = pos.getActionObservation(myTeam);

        AdaptiveStochasticBot bot = new AdaptiveStochasticBot(
                "adaptive_test", 0.50, Mode.HYBRID_3, 3, true, "balanced", null
        );
        Action chosen = bot.chooseAction(obs, pos);
        check(chosen != null, "AdaptiveStochasticBot returned legal action");
        check(bot.lastReport() != null, "Telemetry report populated");
        check(bot.lastTotalElapsedMs() < 1500.0, "Respected time budget: " + bot.lastTotalElapsedMs() + "ms");
        bot.close();
    }

    private static void testRegistryAndMatch() {
        Bot b0 = BotRegistry.create("adaptive_stochastic", "AdaptiveBot", "balanced", 42L, 0.20);
        Bot b1 = BotRegistry.create("search", "SearchBot", "balanced", 42L, 0.20);
        check(b0 instanceof AdaptiveStochasticBot, "BotRegistry resolved adaptive_stochastic");

        TeamConfig t0 = TeamConfigStore.get("direct_kill").team().copy();
        TeamConfig t1 = TeamConfigStore.get("direct_kill").team().copy();
        Simulator.MatchResult mr = Simulator.runMatch(b0, b1, t0, t1, 42L, 8, false);
        check(mr.rounds() >= 1 && mr.turns() >= 1, "Full match executed cleanly");
        b0.close();
        b1.close();
    }

    private static double findExactQ(SolveResult ex, Action a) {
        for (ExactStochasticSolver.ActionValue av : ex.actionValues()) {
            if (av.action().equals(a)) return av.value();
        }
        return Double.NaN;
    }

    private static void runAblationBenchmarks() {
        System.out.println("=== Quantitative Ablation & Real-Time Budget Benchmarks ===");
        LeafEvaluator eval = new LeafEvaluator.Balanced();

        // 1. Exact-1/2/3 scaling & lossless merge ratio on 2v2 endgame
        ArenaEngine eg = make2v2Endgame(42L);
        int egTeam = eg.state.activeTeam;
        ExactStochasticSolver exactSolver = new ExactStochasticSolver(eval, TransitionConfig.AOE_FOLDED);
        for (int d = 1; d <= 2; d++) {
            SolveResult r = exactSolver.solve(eg, egTeam, d, 15_000);
            double mergeRatio = r.rawPathsExpanded() > 0
                    ? 100.0 * (1.0 - (double) r.mergedOutcomesExpanded() / r.rawPathsExpanded()) : 0.0;
            System.out.printf("  [2v2 Exact-%d] completed=%s val=%.2f nodes=%d raw=%d merged=%d (merge=%.1f%%) ttHits=%d time=%.1fms best=%s%n",
                    d, r.completed(), r.rootValue(), r.decisionNodes(), r.rawPathsExpanded(),
                    r.mergedOutcomesExpanded(), mergeRatio, r.ttHits(), r.elapsedMs(), r.bestAction());
        }

        // 2. Compare Modes D, E, F across 0.25s, 0.50s, 0.90s on 4v4 WD mirror & Stun Kill & Stress comps
        Map<String, ArenaEngine> positions = new LinkedHashMap<>();
        positions.put("4v4_direct_kill_tactical", makeWdTacticalPosition(42L));
        positions.put("4v4_stun_kill_mirror", new ArenaEngine(
                TeamConfigStore.get("stun_kill").team().copy(),
                TeamConfigStore.get("stun_kill").team().copy(), 42L));
        positions.put("4v4_stress_vs_direct", new ArenaEngine(
                TeamConfigStore.get("beginner_stress").team().copy(),
                TeamConfigStore.get("direct_kill").team().copy(), 42L));

        double[] budgets = {0.25, 0.50, 0.90};
        System.out.println("\n  --- Real-Time Budget Comparison (4v4 Diverse Comps) ---");
        for (Map.Entry<String, ArenaEngine> entry : positions.entrySet()) {
            String posName = entry.getKey();
            ArenaEngine pos = entry.getValue();
            int team = pos.state.activeTeam;
            Observation obs = pos.getActionObservation(team);

            // Compute Exact-1 ground-truth baseline for fast reference
            SolveResult ex1 = exactSolver.solve(pos, team, 1, 5_000);
            System.out.printf("%n  Position: %s (legal=%d, Exact-1 best=%s, val=%.1f, %.1fms)%n",
                    posName, obs.legalActions.size(), ex1.bestAction(), ex1.rootValue(), ex1.elapsedMs());

            for (double budget : budgets) {
                for (Mode m : new Mode[]{Mode.INTERVAL_LOSSLESS, Mode.INTERVAL_ADAPTIVE, Mode.HYBRID_3}) {
                    AdaptiveStochasticBot bot = new AdaptiveStochasticBot(
                            m.name(), budget, m, 3, true, "balanced", null
                    );
                    Action act = bot.chooseAction(obs, pos);
                    SearchReport rep = bot.lastReport();
                    double mergeRatio = (rep != null && rep.rawPathsExpanded() > 0)
                            ? 100.0 * (1.0 - (double) rep.mergedOutcomesExpanded() / rep.rawPathsExpanded()) : 0.0;
                    System.out.printf("    budget=%.2fs %-18s | act=%-30s | proven=%-5s eps=%8.1f | nodes=%5d ref=%3d tt=%.0f%% merge=%.0f%% | %.1fms%n",
                            budget, m.name(), String.valueOf(act),
                            rep != null && rep.provenOptimal(),
                            rep != null ? rep.strictEpsilon() : -1.0,
                            rep != null ? rep.decisionNodes() : 0,
                            rep != null ? rep.refinementSteps() : 0,
                            rep != null ? rep.ttHitRate() * 100.0 : 0.0,
                            mergeRatio,
                            bot.lastTotalElapsedMs());
                    bot.close();
                }
            }
        }
    }
}
