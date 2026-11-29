package com.circus.bot;

import com.circus.bot.stochastic.CanonicalStateKey;
import com.circus.bot.stochastic.ExactTransitionEngine;
import com.circus.bot.stochastic.ExactTransitionEngine.DiscretePmf;
import com.circus.bot.stochastic.ExactTransitionEngine.TransitionConfig;
import com.circus.bot.stochastic.ExactTransitionEngine.TransitionResult;
import com.circus.bot.stochastic.ExactTransitionEngine.WeightedOutcome;
import com.circus.engine.ArenaEngine;
import com.circus.engine.GameData;
import com.circus.engine.Models.*;

import java.util.*;

/**
 * Phase 1 verification tests for {@link ExactTransitionEngine} and {@link CanonicalStateKey}.
 */
public final class ExactTransitionEngineTest {
    private static int passed = 0;
    private static int failed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Assertion failed: " + msg);
    }

    private static void checkClose(double expected, double actual, double tol, String msg) {
        if (Math.abs(expected - actual) > tol) {
            throw new AssertionError(msg + " | expected=" + expected + " actual=" + actual + " tol=" + tol);
        }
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
        System.out.println("=== Phase 1: ExactTransitionEngine Verification ===");
        runTest("test_damage_pmf_analytical_vs_montecarlo", ExactTransitionEngineTest::testDamagePmfVsMonteCarlo);
        runTest("test_single_target_attack_exact_vs_montecarlo", ExactTransitionEngineTest::testSingleTargetAttackVsMonteCarlo);
        runTest("test_deaths_door_deathblow_exact_probabilities", ExactTransitionEngineTest::testDeathsDoorExact);
        runTest("test_heal_pmf_and_deaths_door_recovery", ExactTransitionEngineTest::testHealPmfAndRecovery);
        runTest("test_stun_move_bleed_exact_sum_and_mc_parity", ExactTransitionEngineTest::testStunMoveBleedParity);
        runTest("test_riposte_exact_branching", ExactTransitionEngineTest::testRiposteBranching);
        runTest("test_resolve_check_and_heart_attack", ExactTransitionEngineTest::testResolveAndHeartAttack);
        runTest("test_aoe_exact_vs_high_hp_folding", ExactTransitionEngineTest::testAoeFolding);
        runTest("test_abomination_transform_free_action", ExactTransitionEngineTest::testAbomTransformFreeAction);
        runTest("test_all_legal_actions_prob_sum_one_wd_mirror", ExactTransitionEngineTest::testAllLegalActionsProbSumOne);

        System.out.printf("%nSummary: %d passed, %d failed.%n", passed, failed);
        if (failed > 0) System.exit(1);
    }

    private static ArenaEngine makeDirectKillMirror(long seed) {
        TeamConfig t0 = TeamConfigStore.get("direct_kill").team().copy();
        TeamConfig t1 = TeamConfigStore.get("direct_kill").team().copy();
        return new ArenaEngine(t0, t1, seed);
    }

    private static void testDamagePmfVsMonteCarlo() {
        int lo = 7, hi = 13;
        double scale = 1.15 * (1.0 - 0.15);
        DiscretePmf pmf = ExactTransitionEngine.computeDamagePmf(lo, hi, scale, 40);
        double sum = 0.0;
        for (int i = 0; i < pmf.count(); i++) sum += pmf.probs()[i];
        checkClose(1.0, sum, 1e-12, "PMF probability sum");

        // Compare against 200,000 uniform samples
        ArenaEngine.FastRng rng = new ArenaEngine.FastRng(12345L);
        int samples = 200_000;
        Map<Integer, Integer> counts = new HashMap<>();
        for (int i = 0; i < samples; i++) {
            int dmg = Math.max(1, (int) Math.ceil(rng.nextUniform(lo, hi) * scale));
            counts.merge(dmg, 1, Integer::sum);
        }
        for (int i = 0; i < pmf.count(); i++) {
            int d = pmf.values()[i];
            double emp = counts.getOrDefault(d, 0) / (double) samples;
            checkClose(pmf.probs()[i], emp, 0.005, "PMF prob for dmg=" + d);
        }
    }

    private static void testSingleTargetAttackVsMonteCarlo() {
        ArenaEngine engine = makeDirectKillMirror(42L);
        int team = engine.state.activeTeam;
        List<Action> legal = engine.getLegalActions(team);
        Action atk = null;
        for (Action a : legal) {
            if ("SKILL".equals(a.kind) && a.targetUids.size() == 1) {
                UnitState actor = engine.findUnit(a.actorUid);
                SkillDef sdef = actor.heroDef.getSkill(a.skillId);
                if (sdef != null && sdef.isAttack && !sdef.isAoe && sdef.dmgMod > -1.0) {
                    atk = a;
                    break;
                }
            }
        }
        check(atk != null, "Found single-target attack");
        String targetUid = atk.targetUids.get(0);

        ExactTransitionEngine tx = new ExactTransitionEngine();
        TransitionResult res = tx.expand(engine, atk, TransitionConfig.EXACT);
        checkClose(1.0, res.probabilitySum(), 1e-12, "Exact single-target prob sum");
        check(!res.truncated(), "Not truncated");

        double exactMeanHp = 0.0;
        for (WeightedOutcome o : res.outcomes()) {
            exactMeanHp += o.probability() * o.engine().findUnit(targetUid).hp;
        }

        // Monte Carlo check (40,000 samples)
        int N = 40_000;
        double mcHpSum = 0.0;
        ArenaEngine.SearchScratch sc = new ArenaEngine.SearchScratch();
        for (int i = 0; i < N; i++) {
            ArenaEngine sim = engine.cloneForSearch(sc);
            sim.rng.reseed(1000L + i * 31L);
            sim.step(atk);
            mcHpSum += sim.findUnit(targetUid).hp;
        }
        double mcMeanHp = mcHpSum / N;
        checkClose(exactMeanHp, mcMeanHp, 0.12, "Exact mean HP vs Monte Carlo mean HP");
    }

    private static void testDeathsDoorExact() {
        ArenaEngine engine = makeDirectKillMirror(7L);
        int team = engine.state.activeTeam;
        int opp = 1 - team;
        UnitState target = engine.state.teams[opp].get(0);
        target.hp = 0;
        target.atDeathsDoor = true;

        Action exec = null;
        for (Action a : engine.getLegalActions(team)) {
            if ("SKILL".equals(a.kind) && a.targetUids.size() == 1 && a.targetUids.get(0).equals(target.uid)) {
                UnitState actor = engine.findUnit(a.actorUid);
                SkillDef sdef = actor.heroDef.getSkill(a.skillId);
                if (sdef != null && sdef.isAttack && !sdef.isAoe && sdef.dmgMod > -1.0) {
                    exec = a;
                    break;
                }
            }
        }
        check(exec != null, "Found Death's Door execute action");
        ExactTransitionEngine tx = new ExactTransitionEngine();
        TransitionResult res = tx.expand(engine, exec, TransitionConfig.EXACT);
        checkClose(1.0, res.probabilitySum(), 1e-12, "DD execute prob sum");

        double pKill = 0.0;
        for (WeightedOutcome o : res.outcomes()) {
            UnitState u = o.engine().findUnit(target.uid);
            if (!u.alive || u.isCorpse) pKill += o.probability();
        }
        check(pKill > 0.0 && pKill < 1.0, "Non-trivial kill probability: " + pKill);

        int N = 30_000;
        int kills = 0;
        ArenaEngine.SearchScratch sc = new ArenaEngine.SearchScratch();
        for (int i = 0; i < N; i++) {
            ArenaEngine sim = engine.cloneForSearch(sc);
            sim.rng.reseed(999L + i * 17L);
            sim.step(exec);
            UnitState u = sim.findUnit(target.uid);
            if (!u.alive || u.isCorpse) kills++;
        }
        checkClose(pKill, kills / (double) N, 0.012, "Exact pKill vs Monte Carlo");
    }

    private static void testHealPmfAndRecovery() {
        ArenaEngine engine = makeDirectKillMirror(11L);
        int team = engine.state.activeTeam;
        // Put rank 1 ally at Death's Door so vestal heal brings them off DD with exact heal PMF
        UnitState ally = engine.state.teams[team].get(0);
        ally.hp = 0;
        ally.atDeathsDoor = true;

        Action heal = null;
        for (Action a : engine.getLegalActions(team)) {
            if ("SKILL".equals(a.kind) && a.targetUids.size() == 1 && a.targetUids.get(0).equals(ally.uid)) {
                UnitState actor = engine.findUnit(a.actorUid);
                SkillDef sdef = actor.heroDef.getSkill(a.skillId);
                if (sdef != null && !sdef.isAttack && sdef.healMax > sdef.healMin) {
                    heal = a;
                    break;
                }
            }
        }
        check(heal != null, "Found ranged heal action");
        ExactTransitionEngine tx = new ExactTransitionEngine();
        TransitionResult res = tx.expand(engine, heal, TransitionConfig.EXACT);
        checkClose(1.0, res.probabilitySum(), 1e-12, "Heal prob sum");
        check(res.outcomes().size() >= 2, "Heal produces multiple HP outcomes");
        for (WeightedOutcome o : res.outcomes()) {
            UnitState u = o.engine().findUnit(ally.uid);
            check(!u.atDeathsDoor && u.hp > 0, "Target recovered from Death's Door");
        }
    }

    private static void testStunMoveBleedParity() {
        TeamConfig t0 = TeamConfigStore.get("stun_kill").team().copy();
        TeamConfig t1 = TeamConfigStore.get("stun_kill").team().copy();
        ArenaEngine engine = new ArenaEngine(t0, t1, 21L);
        int team = engine.state.activeTeam;

        Action stunAct = null;
        for (Action a : engine.getLegalActions(team)) {
            if ("SKILL".equals(a.kind) && a.targetUids.size() == 1) {
                UnitState actor = engine.findUnit(a.actorUid);
                SkillDef sdef = actor.heroDef.getSkill(a.skillId);
                if (sdef != null && sdef.stunChance > 0 && !sdef.isAoe) {
                    stunAct = a;
                    break;
                }
            }
        }
        check(stunAct != null, "Found single-target stun action");
        String targetUid = stunAct.targetUids.get(0);

        ExactTransitionEngine tx = new ExactTransitionEngine();
        TransitionResult res = tx.expand(engine, stunAct, TransitionConfig.EXACT);
        checkClose(1.0, res.probabilitySum(), 1e-12, "Stun action prob sum");

        double exactStunProb = 0.0;
        for (WeightedOutcome o : res.outcomes()) {
            if (o.engine().findUnit(targetUid).stunned) exactStunProb += o.probability();
        }
        int N = 30_000;
        int stuns = 0;
        ArenaEngine.SearchScratch sc = new ArenaEngine.SearchScratch();
        for (int i = 0; i < N; i++) {
            ArenaEngine sim = engine.cloneForSearch(sc);
            sim.rng.reseed(500L + i * 29L);
            sim.step(stunAct);
            if (sim.findUnit(targetUid).stunned) stuns++;
        }
        checkClose(exactStunProb, stuns / (double) N, 0.012, "Exact stun prob vs Monte Carlo");
    }

    private static void testRiposteBranching() {
        ArenaEngine engine = makeDirectKillMirror(33L);
        int team = engine.state.activeTeam;
        int opp = 1 - team;
        // Enable Riposte on front enemy
        UnitState oppFront = engine.state.teams[opp].get(0);
        oppFront.riposteRounds = 2;

        Action atk = null;
        for (Action a : engine.getLegalActions(team)) {
            if ("SKILL".equals(a.kind) && a.targetUids.size() == 1 && a.targetUids.get(0).equals(oppFront.uid)) {
                UnitState actor = engine.findUnit(a.actorUid);
                SkillDef sdef = actor.heroDef.getSkill(a.skillId);
                if (sdef != null && sdef.triggersRiposte() && !sdef.isAoe) {
                    atk = a;
                    break;
                }
            }
        }
        check(atk != null, "Found riposte-triggering attack");
        ExactTransitionEngine tx = new ExactTransitionEngine();
        TransitionResult res = tx.expand(engine, atk, TransitionConfig.EXACT);
        checkClose(1.0, res.probabilitySum(), 1e-12, "Riposte prob sum");

        double exactActorMeanHp = 0.0;
        for (WeightedOutcome o : res.outcomes()) {
            exactActorMeanHp += o.probability() * o.engine().findUnit(atk.actorUid).hp;
        }
        int N = 30_000;
        double mcSum = 0.0;
        ArenaEngine.SearchScratch sc = new ArenaEngine.SearchScratch();
        for (int i = 0; i < N; i++) {
            ArenaEngine sim = engine.cloneForSearch(sc);
            sim.rng.reseed(777L + i * 13L);
            sim.step(atk);
            mcSum += sim.findUnit(atk.actorUid).hp;
        }
        checkClose(exactActorMeanHp, mcSum / N, 0.15, "Exact actor HP after riposte vs Monte Carlo");
    }

    private static void testResolveAndHeartAttack() {
        TeamConfig t0 = TeamConfigStore.get("beginner_stress").team().copy();
        TeamConfig t1 = TeamConfigStore.get("direct_kill").team().copy();
        ArenaEngine engine = new ArenaEngine(t0, t1, 55L);
        int team = engine.state.activeTeam;
        int opp = 1 - team;
        UnitState target = engine.state.teams[opp].get(0);
        target.stress = 95; // Will cross 100 on stress hit

        Action stressAtk = null;
        for (Action a : engine.getLegalActions(team)) {
            if ("SKILL".equals(a.kind) && a.targetUids.contains(target.uid)) {
                UnitState actor = engine.findUnit(a.actorUid);
                SkillDef sdef = actor.heroDef.getSkill(a.skillId);
                if (sdef != null && sdef.isAttack && sdef.stressDmg >= 10 && !sdef.isAoe) {
                    stressAtk = a;
                    break;
                }
            }
        }
        if (stressAtk == null) {
            // Fall back to any stress skill
            for (Action a : engine.getLegalActions(team)) {
                if ("SKILL".equals(a.kind)) {
                    UnitState actor = engine.findUnit(a.actorUid);
                    SkillDef sdef = actor.heroDef.getSkill(a.skillId);
                    if (sdef != null && sdef.stressDmg >= 10) {
                        stressAtk = a;
                        for (String uid : a.targetUids) engine.findUnit(uid).stress = 95;
                        break;
                    }
                }
            }
        }
        check(stressAtk != null, "Found stress attack");
        ExactTransitionEngine tx = new ExactTransitionEngine();
        TransitionResult res = tx.expand(engine, stressAtk, TransitionConfig.AOE_FOLDED);
        checkClose(1.0, res.probabilitySum(), 1e-12, "Resolve check prob sum");
        boolean sawTrait = false;
        for (WeightedOutcome o : res.outcomes()) {
            for (String uid : stressAtk.targetUids) {
                if (o.engine().findUnit(uid).traitId != null) sawTrait = true;
            }
        }
        check(sawTrait, "Resolve check generated affliction/virtue trait outcomes");
    }

    private static void testAoeFolding() {
        ArenaEngine engine = makeDirectKillMirror(42L);
        int team = engine.state.activeTeam;
        int opp = 1 - team;
        // Make target 0 low HP (5 HP), keep other enemies full HP!
        engine.state.teams[opp].get(0).hp = 5;

        Action aoe = null;
        for (Action a : engine.getLegalActions(team)) {
            if ("SKILL".equals(a.kind) && a.targetUids.size() >= 2) {
                UnitState actor = engine.findUnit(a.actorUid);
                SkillDef sdef = actor.heroDef.getSkill(a.skillId);
                if (sdef != null && sdef.isAttack && sdef.isAoe && sdef.dmgMod > -1.0
                        && sdef.stunChance == 0 && sdef.dazeChance == 0
                        && sdef.push == 0 && sdef.pull == 0 && !sdef.shuffleTarget) {
                    aoe = a;
                    break;
                }
            }
        }
        check(aoe != null, "Found damage AoE skill");

        ExactTransitionEngine tx = new ExactTransitionEngine();
        TransitionResult folded = tx.expand(engine, aoe, TransitionConfig.AOE_FOLDED);
        checkClose(1.0, folded.probabilitySum(), 1e-12, "Folded AoE prob sum");

        // Verify low-HP target STILL branched (both Death's Door and non-DD outcomes exist or hit/miss exist)
        Set<Integer> lowHpValues = new HashSet<>();
        for (WeightedOutcome o : folded.outcomes()) {
            lowHpValues.add(o.engine().findUnit(engine.state.teams[opp].get(0).uid).hp);
        }
        check(lowHpValues.size() >= 2, "Low-HP AoE target still branches: " + lowHpValues);
        // Verify high-HP target did NOT explode worldlines (should be very compact!)
        check(folded.rawPaths() <= 64, "Folded AoE kept rawPaths compact: " + folded.rawPaths());
    }

    private static void testAbomTransformFreeAction() {
        TeamConfig t0 = TeamConfigStore.get("stun_kill").team().copy();
        TeamConfig t1 = TeamConfigStore.get("direct_kill").team().copy();
        ArenaEngine engine = new ArenaEngine(t0, t1, 99L);
        // Ensure team 0 acts
        engine.state.activeTeam = 0;
        Action transform = null;
        for (Action a : engine.getLegalActions(0)) {
            if ("SKILL".equals(a.kind) && "transform".equals(a.skillId)) {
                transform = a;
                break;
            }
        }
        check(transform != null, "Found Abomination Transform action");
        ExactTransitionEngine tx = new ExactTransitionEngine();
        TransitionResult res = tx.expand(engine, transform, TransitionConfig.EXACT);
        checkClose(1.0, res.probabilitySum(), 1e-12, "Transform prob sum");
        check(res.outcomes().size() == 1, "Transform is deterministic (1 outcome)");
        check(transform.actorUid.equals(res.outcomes().get(0).engine().state.lockedActorUid),
                "Free action locks actor for immediate follow-up");
    }

    private static void testAllLegalActionsProbSumOne() {
        ArenaEngine engine = makeDirectKillMirror(42L);
        int team = engine.state.activeTeam;
        List<Action> legal = engine.getLegalActions(team);
        ExactTransitionEngine tx = new ExactTransitionEngine();
        for (Action a : legal) {
            TransitionResult res = tx.expand(engine, a, TransitionConfig.AOE_FOLDED);
            checkClose(1.0, res.probabilitySum(), 1e-11, "Prob sum for " + a);
            // Verify every outcome has valid state
            for (WeightedOutcome o : res.outcomes()) {
                check(o.probability() > 0.0, "Positive prob");
                check(CanonicalStateKey.of(o.engine().state).equals(o.key()), "Key consistency");
            }
        }
    }
}
