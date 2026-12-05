package com.circus.bot.neural;

import com.circus.engine.ArenaEngine;
import com.circus.engine.EffectiveStats;
import com.circus.engine.Models;
import com.circus.engine.Models.*;
import com.circus.engine.StatKey;

import java.util.Arrays;

/**
 * Zero-allocation full-information state encoder for Butcher's Circus neural networks.
 *
 * Design goals:
 * 1. Capture ALL critical tactical, trinket, skill, buff/debuff duration, DoT duration,
 *    cooldown/limited-use, status-timer, hero-mechanic, and turn-economy signals.
 * 2. Compress 103 trinkets, 126 skills, and arbitrary buff stacks into a compact,
 *    generalizable 76-dim dense per-unit vector + 18-dim antisymmetric global vector.
 * 3. Zero heap allocations per encode() so CPU leaf evaluation stays under ~10 microseconds.
 */
public final class RichPositionEncoder {
    public static final int BASE_D = 76;
    public static final int HERO_CLASSES = 18;
    public static final int D = BASE_D + HERO_CLASSES; // 94 (76 dense + 18 sparse one-hot hero identity)
    public static final int G = 18;
    public static final int FLAT_SIZE = 8 * D + G;

    public static int heroIndex(String id) {
        if (id == null) return -1;
        return switch (id) {
            case "crusader" -> 0;
            case "highwayman" -> 1;
            case "bounty_hunter" -> 2;
            case "houndmaster" -> 3;
            case "man_at_arms" -> 4;
            case "hellion" -> 5;
            case "leper" -> 6;
            case "flagellant" -> 7;
            case "shieldbreaker" -> 8;
            case "abomination" -> 9;
            case "grave_robber" -> 10;
            case "jester" -> 11;
            case "occultist" -> 12;
            case "plague_doctor" -> 13;
            case "vestal" -> 14;
            case "arbalest" -> 15;
            case "musketeer" -> 16;
            case "antiquarian" -> 17;
            default -> -1;
        };
    }

    public final float[][] row = new float[8][D];
    public final float[] global = new float[G];
    /** Zero-extra-cost tactical micro-anchor (team 0 minus team 1), computed in the same pass as row[][]. */
    public double tacticalAnchorDiff;

    private final EffectiveStats stats = new EffectiveStats();
    private final int[] alive = new int[2];
    private final int[] doors = new int[2];
    private final int[] doorsExposed = new int[2];
    private final int[] ready = new int[2];
    private final int[] readyHealers = new int[2];
    private final int[] dazed = new int[2];
    private final int[] afflicted = new int[2];
    private final int[] corpses = new int[2];
    private final int[] aliveMask = new int[2];
    private final int[] stealthMask = new int[2];
    private final float[] worstExposure = new float[2];
    private final float[] worstStress = new float[2];
    private final float[] totalProjHp = new float[2];
    private final double[] teamTact = new double[2];
    private final double[] teamWorstExpVal = new double[2];

    public void encode(ArenaEngine e) {
        Arrays.fill(alive, 0);
        Arrays.fill(doors, 0);
        Arrays.fill(doorsExposed, 0);
        Arrays.fill(ready, 0);
        Arrays.fill(readyHealers, 0);
        Arrays.fill(dazed, 0);
        Arrays.fill(afflicted, 0);
        Arrays.fill(corpses, 0);
        Arrays.fill(worstExposure, 0f);
        Arrays.fill(worstStress, 0f);
        Arrays.fill(totalProjHp, 0f);
        teamTact[0] = teamTact[1] = 0.0;
        teamWorstExpVal[0] = teamWorstExpVal[1] = 0.0;
        aliveMask[0] = aliveMask[1] = 0;
        stealthMask[0] = stealthMask[1] = 0;

        for (int i = 0; i < 8; i++) {
            Arrays.fill(row[i], 0f);
        }

        // Pass 1: Unit vitality, stress, status timers, DoTs with remaining rounds,
        // full effective combat & resistance stats, buff persistence, trinkets, cooldown load.
        for (int side = 0; side < 2; side++) {
            var units = e.state.teams[side];
            for (int i = 0, n = units.size(); i < n; i++) {
                UnitState u = units.get(i);
                if (u.isCorpse && u.alive) {
                    corpses[side]++;
                    continue;
                }
                if (!u.alive || u.isCorpse) continue;

                int rankBit = 1 << u.rank;
                aliveMask[side] |= rankBit;
                if (u.stealthRounds > 0) stealthMask[side] |= rankBit;

                float[] x = row[4 * side + u.rank - 1];
                alive[side]++;
                if (u.atDeathsDoor) {
                    doors[side]++;
                    if (u.guardedByUid == null && u.stealthRounds <= 0 && u.aegisBlocks <= 0) {
                        doorsExposed[side]++;
                    }
                }
                if (!u.actedThisRound && !u.stunned) ready[side]++;
                if (u.dazed) dazed[side]++;
                if (u.isAfflicted) afflicted[side]++;

                double[] v = e.computeEffectiveStats(u, null, "", stats).values;

                // DoTs broken down by all 4 kinds with duration weighting
                float bleedTotal = 0f, blightTotal = 0f, horrorTotal = 0f, regenTotal = 0f;
                for (int j = 0, dn = u.dots.size(); j < dn; j++) {
                    ActiveDot dot = u.dots.get(j);
                    float effAmt = dot.amount * Math.min(dot.roundsLeft, 3);
                    switch (dot.kind) {
                        case Models.DOT_BLEED -> bleedTotal += effAmt;
                        case Models.DOT_BLIGHT -> blightTotal += effAmt;
                        case Models.DOT_HORROR -> horrorTotal += effAmt;
                        case Models.DOT_REGEN -> regenTotal += effAmt;
                        default -> {}
                    }
                }

                float hpFrac = (float) u.hp / Math.max(1, u.maxHp);
                float netIncoming = bleedTotal + blightTotal - regenTotal;
                float projHpFrac = clamp01((u.hp - 0.65f * netIncoming) / Math.max(1, u.maxHp));
                float lowHpUrgency = Math.max(0f, 0.35f - projHpFrac) / 0.35f;
                float stressFrac = u.stress / 200f;
                float projStress = Math.min(1.1f, (u.stress + 0.70f * horrorTotal) / 200f);
                float stressDanger = Math.max(0f, projStress - 0.65f);

                double baseDmg = u.isBeast
                        ? (u.heroDef.beastDmgMin + u.heroDef.beastDmgMax) * 0.5
                        : (u.heroDef.dmgMin + u.heroDef.dmgMax) * 0.5;

                // Survival & Vitality (0..10)
                x[0] = 1f;
                x[1] = hpFrac;
                x[2] = u.hp / 50f;
                x[3] = u.maxHp / 60f;
                x[4] = flag(u.atDeathsDoor);
                x[5] = (float) v[StatKey.DEATHBLOW_RES] / 100f;
                x[6] = Math.min(2f, u.deathblowResPenalty / 40f);
                x[7] = projHpFrac;
                x[8] = lowHpUrgency;
                x[9] = u.rank / 4f;
                x[10] = (float) baseDmg / 15f;

                // Stress & Resolve (11..16)
                x[11] = stressFrac;
                x[12] = projStress;
                x[13] = stressDanger;
                x[14] = flag(u.isAfflicted);
                x[15] = flag(u.isVirtuous);
                x[16] = (float) v[StatKey.VIRTUE_CHANCE] / 100f;

                // Action Economy & Status Timers (17..29)
                x[17] = flag(u.actedThisRound);
                x[18] = flag(u.stunned);
                x[19] = flag(u.dazed);
                x[20] = flag(u.guardedByUid != null);
                x[21] = flag(u.guardingUid != null);
                x[22] = Math.min(3, u.guardRounds) / 3f;
                x[23] = Math.min(3, u.guardBlockedRounds) / 3f;
                x[24] = Math.min(3, u.aegisBlocks) / 3f;
                x[25] = Math.min(3, u.stealthRounds) / 3f;
                x[26] = Math.min(3, u.riposteRounds) / 3f;
                x[27] = Math.min(3, u.markedRounds) / 3f;
                x[28] = flag(u.isBeast);
                x[29] = Math.min(3f, (float) u.finaleBonusPct) / 3f;

                // All 4 DoTs with remaining duration (30..33)
                x[30] = Math.min(2f, bleedTotal / 24f);
                x[31] = Math.min(2f, blightTotal / 24f);
                x[32] = Math.min(2f, horrorTotal / 45f);
                x[33] = Math.min(2f, regenTotal / 20f);

                // Complete Effective Combat & Resistance Stats (34..51)
                x[34] = (float) v[StatKey.PROT];
                x[35] = (float) v[StatKey.DODGE] / 50f;
                x[36] = (float) v[StatKey.ACC] / 30f;
                x[37] = (float) v[StatKey.DMG_PCT];
                x[38] = (float) v[StatKey.CRIT] / 30f;
                x[39] = (float) v[StatKey.DEATHBLOW_CHANCE] / 100f;
                x[40] = (float) v[StatKey.STRESS_RES] / 50f;
                x[41] = (float) v[StatKey.STUN_RES] / 100f;
                x[42] = (float) v[StatKey.BLEED_RES] / 100f;
                x[43] = (float) v[StatKey.BLIGHT_RES] / 100f;
                x[44] = (float) v[StatKey.DEBUFF_RES] / 100f;
                x[45] = (float) v[StatKey.MOVE_RES] / 100f;
                x[46] = (float) v[StatKey.HEAL_DONE_PCT];
                x[47] = (float) v[StatKey.HEAL_RECV_PCT];
                x[48] = (float) v[StatKey.STRESS_DMG_PCT];
                x[49] = (float) (v[StatKey.STUN_CHANCE] + v[StatKey.BLEED_CHANCE]
                        + v[StatKey.BLIGHT_CHANCE] + v[StatKey.DEBUFF_CHANCE]) / 160f;
                x[50] = (float) v[StatKey.DAMAGE_TAKEN_PCT];
                x[51] = (float) v[StatKey.ARMOR_PIERCE]
                        + (v[StatKey.IGNORE_GUARD] > 0.0 ? 0.5f : 0f)
                        + (v[StatKey.IGNORE_STEALTH] > 0.0 ? 0.5f : 0f);

                // Buff / Debuff persistence (permanent vs expiring) (52..53)
                float permVal = 0f, tempVal = 0f;
                for (int j = 0, bn = u.buffs.size(); j < bn; j++) {
                    ActiveBuff b = u.buffs.get(j);
                    float mag = buffMagnitude(b);
                    if (mag == 0f) continue;
                    if (b.roundsLeft < 0) {
                        permVal += mag;
                    } else {
                        tempVal += mag * (Math.min(3, b.roundsLeft) / 3f);
                    }
                }
                x[52] = clamp(permVal, -2f, 2f);
                x[53] = clamp(tempVal, -2f, 2f);

                // Trinket on-hit & special passive threats (54)
                float trinketThreat = 0f;
                if (u.trinketDefs != null) {
                    for (int j = 0; j < u.trinketDefs.length; j++) {
                        TrinketDef td = u.trinketDefs[j];
                        if (td == null) continue;
                        if (td.onHitStress > 0) trinketThreat += td.onHitStress / 20f;
                        if (td.onHitBleed != null) trinketThreat += (td.onHitBleed.amount * td.onHitBleed.rounds) / 16f;
                        if (td.onHitBlight != null) trinketThreat += (td.onHitBlight.amount * td.onHitBlight.rounds) / 16f;
                    }
                }
                if (u.trinketFlags != 0) {
                    trinketThreat += 0.15f * Integer.bitCount(u.trinketFlags);
                }
                x[54] = Math.min(2.5f, trinketThreat);

                // Cooldown & exhausted-uses fraction (55)
                int blockedSkills = 0;
                SkillDef[] skills = u.equippedSkillDefs;
                if (!u.skillCooldowns.isEmpty() || !u.skillUses.isEmpty()) {
                    for (int si = 0; si < skills.length; si++) {
                        SkillDef s = skills[si];
                        boolean cd = !u.skillCooldowns.isEmpty() && u.skillCooldowns.getOrDefault(s.id, 0) > 0;
                        boolean spent = s.maxUses > 0 && !u.skillUses.isEmpty() && u.skillUses.getOrDefault(s.id, 0) >= s.maxUses;
                        if (cd || spent) blockedSkills++;
                    }
                }
                x[55] = skills.length > 0 ? (float) blockedSkills / skills.length : 0f;

                // Sparse hero class identity one-hot (76..93) — 17 zeros skipped in dense() for ~0ns extra cost
                int hid = heroIndex(u.heroId);
                if (hid >= 0) x[BASE_D + hid] = 1f;

                // Aggregate team exposure & health summaries + zero-extra-cost micro-tactical anchor
                float protFactor = (u.guardedByUid != null || u.stealthRounds > 0 || u.aegisBlocks > 0) ? 0.62f : 1f;
                float exposure = (1f - projHpFrac) * (1f - projHpFrac) * protFactor;
                if (exposure > worstExposure[side]) worstExposure[side] = exposure;
                if (projStress > worstStress[side]) worstStress[side] = projStress;
                totalProjHp[side] += projHpFrac;

                double projHpAbs = projHpFrac * u.maxHp;
                double projStressAbs = projStress * 200.0;
                double unitTact = 1400.0 + 540.0 * projHpFrac + 380.0 * Math.min(1.0, projHpAbs / 14.0)
                        - projStressAbs * 2.8 - Math.max(0.0, projStressAbs - 120.0) * 2.4;
                if (u.atDeathsDoor) unitTact -= 460.0 + 4.0 * u.deathblowResPenalty;
                if (u.stunned) unitTact -= 210.0;
                if (u.riposteRounds > 0) unitTact += 120.0;
                if (u.isAfflicted) unitTact -= 140.0;
                if (u.isVirtuous) unitTact += 180.0;
                unitTact += 260.0 * permVal + 95.0 * tempVal;
                teamTact[side] += unitTact;
            }
        }

        // Pass 2: Full rank-aware skill capabilities & cross-team synergies (56..75)
        for (int side = 0; side < 2; side++) {
            var units = e.state.teams[side];
            for (int i = 0, n = units.size(); i < n; i++) {
                UnitState u = units.get(i);
                if (u.alive && !u.isCorpse) {
                    encodeCapabilities(e, u);
                }
            }
        }
        tacticalAnchorDiff = (teamTact[0] - teamWorstExpVal[0]) - (teamTact[1] - teamWorstExpVal[1]);

        // Global features (G = 18): clean antisymmetric / swap-symmetric layout
        global[0] = e.state.activeTeam == 0 ? 1f : -1f;
        global[1] = e.state.firstTeamThisRound == 1 ? 1f : -1f; // Who moves FIRST next round!
        global[2] = e.state.lockedActorUid == null ? 0f : (e.state.activeTeam == 0 ? 1f : -1f);
        global[3] = (alive[0] - alive[1]) / 4f;
        global[4] = (ready[0] - ready[1]) / 4f;
        global[5] = (dazed[0] - dazed[1]) / 4f;
        global[6] = (corpses[0] - corpses[1]) / 4f;
        global[7] = (float) e.state.roundNum / Math.max(1, e.state.maxRounds);
        global[8] = flag(doorsExposed[0] > 0 && ready[1] > 0);
        global[9] = flag(doorsExposed[1] > 0 && ready[0] > 0);
        global[10] = flag(doors[0] > 0 && readyHealers[0] > 0);
        global[11] = flag(doors[1] > 0 && readyHealers[1] > 0);
        global[12] = worstExposure[0];
        global[13] = worstExposure[1];
        global[14] = worstStress[0];
        global[15] = worstStress[1];
        global[16] = (afflicted[0] - afflicted[1]) / 4f;
        global[17] = (totalProjHp[0] - totalProjHp[1]) / 4f;
    }

    private void encodeCapabilities(ArenaEngine e, UnitState u) {
        int mySide = u.team;
        int oppSide = 1 - mySide;
        float[] x = row[4 * mySide + u.rank - 1];
        boolean canActNow = !u.actedThisRound && !u.stunned;
        int myRankBit = 1 << u.rank;

        double baseDmg = u.isBeast
                ? (u.heroDef.beastDmgMin + u.heroDef.beastDmgMax) * 0.5
                : (u.heroDef.dmgMin + u.heroDef.dmgMax) * 0.5;
        double accBase = x[36] * 30.0;
        double dmgBase = 1.0 + x[37];
        float healMult = Math.max(0.1f, 1f + x[46]);
        float stressMult = Math.max(0.1f, 1f + x[48]);
        float unitDbChance = x[39] * 100f;

        SkillDef[] skills = u.equippedSkillDefs;
        int usableCount = 0;
        boolean unitCanHealNow = false;

        for (int si = 0, sn = skills.length; si < sn; si++) {
            SkillDef s = skills[si];
            if (!e.canUseSkill(u, s)) continue;
            usableCount++;

            if (s.riposteRounds > 0 || s.aegisBlocks > 0) x[72] = 1f;
            if (s.isFinale) x[75] = 1f;
            if (s.selfBuffs != null) {
                for (int bi = 0; bi < s.selfBuffs.length; bi++) {
                    if (s.selfBuffs[bi].duration < 0) { x[75] = 1f; break; }
                }
            }
            if (s.partyBuffs != null) {
                for (int bi = 0; bi < s.partyBuffs.length; bi++) {
                    if (s.partyBuffs[bi].duration < 0) { x[75] = 1f; break; }
                }
            }

            boolean enemy = "enemy".equals(s.targetTeam);
            int targetSide = enemy ? oppSide : mySide;
            int mask = s.targetRankMask & aliveMask[targetSide];
            if (mask == 0) continue;

            if (!enemy) {
                if ("self".equals(s.targetTeam)) mask &= myRankBit;
                else if ("ally_other".equals(s.targetTeam)) mask &= ~myRankBit;
                if (mask == 0) continue;

                int targetsHit = s.isAoe ? Integer.bitCount(mask) : 1;
                float directHeal = (float) (((s.healMin + s.healMax) * 0.5 + s.healPct * 40.0) * healMult);
                if (directHeal > 0f) {
                    if (canActNow) {
                        x[65] = 1f;
                        unitCanHealNow = true;
                    }
                    float scaledHeal = (directHeal * (s.isAoe ? Math.min(targetsHit, 4) * 0.7f : 1f)) / 15f;
                    if (scaledHeal > x[66]) x[66] = Math.min(2.5f, scaledHeal);
                }
                if (s.regen != null && s.regen.length >= 2) {
                    float regVal = (s.regen[0] * Math.min(s.regen[1], 3) * (s.isAoe ? targetsHit * 0.65f : 1f)) / 15f;
                    if (regVal > x[67]) x[67] = Math.min(2.5f, regVal);
                }
                float sHeal = (s.stressHeal * (s.isAoe ? targetsHit * 0.75f : 1f) + s.partyStressHeal * alive[mySide] * 0.75f) / 25f;
                if (sHeal > x[68]) x[68] = Math.min(2.5f, sHeal);
                if (s.curesBleed || s.curesBlight || s.curesHorror || s.clearsStun || s.clearsDebuffs || s.clearsMark || s.partyCleanse) {
                    x[69] = 1f;
                }
                if (s.guardRounds > 0 || s.guardMeRounds > 0) x[70] = 1f;
                continue;
            }

            // Enemy-targeted skill
            if (!s.isAoe && !s.ignoresStealth) {
                mask &= ~stealthMask[targetSide];
                if (mask == 0) continue;
            }
            int targetsHit = s.isAoe ? Integer.bitCount(mask) : 1;

            if (s.breaksGuard) x[71] = 1f;
            if (s.push != 0 || s.pull != 0 || s.shuffleTarget) x[73] = 1f;
            if (s.markRounds > 0 || s.deStealth || s.clearsCorpses) x[74] = 1f;

            // Stress & horror threat
            float perTargetStress = (s.stressDmg + (s.horror == null ? 0f : s.horror.amount * Math.min(s.horror.rounds, 3) * 0.7f)) * stressMult;
            if (perTargetStress > 0f) {
                float singleStress = perTargetStress / 30f;
                if (singleStress > x[60]) x[60] = Math.min(2.5f, singleStress);
                if (s.isAoe) {
                    float aoeStress = (perTargetStress * targetsHit) / 60f;
                    if (aoeStress > x[61]) x[61] = Math.min(2.5f, aoeStress);
                }
            }

            // Stun & daze
            if (s.stunChance > 0) {
                float stunNorm = s.stunChance / 100f;
                if (stunNorm > x[62]) x[62] = Math.min(2f, stunNorm);
            }
            if (s.dazeChance > 0) {
                float dazeNorm = s.dazeChance / 100f;
                if (dazeNorm > x[63]) x[63] = Math.min(2f, dazeNorm);
            }

            // Bleed / Blight infliction (amount * duration)
            float dotThreat = 0f;
            if (s.bleed != null) dotThreat += s.bleed.amount * Math.min(s.bleed.rounds, 3);
            if (s.blight != null) dotThreat += s.blight.amount * Math.min(s.blight.rounds, 3);
            if (dotThreat > 0f) {
                float dotNorm = (dotThreat * (s.isAoe ? targetsHit * 0.65f : 1f)) / 12f;
                if (dotNorm > x[64]) x[64] = Math.min(2.5f, dotNorm);
            }

            // Expected attack damage (including ALL synergy bonuses!) & deathblow threat
            if (s.isAttack && s.dmgMod > -1.0) {
                double skillAcc = s.acc + accBase;
                double skillDmg = dmgBase + s.dmgMod + (s.isFinale ? u.finaleBonusPct : 0.0);
                double aoeExpectedSum = 0.0;
                int baseIdx = 4 * targetSide - 1;
                int m = mask;
                while (m != 0) {
                    int rank = Integer.numberOfTrailingZeros(m);
                    m &= m - 1;
                    float[] t = row[baseIdx + rank];
                    double hit = ArenaEngine.computeHitChance(skillAcc, t[35] * 50.0) / 100.0;
                    double bonus = 0.0;
                    if (t[27] > 0f) bonus += s.bonusDmgVsMarked;
                    if (t[30] > 0f) bonus += s.bonusDmgVsBleed;
                    if (t[31] > 0f) bonus += s.bonusDmgVsBlight;
                    if (t[18] > 0f) bonus += s.bonusDmgVsStunned;
                    if (t[20] > 0f) bonus += s.bonusDmgVsGuarded;
                    double protMult = s.armorPiercing ? 1.0 : Math.max(0.05, 1.0 - t[34]);
                    double vulnMult = Math.max(0.2, 1.0 + t[50]);
                    double expected = baseDmg * Math.max(0.05, skillDmg + bonus) * protMult * vulnMult * hit;
                    aoeExpectedSum += expected;

                    float singleNorm = (float) (expected / 18.0);
                    if (singleNorm > x[57]) x[57] = Math.min(3f, singleNorm);

                    if (t[4] > 0f || t[7] < 0.35f) {
                        double dbBonus = s.deathblowBonus + unitDbChance;
                        if (t[27] > 0f && ("aimed_shot".equals(s.id) || "sniper_shot".equals(s.id))) dbBonus += 30.0;
                        if (t[14] > 0f && "bloodlet".equals(s.id)) dbBonus += 40.0;
                        float dbScore = (float) (hit * (1.0 + dbBonus / 100.0));
                        if (dbScore > x[59]) x[59] = Math.min(2.5f, dbScore);
                    }
                }
                if (s.isAoe) {
                    float aoeNorm = (float) (aoeExpectedSum / 28.0);
                    if (aoeNorm > x[58]) x[58] = Math.min(3f, aoeNorm);
                }
            }
        }

        x[56] = skills.length > 0 ? (float) usableCount / skills.length : 0f;
        if (unitCanHealNow) readyHealers[mySide]++;

        // Fold unit skill power & exposure into zero-cost micro-tactical anchor
        double power = 450.0 * Math.max(x[57], x[58] * 1.15) + 390.0 * x[66] + 180.0 * x[60] + 140.0 * x[62];
        teamTact[mySide] += u.stunned ? 0.48 * power : power;
        float protFactor = (u.guardedByUid != null || u.stealthRounds > 0 || u.aegisBlocks > 0) ? 0.62f : 1f;
        double expVal = (1.0 - x[7]) * (1.0 - x[7]) * protFactor * (480.0 + 0.75 * power);
        if (expVal > teamWorstExpVal[mySide]) teamWorstExpVal[mySide] = expVal;
    }

    private static float buffMagnitude(ActiveBuff b) {
        return switch (b.statId) {
            case StatKey.PROT, StatKey.DMG_PCT -> (float) (b.value * 2.0);
            case StatKey.DODGE, StatKey.ACC, StatKey.CRIT -> (float) (b.value / 25.0);
            case StatKey.STRESS_RES, StatKey.STUN_RES, StatKey.DEATHBLOW_RES -> (float) (b.value / 40.0);
            case StatKey.HEAL_DONE_PCT, StatKey.STRESS_DMG_PCT -> (float) b.value;
            case StatKey.DAMAGE_TAKEN_PCT -> (float) (-b.value * 2.0);
            default -> 0f;
        };
    }

    /** Flatten encoded state into caller buffer of length {@link #FLAT_SIZE}. */
    public void writeFlat(float[] dst, int offset) {
        int p = offset;
        for (int i = 0; i < 8; i++) {
            System.arraycopy(row[i], 0, dst, p, D);
            p += D;
        }
        System.arraycopy(global, 0, dst, p, G);
    }

    /** Build perspective-flipped global feature vector for side 0 or side 1. */
    public static void fillGlobalView(float[] g, int side, float[] dst, int offset) {
        if (side == 0) {
            System.arraycopy(g, 0, dst, offset, G);
            return;
        }
        // Flip signs of difference features; swap team0/team1 pair features; keep roundNum invariant
        dst[offset] = -g[0];
        dst[offset + 1] = -g[1];
        dst[offset + 2] = -g[2];
        dst[offset + 3] = -g[3];
        dst[offset + 4] = -g[4];
        dst[offset + 5] = -g[5];
        dst[offset + 6] = -g[6];
        dst[offset + 7] = g[7];
        dst[offset + 8] = g[9];
        dst[offset + 9] = g[8];
        dst[offset + 10] = g[11];
        dst[offset + 11] = g[10];
        dst[offset + 12] = g[13];
        dst[offset + 13] = g[12];
        dst[offset + 14] = g[15];
        dst[offset + 15] = g[14];
        dst[offset + 16] = -g[16];
        dst[offset + 17] = -g[17];
    }

    private static float flag(boolean b) { return b ? 1f : 0f; }

    private static float clamp01(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }

    private static float clamp(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }
}
