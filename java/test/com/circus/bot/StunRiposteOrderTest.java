package com.circus.bot;

import com.circus.engine.ArenaEngine;
import com.circus.engine.ChanceOracle;
import com.circus.engine.Models;
import com.circus.engine.Models.Action;
import com.circus.engine.Models.CombatEvent;
import com.circus.engine.Models.HeroLoadout;
import com.circus.engine.Models.TeamConfig;
import com.circus.engine.Models.UnitState;

import java.util.ArrayList;
import java.util.List;

/**
 * Verifies the 4-phase attack + riposte resolution order:
 * 1. Attack deals damage
 * 2. Riposte deals damage (triggers even if the attack will stun the responder)
 * 3. Attack applies secondary effects (stun, debuffs, dots, etc.)
 * 4. Riposte applies secondary effects (e.g., shield_spike bleed)
 */
public final class StunRiposteOrderTest {
    public static void main(String[] args) {
        testStunAttackStillTriggersRiposteIn4Phases();
        testAlreadyStunnedResponderDoesNotRiposte();
        testLethalAttackDoesNotTriggerRiposte();
        System.out.println("ALL StunRiposteOrderTest PASSED (3/3)");
    }

    private static ChanceOracle alwaysHitNoCritOracle() {
        return new ChanceOracle() {
            @Override
            public boolean bernoulliPct(double pct, EventKind kind) {
                return kind != EventKind.CRIT;
            }

            @Override
            public int uniformIntInclusive(int lo, int hi, EventKind kind) {
                return lo;
            }

            @Override
            public int uniformInt(int bound, EventKind kind) {
                return 0;
            }

            @Override
            public int damageRoll(int lo, int hi, double scale, int effectiveTargetHp) {
                return Math.max(1, (int) Math.ceil(lo * scale));
            }
        };
    }

    private static ArenaEngine createDuelEngine(List<String> responderTrinkets) {
        TeamConfig t0 = new TeamConfig("t0", List.of(
                new HeroLoadout("crusader", List.of("stunning_blow", "smite", "bulwark_of_faith", "battle_heal"), List.of(), "A", "Crusader")
        ));
        TeamConfig t1 = new TeamConfig("t1", List.of(
                new HeroLoadout("man_at_arms", List.of("retribution", "crush", "defender", "bolster"), responderTrinkets, "A", "MaA")
        ));
        ArenaEngine engine = new ArenaEngine(t0, t1, 42L);
        engine.state.activeTeam = 0;
        UnitState maa = engine.state.teams[1].get(0);
        maa.riposteRounds = 2;
        maa.stunned = false;
        return engine;
    }

    private static void testStunAttackStillTriggersRiposteIn4Phases() {
        ArenaEngine engine = createDuelEngine(List.of("shield_spike"));
        UnitState crusader = engine.state.teams[0].get(0);
        UnitState maa = engine.state.teams[1].get(0);
        int crusaderHpBefore = crusader.hp;
        int maaHpBefore = maa.hp;

        engine.chanceOracle = alwaysHitNoCritOracle();

        Action stunningBlow = Action.skill(crusader.uid, "stunning_blow", List.of(maa.uid));
        List<CombatEvent> events = engine.step(stunningBlow);

        if (maa.hp >= maaHpBefore) {
            throw new AssertionError("Phase 1 failed: MaA should have taken damage from stunning_blow");
        }
        if (crusader.hp >= crusaderHpBefore) {
            throw new AssertionError("Phase 2 failed: Crusader should have taken Riposte damage even though stunning_blow stuns");
        }
        if (!maa.stunned) {
            throw new AssertionError("Phase 3 failed: MaA should be stunned after Riposte");
        }
        if (!crusader.hasDotKind(Models.DOT_BLEED)) {
            throw new AssertionError("Phase 4 failed: Crusader should have shield_spike bleed from Riposte");
        }

        int idxAttackHit = -1;
        int idxRiposteHit = -1;
        int idxAttackStun = -1;
        int idxRiposteBleed = -1;
        for (int i = 0; i < events.size(); i++) {
            CombatEvent ev = events.get(i);
            if ("HIT".equals(ev.type) && "stunning_blow".equals(ev.data.get("skill_id"))) {
                idxAttackHit = i;
            } else if ("HIT".equals(ev.type) && "riposte".equals(ev.data.get("skill_id"))) {
                idxRiposteHit = i;
            } else if ("STATUS_APPLIED".equals(ev.type) && "stun".equals(ev.data.get("status"))
                    && maa.uid.equals(ev.data.get("unit_uid"))) {
                idxAttackStun = i;
            } else if ("STATUS_APPLIED".equals(ev.type) && "bleed".equals(ev.data.get("status"))
                    && crusader.uid.equals(ev.data.get("unit_uid"))) {
                idxRiposteBleed = i;
            }
        }
        if (!(idxAttackHit >= 0 && idxRiposteHit > idxAttackHit && idxAttackStun > idxRiposteHit && idxRiposteBleed > idxAttackStun)) {
            List<String> summary = new ArrayList<>();
            for (CombatEvent ev : events) summary.add(ev.type + ":" + ev.data);
            throw new AssertionError("4-phase order violated: attackHit=" + idxAttackHit
                    + " riposteHit=" + idxRiposteHit + " attackStun=" + idxAttackStun
                    + " riposteBleed=" + idxRiposteBleed + " events=" + summary);
        }
        System.out.println("  [PASS] testStunAttackStillTriggersRiposteIn4Phases (idx: "
                + idxAttackHit + " < " + idxRiposteHit + " < " + idxAttackStun + " < " + idxRiposteBleed + ")");
    }

    private static void testAlreadyStunnedResponderDoesNotRiposte() {
        ArenaEngine engine = createDuelEngine(List.of());
        UnitState crusader = engine.state.teams[0].get(0);
        UnitState maa = engine.state.teams[1].get(0);
        maa.stunned = true;
        int crusaderHpBefore = crusader.hp;

        engine.chanceOracle = alwaysHitNoCritOracle();

        engine.step(Action.skill(crusader.uid, "smite", List.of(maa.uid)));
        if (crusader.hp != crusaderHpBefore) {
            throw new AssertionError("Already-stunned responder should NOT riposte");
        }
        System.out.println("  [PASS] testAlreadyStunnedResponderDoesNotRiposte");
    }

    private static void testLethalAttackDoesNotTriggerRiposte() {
        ArenaEngine engine = createDuelEngine(List.of());
        UnitState crusader = engine.state.teams[0].get(0);
        UnitState maa = engine.state.teams[1].get(0);
        maa.hp = 0;
        maa.atDeathsDoor = true;
        int crusaderHpBefore = crusader.hp;

        engine.chanceOracle = alwaysHitNoCritOracle();

        engine.step(Action.skill(crusader.uid, "smite", List.of(maa.uid)));
        if (maa.alive && !maa.isCorpse) {
            throw new AssertionError("MaA should have been killed by deathblow");
        }
        if (crusader.hp != crusaderHpBefore) {
            throw new AssertionError("Killed responder should NOT riposte");
        }
        System.out.println("  [PASS] testLethalAttackDoesNotTriggerRiposte");
    }
}
