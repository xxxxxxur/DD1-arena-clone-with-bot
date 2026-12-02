package com.circus.bot;

import com.circus.bot.AdaptiveStochasticBot.Mode;
import com.circus.bot.stochastic.AdaptiveSearchScheduler;
import com.circus.bot.stochastic.AdaptiveSearchScheduler.SchedulerConfig;
import com.circus.bot.stochastic.AdaptiveSearchScheduler.SchedulerTelemetry;
import com.circus.bot.stochastic.ExactTransitionEngine;
import com.circus.bot.stochastic.ExactTransitionEngine.ModelFidelity;
import com.circus.bot.stochastic.ExactTransitionEngine.TransitionConfig;
import com.circus.bot.stochastic.ExactTransitionEngine.TransitionResult;
import com.circus.bot.stochastic.LeafEvaluator;
import com.circus.bot.stochastic.SearchValue;
import com.circus.bot.stochastic.WorldlineState;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.*;
import com.circus.engine.Simulator;

import java.util.*;

/**
 * Verifies:
 * 1. Beyond-6-ply horizon weight decay math, monotonicity, and zero sign bias.
 * 2. Cross-round Death's Door lethal risk detection & rescue (even when all enemies acted this round).
 * 3. Dedicated Death's Door worldline budget execution (DD heal, execute, guard, stun).
 * 4. Head-to-head sanity check of COMPLETE_3_THEN_DEEP (horizon decay + DD budget) vs baseline.
 */
public final class DeathsDoorHorizonDecayTest {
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
            System.out.printf("  [PASS] %-58s (%.1f ms)%n", name, ms);
            passed++;
        } catch (Throwable t) {
            System.out.printf("  [FAIL] %-58s -> %s%n", name, t);
            t.printStackTrace(System.out);
            failed++;
        }
    }

    public static void main(String[] args) {
        System.out.println("=== Death's Door Horizon Decay & Dedicated DD Worldline Tests ===");
        runTest("test_horizon_weight_decay_beyond_6_plies", DeathsDoorHorizonDecayTest::testHorizonDecayMath);
        runTest("test_cross_round_deaths_door_rescue_and_detection", DeathsDoorHorizonDecayTest::testCrossRoundDdRescue);
        runTest("test_dedicated_dd_worldline_phase_executes", DeathsDoorHorizonDecayTest::testDedicatedDdPhase);
        runTest("test_ablation_head_to_head_quick_series", DeathsDoorHorizonDecayTest::testQuickHeadToHead);

        System.out.printf("%nSummary: %d passed, %d failed.%n", passed, failed);
        if (failed > 0) System.exit(1);
    }

    private static void testHorizonDecayMath() {
        check(Math.abs(WorldlineState.horizonWeightForDepth(2) - 1.0) < 1e-12, "d=2 weight == 1.0");
        check(Math.abs(WorldlineState.horizonWeightForDepth(4) - 1.0) < 1e-12, "d=4 weight == 1.0");
        check(Math.abs(WorldlineState.horizonWeightForDepth(6) - 1.0) < 1e-12, "d=6 weight == 1.0");

        double w8 = WorldlineState.horizonWeightForDepth(8);
        double w10 = WorldlineState.horizonWeightForDepth(10);
        double w12 = WorldlineState.horizonWeightForDepth(12);
        double w16 = WorldlineState.horizonWeightForDepth(16);
        check(w8 < 1.0 && w10 < w8 && w12 < w10 && w16 < w12 && w16 > 0.0,
                "Monotonic positive decay beyond depth 6: " + w8 + " > " + w10 + " > " + w12 + " > " + w16);

        TeamConfig t0 = TeamConfigStore.get("direct_kill").team().copy();
        TeamConfig t1 = TeamConfigStore.get("direct_kill").team().copy();
        ArenaEngine e = new ArenaEngine(t0, t1, 42L);
        ExactTransitionEngine tx = new ExactTransitionEngine();
        Action act = e.getLegalActions(e.state.activeTeam).get(0);
        TransitionResult tr = tx.expand(e, act, TransitionConfig.STRUCTURAL_AOE_FOLDED);
        WorldlineState wl = new WorldlineState(e, tr.outcomes().get(0), e.state.activeTeam,
                new LeafEvaluator.Balanced(), ModelFidelity.STRUCTURAL_AOE_FOLDED_MODEL);

        // Anchor at depth 6 = +800.0
        wl.updateEstimate(SearchValue.heuristicDeep(800.0, 6, ModelFidelity.STRUCTURAL_AOE_FOLDED_MODEL), 2.0);
        check(Math.abs(wl.effectiveValue(true) - 800.0) < 1e-9, "At d=6 effectiveValue == nearHorizonValue");

        // Deep drift at d=12 = +1400.0 (+600 delta) -> decayed by w12 (~0.304), so ~982.4, NOT 1400
        wl.updateEstimate(SearchValue.heuristicDeep(1400.0, 12, ModelFidelity.STRUCTURAL_AOE_FOLDED_MODEL), 5.0);
        double expected = 800.0 + w12 * 600.0;
        check(Math.abs(wl.effectiveValue(true) - expected) < 1e-9,
                "Decayed d=12 value mismatch: " + wl.effectiveValue(true) + " vs " + expected);
        check(Math.abs(wl.effectiveValue(false) - 1400.0) < 1e-9,
                "Undecayed value preserves raw deep estimate");

        // Zero sign bias check: negative anchor (-800) with same deep value (-800) stays exactly -800!
        WorldlineState wlNeg = new WorldlineState(e, tr.outcomes().get(0), e.state.activeTeam,
                new LeafEvaluator.Balanced(), ModelFidelity.STRUCTURAL_AOE_FOLDED_MODEL);
        wlNeg.updateEstimate(SearchValue.heuristicDeep(-800.0, 6, ModelFidelity.STRUCTURAL_AOE_FOLDED_MODEL), 2.0);
        wlNeg.updateEstimate(SearchValue.heuristicDeep(-800.0, 14, ModelFidelity.STRUCTURAL_AOE_FOLDED_MODEL), 5.0);
        check(Math.abs(wlNeg.effectiveValue(true) - (-800.0)) < 1e-9,
                "Zero sign bias for negative values: " + wlNeg.effectiveValue(true));
    }

    private static void testCrossRoundDdRescue() {
        // End of Round 1: ALL enemies have already acted this round!
        // Opponent (direct_kill) has multiple finishers (SB/HWM/Jester) ready to act first in Round 2,
        // so stunning just one enemy cannot save our Jester at Death's Door -> Vestal MUST heal!
        TeamConfig myTeamCfg = TeamConfigStore.get("direct_kill").team().copy();
        TeamConfig oppTeamCfg = TeamConfigStore.get("direct_kill").team().copy();
        ArenaEngine e = new ArenaEngine(myTeamCfg, oppTeamCfg, 42L);
        e.state.activeTeam = 0;

        // Mark all enemies as having acted this round (simulating end-of-round cross-round lethal risk!)
        for (UnitState u : e.state.teams[1]) {
            u.actedThisRound = true;
        }
        // Mark our first 3 heroes as acted, leaving only Vestal (index 3) to act;
        // put Jester (rank 3, no Aegis) at Death's Door (0 HP) so Team 1 acting first in Round 2 is lethal!
        for (int i = 0; i < 3; i++) {
            e.state.teams[0].get(i).actedThisRound = true;
        }
        UnitState ddAlly = e.state.teams[0].get(2); // Jester
        ddAlly.hp = 0;
        ddAlly.atDeathsDoor = true;

        // Verify WorldlineState detects cross-round enemyLethalRisk and deathsDoorWorldline
        ExactTransitionEngine tx = new ExactTransitionEngine();
        List<Action> legal = e.getLegalActions(0);
        boolean foundLethalRisk = false;
        boolean foundDdWl = false;
        for (Action a : legal) {
            if ("SKILL".equals(a.kind) && !"divine_grace".equals(a.skillId) && !"gods_comfort".equals(a.skillId)) {
                TransitionResult tr = tx.expand(e, a, TransitionConfig.STRUCTURAL_AOE_FOLDED);
                WorldlineState w = new WorldlineState(e, tr.outcomes().get(0), 0,
                        new LeafEvaluator.Balanced(), ModelFidelity.STRUCTURAL_AOE_FOLDED_MODEL);
                foundLethalRisk = w.enemyLethalRisk;
                foundDdWl = w.deathsDoorWorldline;
                break;
            }
        }
        check(foundLethalRisk, "Cross-round ally DD must flag enemyLethalRisk even when all enemies acted");
        check(foundDdWl, "Ally DD must flag deathsDoorWorldline");

        // Verify top-tier COMPLETE_3_THEN_DEEP rescues the DD ally (divine_grace or gods_comfort)
        AdaptiveStochasticBot bot = new AdaptiveStochasticBot(
                "TopBot", 0.25, Mode.COMPLETE_3_THEN_DEEP, 3, true, false, 16, "balanced", null
        );
        bot.setNodeBudget(8000);
        Action chosen = bot.chooseAction(e.getActionObservation(0), e);
        bot.close();
        check(chosen != null && ("divine_grace".equals(chosen.skillId) || "gods_comfort".equals(chosen.skillId)),
                "Expected cross-round DD heal, but chose: " + chosen);
    }

    private static void testDedicatedDdPhase() {
        TeamConfig t0 = TeamConfigStore.get("stun_kill").team().copy();
        TeamConfig t1 = TeamConfigStore.get("direct_kill").team().copy();
        ArenaEngine e = new ArenaEngine(t0, t1, 42L);
        e.state.activeTeam = 0;
        e.state.teams[1].get(0).hp = 0;
        e.state.teams[1].get(0).atDeathsDoor = true;

        AdaptiveStochasticBot bot = new AdaptiveStochasticBot(
                "TopBot", 0.25, Mode.COMPLETE_3_THEN_DEEP, 3, true, false, 16, "balanced", null
        );
        bot.setNodeBudget(8000);
        Action chosen = bot.chooseAction(e.getActionObservation(0), e);
        SchedulerTelemetry tel = bot.lastSchedulerTelemetry();
        bot.close();

        check(chosen != null && "finish_him".equals(chosen.skillId),
                "Expected finish_him on DD enemy, got: " + chosen);
        check(tel != null && tel.verifyTasks() > 0,
                "Dedicated DD worldline phase must execute DD tasks (verifyTasks > 0), got: " + tel);
        check(Math.abs(tel.selectedTotalProbMass() - 1.0) < 1e-10,
                "Full probability mass preserved: " + tel.selectedTotalProbMass());
    }

    private static void testQuickHeadToHead() {
        // 8-game mirrored quick check (4 teams x 2 sides) at 6000 steps/move:
        // NEW COMPLETE_3_THEN_DEEP (horizonDecay + 25% DD budget) vs OLD COMPLETE_3_THEN_DEEP (no decay, no DD budget)
        String[] teams = {"direct_kill", "stun_kill", "iron_wall", "bleed_damage_hybrid"};
        int wins = 0, losses = 0, draws = 0;
        for (String tid : teams) {
            TeamConfig tc = TeamConfigStore.get(tid).team();
            for (int side = 0; side < 2; side++) {
                AdaptiveStochasticBot newBot = new AdaptiveStochasticBot(
                        "NewTop", 0.25, Mode.COMPLETE_3_THEN_DEEP, 3, true, false, 16, "balanced", null
                );
                newBot.setNodeBudget(6000);

                // Legacy COMPLETE_3_THEN_DEEP without horizon decay or DD budget via direct SchedulerConfig
                CircusSearchBot oldExt = new CircusSearchBot("old_ext", 0.5, "balanced", 42L, null, 16, 12, 8);
                SchedulerConfig oldCfg = new SchedulerConfig(
                        true, false, false, false, 8, 8, 16, true, true, 1, false, 0.0
                );
                Bot oldBot = new AbstractBot("OldTop", null) {
                    @Override public boolean requiresUnitObservations() { return false; }
                    @Override public Action chooseAction(Observation obs, ArenaEngine eng) {
                        AdaptiveSearchScheduler s = new AdaptiveSearchScheduler(new LeafEvaluator.Balanced(), oldExt, oldCfg);
                        Action a = s.search(eng, obs.viewerTeam, 250, 6000).selectedAction();
                        return a != null ? a : obs.legalActions.get(0);
                    }
                    @Override public void close() { oldExt.close(); }
                };

                try {
                    Bot b0 = (side == 0) ? newBot : oldBot;
                    Bot b1 = (side == 0) ? oldBot : newBot;
                    Simulator.MatchResult mr = Simulator.runMatch(b0, b1, tc.copy(), tc.copy(), 42L, 20, false);
                    if (mr.winner() < 0) draws++;
                    else if (mr.winner() == side) wins++;
                    else losses++;
                } finally {
                    newBot.close();
                    oldBot.close();
                }
            }
        }
        System.out.printf("    [H2H 6k steps] New(Decay+DD) vs Old(COMPLETE_3_THEN_DEEP): %dW - %dL - %dD%n",
                wins, losses, draws);
        check(wins + draws >= losses, "Expected New(Decay+DD) to match or beat Old baseline");
    }
}
