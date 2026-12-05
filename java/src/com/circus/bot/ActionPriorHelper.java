package com.circus.bot;

import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.*;
import com.circus.engine.StatKey;

import java.util.List;
import java.util.Map;

/**
 * Exposes the exact same tactical prior used by {@link NeuralRichBot} so offline policy
 * distillation and online rollout see 100% identical {@code prior} features.
 */
public final class ActionPriorHelper extends CircusSearchBot {
    public record PriorAction(Action action, double prior) {}

    public ActionPriorHelper() {
        super(new BotContext("prior_helper", "prior_helper", null, null, Map.of("profile", "balanced"), 0L, 0.05));
    }

    @Override
    protected double scoreActionEv(ArenaEngine e, Action a, int side, int threats, double danger, boolean dd, boolean corpse) {
        double v = super.scoreActionEv(e, a, side, threats, danger, dd, corpse);
        if (!"SKILL".equals(a.kind)) return v;
        UnitState actor = e.findUnit(a.actorUid);
        if (actor == null) return v;
        SkillDef sk = actor.heroDef.getSkill(a.skillId);
        if (sk == null) return v;
        if (sk.selfBuffs != null) {
            for (BuffDef b : sk.selfBuffs) {
                if (b.duration < 0) {
                    v += b.statId == StatKey.DMG_PCT || b.statId == StatKey.PROT ? 540.0 * b.value
                            : (b.statId == StatKey.ACC || b.statId == StatKey.DODGE ? 7.0 * b.value : 0.0);
                }
            }
        }
        if (sk.partyBuffs != null) {
            for (BuffDef b : sk.partyBuffs) {
                if (b.duration < 0) {
                    v += b.statId == StatKey.DODGE || b.statId == StatKey.STRESS_RES ? 14.0 * b.value : 0.0;
                }
            }
        }
        if (!"enemy".equals(sk.targetTeam)) return v;
        for (int i = 0, tn = a.targetUids.size(); i < tn; i++) {
            UnitState t = e.findUnit(a.targetUids.get(i));
            if (t == null || t.isCorpse) continue;
            if (!sk.ignoresGuard && !sk.isAoe && t.guardedByUid != null) {
                UnitState g = e.findUnit(t.guardedByUid);
                if (g != null && g.alive && !g.isCorpse) t = g;
            }
            double wound = 1.0 - t.hp / (double) Math.max(1, t.maxHp);
            if (sk.dmgMod > -1.0) {
                double hit = Math.min(1.0, Math.max(0.1, (sk.acc - t.heroDef.dodge + 5.0) / 100.0));
                v += hit * (1.0 + sk.dmgMod) * (150.0 * wound * wound + (t.markedRounds > 0 ? 55.0 : 0.0));
                if (sk.triggersRiposte() && t.riposteRounds > 0 && !t.stunned) v -= 145.0;
            }
            if (sk.stunChance > 0 && !t.stunned) {
                v += (t.actedThisRound ? 185.0 : 100.0) * Math.max(0.0, (sk.stunChance - t.heroDef.stunRes) / 100.0);
                if (t.hp == 0 && !dd) v += 120.0;
            }
        }
        return v;
    }

    public List<PriorAction> scoreAll(ArenaEngine engine, int side, List<Action> legal) {
        List<ScoredAction> scored = orderedCandidates(engine, side, legal.size(), null, -1, legal);
        java.util.ArrayList<PriorAction> out = new java.util.ArrayList<>(scored.size());
        for (int i = 0, n = scored.size(); i < n; i++) {
            ScoredAction sa = scored.get(i);
            if (!"SURRENDER".equals(sa.action().kind)) {
                out.add(new PriorAction(sa.action(), sa.score()));
            }
        }
        return out;
    }
}
