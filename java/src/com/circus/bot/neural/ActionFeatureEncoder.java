package com.circus.bot.neural;

import com.circus.engine.ArenaEngine;
import com.circus.engine.EffectiveStats;
import com.circus.engine.Models;
import com.circus.engine.Models.*;
import com.circus.engine.StatKey;

import java.util.Arrays;

/**
 * Zero-allocation 40-dimensional action-context feature encoder for fast CPU rollout & root policy.
 *
 * Call {@link #beginState(ArenaEngine, int)} once per decision state, then
 * {@link #encode(ArenaEngine, Action, int, double, float[])} for each candidate action.
 * Captures actor state, guard-redirected target state, exact combat interaction math
 * (hit chance, damage fraction, deathblow kill probability, stun probability, heal urgency,
 * stress/DoT impact, permanent setups, riposte hazards, synergy bonuses, and turn economy).
 */
public final class ActionFeatureEncoder {
    public static final int D = 40;

    private final EffectiveStats[] statsCache = new EffectiveStats[8];
    private final float[] projHpFrac = new float[8];
    private final UnitState[] slotUnit = new UnitState[8];
    private int statsValidMask;
    private int myAlive, oppAlive, myReady, oppReady, myDdCount, oppDdCount;
    private float roundInv;

    public ActionFeatureEncoder() {
        for (int i = 0; i < 8; i++) statsCache[i] = new EffectiveStats();
    }

    /** Precompute cheap team summaries once per decision state; compute unit EffectiveStats lazily on demand. */
    public void beginState(ArenaEngine e, int side) {
        myAlive = oppAlive = myReady = oppReady = myDdCount = oppDdCount = 0;
        roundInv = 1f / Math.max(1, e.state.roundNum);
        statsValidMask = 0;
        Arrays.fill(slotUnit, null);
        for (int s = 0; s < 2; s++) {
            var units = e.state.teams[s];
            for (int i = 0, n = units.size(); i < n; i++) {
                UnitState u = units.get(i);
                if (!u.alive || u.isCorpse) continue;
                int slot = 4 * s + u.rank - 1;
                if (slot < 0 || slot >= 8) continue;
                slotUnit[slot] = u;
                float incoming = 0f;
                for (int j = 0, dn = u.dots.size(); j < dn; j++) {
                    ActiveDot dot = u.dots.get(j);
                    if (dot.kind == Models.DOT_HORROR) continue;
                    float amt = dot.amount * Math.min(dot.roundsLeft, 3);
                    incoming += dot.kind == Models.DOT_REGEN ? -amt : amt;
                }
                projHpFrac[slot] = clamp01((u.hp - 0.65f * incoming) / Math.max(1, u.maxHp));
                if (s == side) {
                    myAlive++;
                    if (!u.actedThisRound && !u.stunned) myReady++;
                    if (u.atDeathsDoor) myDdCount++;
                } else {
                    oppAlive++;
                    if (!u.actedThisRound && !u.stunned) oppReady++;
                    if (u.atDeathsDoor) oppDdCount++;
                }
            }
        }
    }

    /** Fast state setup for inner rollout plies: skips DoT/EffectiveStats loops for ~10x higher speed. */
    public void beginStateFast(ArenaEngine e, int side) {
        myAlive = oppAlive = myReady = oppReady = myDdCount = oppDdCount = 0;
        roundInv = 1f / Math.max(1, e.state.roundNum);
        statsValidMask = 0xFF; // disable lazy computeEffectiveStats calls; use heroDef base stats
        Arrays.fill(slotUnit, null);
        for (int s = 0; s < 2; s++) {
            var units = e.state.teams[s];
            for (int i = 0, n = units.size(); i < n; i++) {
                UnitState u = units.get(i);
                if (!u.alive || u.isCorpse) continue;
                int slot = 4 * s + u.rank - 1;
                if (slot >= 0 && slot < 8) {
                    projHpFrac[slot] = (float) u.hp / Math.max(1, u.maxHp);
                }
                if (s == side) {
                    myAlive++;
                    if (!u.actedThisRound && !u.stunned) myReady++;
                    if (u.atDeathsDoor) myDdCount++;
                } else {
                    oppAlive++;
                    if (!u.actedThisRound && !u.stunned) oppReady++;
                    if (u.atDeathsDoor) oppDdCount++;
                }
            }
        }
    }

    private double[] lazyStats(ArenaEngine e, UnitState u, int slot) {
        if (slot < 0 || slot >= 8 || slotUnit[slot] != u) return null;
        int bit = 1 << slot;
        if ((statsValidMask & bit) == 0) {
            e.computeEffectiveStats(u, null, "", statsCache[slot]);
            statsValidMask |= bit;
        }
        return statsCache[slot].values;
    }

    /** Encode one legal action into {@code x} (length {@link #D}). */
    public void encode(ArenaEngine e, Action a, int side, double heuristicPrior, float[] x) {
        Arrays.fill(x, 0f);
        x[0] = 1f;
        x[1] = (float) clamp(heuristicPrior / 400.0, -3.0, 6.0);
        x[2] = roundInv;
        x[3] = (myAlive - oppAlive) / 4f;
        x[4] = (myReady - oppReady) / 4f;
        x[5] = myDdCount > 0 ? 1f : 0f;
        x[6] = oppDdCount > 0 ? 1f : 0f;

        if ("PASS".equals(a.kind)) { x[7] = 1f; return; }
        if ("MOVE".equals(a.kind)) { x[8] = 1f; x[9] = a.moveDelta / 2f; return; }
        if (!"SKILL".equals(a.kind)) return;

        UnitState actor = e.findUnit(a.actorUid);
        if (actor == null) return;
        int aSlot = 4 * actor.team + actor.rank - 1;
        double[] aStats = lazyStats(e, actor, aSlot);

        SkillDef sk = actor.heroDef.getSkill(a.skillId);
        if (sk == null) return;

        // Actor state (10..15)
        x[10] = (float) actor.hp / Math.max(1, actor.maxHp);
        x[11] = actor.atDeathsDoor ? 1f : 0f;
        x[12] = actor.stress / 200f;
        x[13] = actor.rank / 4f;
        x[14] = actor.dazed ? 1f : 0f;
        x[15] = Math.min(3f, (float) actor.finaleBonusPct) / 3f;

        // Skill archetype flags (16..23)
        boolean enemyTarget = "enemy".equals(sk.targetTeam);
        x[16] = enemyTarget ? 1f : 0f;
        x[17] = sk.isAoe ? 1f : 0f;
        x[18] = (sk.guardRounds > 0 || sk.guardMeRounds > 0) ? 1f : 0f;
        x[19] = (sk.riposteRounds > 0 || sk.aegisBlocks > 0 || sk.stealthRounds > 0) ? 1f : 0f;
        x[20] = sk.breaksGuard ? 1f : 0f;
        x[21] = (sk.push != 0 || sk.pull != 0 || sk.shuffleTarget || sk.clearsCorpses || sk.deStealth) ? 1f : 0f;
        x[22] = (sk.curesBleed || sk.curesBlight || sk.curesHorror || sk.clearsStun || sk.clearsDebuffs || sk.partyCleanse) ? 1f : 0f;

        // Permanent battle-long buff value (huge in Butcher's Circus!)
        float permSetup = 0f;
        if (sk.selfBuffs != null) {
            for (BuffDef b : sk.selfBuffs) {
                if (b.duration < 0) permSetup += buffScale(b);
            }
        }
        if (sk.partyBuffs != null) {
            for (BuffDef b : sk.partyBuffs) {
                if (b.duration < 0) permSetup += buffScale(b) * Math.max(1, myAlive) * 0.65f;
            }
        }
        x[23] = Math.min(3f, permSetup);

        int tn = a.targetUids.size();
        if (tn == 0) return;

        double baseDmg = actor.isBeast
                ? (actor.heroDef.beastDmgMin + actor.heroDef.beastDmgMax) * 0.5
                : (actor.heroDef.dmgMin + actor.heroDef.dmgMax) * 0.5;
        double accBase = aStats != null ? aStats[StatKey.ACC] : 0.0;
        double dmgBase = 1.0 + (aStats != null ? aStats[StatKey.DMG_PCT] : 0.0);
        double dbChanceBase = aStats != null ? aStats[StatKey.DEATHBLOW_CHANCE] : 0.0;
        double healMult = 1.0 + (aStats != null ? aStats[StatKey.HEAL_DONE_PCT] : 0.0);
        double stressMult = 1.0 + (aStats != null ? aStats[StatKey.STRESS_DMG_PCT] : 0.0);
        double stunBonus = aStats != null ? aStats[StatKey.STUN_CHANCE] : 0.0;

        float totalDmgFrac = 0f, maxKillProb = 0f, maxWoundSq = 0f, totalStressImpact = 0f;
        float maxStunProb = 0f, totalDotImpact = 0f, totalHealImpact = 0f, totalStressHeal = 0f;
        float riposteHazard = 0f, synergyBonus = 0f, targetUnacted = 0f, targetActedStun = 0f;
        float targetDd = 0f, targetProtected = 0f, targetHighStress = 0f, corpseTarget = 0f;

        for (int i = 0; i < tn; i++) {
            UnitState rawT = e.findUnit(a.targetUids.get(i));
            if (rawT == null || !rawT.alive) continue;
            if (rawT.isCorpse) {
                corpseTarget = 1f;
                continue;
            }
            UnitState t = rawT;
            if (enemyTarget && !sk.ignoresGuard && !sk.isAoe && rawT.guardedByUid != null) {
                UnitState g = e.findUnit(rawT.guardedByUid);
                if (g != null && g.alive && !g.isCorpse) t = g;
            }
            int tSlot = 4 * t.team + t.rank - 1;
            double[] tStats = lazyStats(e, t, tSlot);
            float tHpFrac = (float) t.hp / Math.max(1, t.maxHp);
            float tProjHp = (tSlot >= 0 && tSlot < 8) ? projHpFrac[tSlot] : tHpFrac;

            if (!enemyTarget) {
                // Ally / self support interaction
                double rawHeal = ((sk.healMin + sk.healMax) * 0.5 + sk.healPct * t.maxHp) * Math.max(0.1, healMult);
                double regHeal = (sk.regen != null && sk.regen.length >= 2) ? sk.regen[0] * Math.min(sk.regen[1], 3) * 0.65 : 0.0;
                double missing = Math.max(0.0, t.maxHp - t.hp);
                double effHeal = Math.min(missing + (t.atDeathsDoor ? 14.0 : 0.0), rawHeal + regHeal);
                float urgency = t.atDeathsDoor ? 2.4f : (tProjHp < 0.35f ? 1.6f : 1.0f);
                totalHealImpact += (float) (effHeal / Math.max(1.0, t.maxHp)) * urgency;

                double sHeal = sk.stressHeal + sk.partyStressHeal;
                if (sHeal > 0.0 && t.stress > 0) {
                    float sUrgency = t.stress >= 150 ? 2.0f : (t.stress >= 80 ? 1.35f : 0.7f);
                    totalStressHeal += (float) (Math.min(t.stress, sHeal) / 30.0) * sUrgency;
                }
                if (t.atDeathsDoor) targetDd = 1f;
                continue;
            }

            // Enemy-target interaction
            double dodge = tStats != null ? tStats[StatKey.DODGE] : t.heroDef.dodge;
            double prot = tStats != null ? tStats[StatKey.PROT] : t.heroDef.prot;
            double dbRes = tStats != null ? tStats[StatKey.DEATHBLOW_RES] : t.heroDef.deathblowRes;
            double stunRes = tStats != null ? tStats[StatKey.STUN_RES] : t.heroDef.stunRes;
            double stressRes = tStats != null ? tStats[StatKey.STRESS_RES] : t.heroDef.stressRes;

            double hit = ArenaEngine.computeHitChance(sk.acc + accBase, dodge) / 100.0;
            if (t.atDeathsDoor) targetDd = 1f;
            if (!t.actedThisRound && !t.stunned) targetUnacted = 1f;
            if (t.aegisBlocks > 0 || t.guardedByUid != null) targetProtected = 1f;
            if (t.stress >= 130) targetHighStress = 1f;

            float wound = 1f - tProjHp;
            if (wound * wound > maxWoundSq) maxWoundSq = wound * wound;

            if (sk.isAttack && sk.dmgMod > -1.0) {
                double bonus = 0.0;
                if (t.markedRounds > 0) bonus += sk.bonusDmgVsMarked;
                if (t.hasDotKind(Models.DOT_BLEED)) bonus += sk.bonusDmgVsBleed;
                if (t.hasDotKind(Models.DOT_BLIGHT)) bonus += sk.bonusDmgVsBlight;
                if (t.stunned) bonus += sk.bonusDmgVsStunned;
                if (t.guardedByUid != null) bonus += sk.bonusDmgVsGuarded;
                if (bonus > 0.0) synergyBonus = 1f;

                double protMult = sk.armorPiercing ? 1.0 : Math.max(0.05, 1.0 - prot);
                double dmgMult = Math.max(0.05, dmgBase + sk.dmgMod + bonus + (sk.isFinale ? actor.finaleBonusPct : 0.0));
                double aegisMult = t.aegisBlocks > 0 ? 0.05 : 1.0;
                double expectedDmg = baseDmg * dmgMult * protMult * hit * aegisMult;
                totalDmgFrac += (float) (expectedDmg / Math.max(1.0, t.maxHp));

                if (t.atDeathsDoor && t.aegisBlocks == 0) {
                    double dbBonus = sk.deathblowBonus + dbChanceBase;
                    if (t.markedRounds > 0 && ("aimed_shot".equals(sk.id) || "sniper_shot".equals(sk.id))) dbBonus += 30.0;
                    if (t.isAfflicted && "bloodlet".equals(sk.id)) dbBonus += 40.0;
                    double pDb = ArenaEngine.clamp(100.0 - dbRes + dbBonus, 5.0, 100.0) / 100.0;
                    float pKill = (float) (hit * pDb);
                    if (pKill > maxKillProb) maxKillProb = pKill;
                }
                if (sk.triggersRiposte() && t.riposteRounds > 0 && !t.stunned) {
                    riposteHazard = 1f;
                }
            }

            if (sk.stunChance > 0 && !t.stunned) {
                float pStun = (float) (hit * clamp01((float) ((sk.stunChance + stunBonus - stunRes) / 100.0)));
                if (pStun > maxStunProb) maxStunProb = pStun;
                if (t.actedThisRound && pStun > targetActedStun) targetActedStun = pStun;
            }

            double rawStress = (sk.stressDmg + (sk.horror == null ? 0.0 : sk.horror.amount * Math.min(sk.horror.rounds, 3) * 0.7))
                    * Math.max(0.1, stressMult) * Math.max(0.1, 1.0 - stressRes / 100.0);
            if (rawStress > 0.0) {
                float sMult = t.stress >= 140 ? 1.8f : (t.stress >= 80 ? 1.3f : 1.0f);
                totalStressImpact += (float) (hit * rawStress / 30.0) * sMult;
            }

            double dotAmt = 0.0;
            if (sk.bleed != null) dotAmt += sk.bleed.amount * Math.min(sk.bleed.rounds, 3);
            if (sk.blight != null) dotAmt += sk.blight.amount * Math.min(sk.blight.rounds, 3);
            if (dotAmt > 0.0) totalDotImpact += (float) (hit * dotAmt / 15.0);
        }

        // Interaction & target summary features (24..39)
        x[24] = Math.min(3f, totalDmgFrac);
        x[25] = maxKillProb;
        x[26] = maxWoundSq;
        x[27] = Math.min(3f, totalStressImpact);
        x[28] = maxStunProb;
        x[29] = targetActedStun;
        x[30] = Math.min(3f, totalDotImpact);
        x[31] = Math.min(3f, totalHealImpact);
        x[32] = Math.min(3f, totalStressHeal);
        x[33] = riposteHazard;
        x[34] = synergyBonus;
        x[35] = targetDd;
        x[36] = targetUnacted;
        x[37] = targetProtected;
        x[38] = targetHighStress;
        x[39] = corpseTarget;
    }

    private static float buffScale(BuffDef b) {
        return switch (b.statId) {
            case StatKey.DMG_PCT, StatKey.PROT -> (float) (b.value * 3.0);
            case StatKey.DODGE, StatKey.ACC, StatKey.CRIT -> (float) (b.value / 15.0);
            case StatKey.STRESS_RES -> (float) (b.value / 25.0);
            default -> 0f;
        };
    }

    private static float clamp01(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }
    private static double clamp(double v, double lo, double hi) { return v < lo ? lo : (v > hi ? hi : v); }
}
