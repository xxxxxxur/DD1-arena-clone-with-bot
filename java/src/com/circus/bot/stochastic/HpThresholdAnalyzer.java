package com.circus.bot.stochastic;

import com.circus.bot.stochastic.ExactTransitionEngine.WeightedOutcome;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models;
import com.circus.engine.Models.ActiveDot;
import com.circus.engine.Models.HeroDef;
import com.circus.engine.Models.SkillDef;
import com.circus.engine.Models.UnitState;

import java.util.*;

/**
 * Tactical HP threshold analyzer (Phase 6).
 *
 * Computes reachable single-hit and cumulative-hit damage thresholds from the opponent's
 * equipped skills and active DoTs, then partitions structurally identical successor states
 * that differ only in non-Death's-Door HP into tactically coherent {@link OutcomeGroup}s.
 *
 * IMPORTANT: Grouping is strictly a candidate state abstraction for adaptive refinement.
 * Groups NEVER assume equal value or HP monotonicity; each group retains its exact concrete
 * members and maintains a provably conservative {@link ValueInterval} until refined.
 */
public final class HpThresholdAnalyzer {

    public static final class OutcomeGroup {
        public final List<WeightedOutcome> members;
        public final double totalProbability;
        public final double avgFoldedAoeBonus;
        public final boolean structural;
        public ValueInterval bounds;
        public double heuristicValue;
        public boolean refined;
        public int refinedMembersCount;

        public OutcomeGroup(
                List<WeightedOutcome> members,
                double totalProbability,
                double avgFoldedAoeBonus,
                boolean structural,
                ValueInterval initialBounds,
                double initialHeuristic
        ) {
            this.members = members;
            this.totalProbability = totalProbability;
            this.avgFoldedAoeBonus = avgFoldedAoeBonus;
            this.structural = structural;
            this.bounds = initialBounds;
            this.heuristicValue = initialHeuristic;
            this.refined = false;
            this.refinedMembersCount = 0;
        }
    }

    /**
     * Computes conservative upper-bound single-hit and crit damage threat that {@code attackerTeam}
     * can deal to {@code targetTeam}, used to derive tactical HP thresholds.
     */
    public static int[] computeDamageThresholds(ArenaEngine engine, int targetTeam) {
        int attackerTeam = 1 - targetTeam;
        int maxNormalHit = 6;
        int maxCritHit = 10;

        ArrayList<UnitState> attackers = engine.state.teams[attackerTeam];
        for (int i = 0, n = attackers.size(); i < n; i++) {
            UnitState a = attackers.get(i);
            if (!a.alive || a.isCorpse || a.stunned) continue;
            HeroDef hd = a.heroDef;
            int hi = ("abomination".equals(hd.id) && a.isBeast) ? hd.beastDmgMax : hd.dmgMax;
            for (SkillDef sd : a.equippedSkillDefs) {
                if (sd == null || !sd.isAttack || sd.dmgMod <= -1.0) continue;
                double mult = Math.max(0.2, 1.0 + sd.dmgMod + Math.max(0.0, sd.bonusDmgVsMarked));
                int estNormal = Math.max(1, (int) Math.ceil(hi * mult));
                int estCrit = Math.max(1, (int) Math.ceil(hi * mult * 1.5));
                if (estNormal > maxNormalHit) maxNormalHit = estNormal;
                if (estCrit > maxCritHit) maxCritHit = estCrit;
            }
        }
        return new int[]{maxNormalHit, maxCritHit};
    }

    /**
     * Maps a unit's HP to its tactical threshold bucket:
     * - 0: Death's Door (hp == 0)
     * - 1: DoT lethal range (0 < hp <= dotDmg)
     * - 2: 1-hit lethal range (<= dotDmg + maxNormalHit)
     * - 3: 1-crit lethal range (<= dotDmg + maxCritHit)
     * - 4: 2-hit cumulative lethal range (<= dotDmg + 2 * maxNormalHit)
     * - 5+: safe high-HP bands (quantized by 8 HP)
     */
    public static int hpBucket(UnitState u, int maxNormalHit, int maxCritHit) {
        if (!u.alive) return -2;
        if (u.isCorpse) return -1;
        if (u.atDeathsDoor || u.hp <= 0) return 0;
        int dotDmg = 0;
        for (int i = 0, n = u.dots.size(); i < n; i++) {
            ActiveDot d = u.dots.get(i);
            if (d.kind == Models.DOT_BLEED || d.kind == Models.DOT_BLIGHT) {
                dotDmg += d.amount;
            }
        }
        if (u.hp <= dotDmg) return 1;
        if (u.hp <= dotDmg + maxNormalHit) return 2;
        if (u.hp <= dotDmg + maxCritHit) return 3;
        if (u.hp <= dotDmg + 2 * maxNormalHit) return 4;
        return 5 + (u.hp - (dotDmg + 2 * maxNormalHit)) / 8;
    }

    /**
     * Computes a structural + HP-bucket signature for {@code state}. Two outcomes share the same
     * signature only if every non-HP structural property is identical and every unit's HP falls
     * in the same tactical threshold bucket.
     */
    public static long structuralHpBucketKey(ArenaEngine engine, int[] threshTeam0, int[] threshTeam1) {
        long h = 0x9E3779B97F4A7C15L;
        var s = engine.state;
        h = mix(h, s.roundNum);
        h = mix(h, s.activeTeam);
        h = mix(h, s.finished ? 1L : 0L);
        h = mix(h, s.winner == null ? -1L : s.winner);
        h = mix(h, s.lockedActorUid == null ? 0L : s.lockedActorUid.hashCode());

        for (int t = 0; t < 2; t++) {
            int[] thr = (t == 0) ? threshTeam0 : threshTeam1;
            ArrayList<UnitState> list = s.teams[t];
            for (int i = 0, n = list.size(); i < n; i++) {
                UnitState u = list.get(i);
                int bucket = hpBucket(u, thr[0], thr[1]);
                long flags = (u.alive ? 1L : 0L)
                        | (u.isCorpse ? 2L : 0L)
                        | (u.actedThisRound ? 4L : 0L)
                        | (u.stunned ? 8L : 0L)
                        | (u.dazed ? 16L : 0L)
                        | (u.atDeathsDoor ? 32L : 0L)
                        | (u.isBeast ? 64L : 0L)
                        | (u.isVirtuous ? 128L : 0L)
                        | (u.isAfflicted ? 256L : 0L);
                h = mix(h, ((long) u.rank << 40) | ((long) (bucket + 4) << 28)
                        | ((long) (u.stress / 20) << 16) | flags);
                h = mix(h, ((long) u.markedRounds << 24) | ((long) u.stealthRounds << 16)
                        | ((long) u.riposteRounds << 8) | u.aegisBlocks);
                h = mix(h, ((long) u.deathblowResPenalty << 16) | (u.dots.size() << 8) | u.buffs.size());
                if (u.traitId != null) h = mix(h, u.traitId.hashCode());
                if (u.guardedByUid != null) h = mix(h, u.guardedByUid.hashCode());
            }
        }
        return h;
    }

    /**
     * Partitions exact {@link WeightedOutcome}s into {@link OutcomeGroup}s using tactical HP
     * thresholds, preserving all concrete members for lossless adaptive refinement.
     */
    public static List<OutcomeGroup> groupOutcomes(
            ArenaEngine parentEngine,
            List<WeightedOutcome> outcomes,
            int myTeam,
            int nextDepth,
            LeafEvaluator evaluator
    ) {
        if (outcomes.isEmpty()) return List.of();
        int[] thr0 = computeDamageThresholds(parentEngine, 0);
        int[] thr1 = computeDamageThresholds(parentEngine, 1);

        Map<Long, List<WeightedOutcome>> buckets = new LinkedHashMap<>();
        for (int i = 0, n = outcomes.size(); i < n; i++) {
            WeightedOutcome o = outcomes.get(i);
            long sig = structuralHpBucketKey(o.engine(), thr0, thr1);
            buckets.computeIfAbsent(sig, k -> new ArrayList<>(4)).add(o);
        }

        List<OutcomeGroup> groups = new ArrayList<>(buckets.size());
        for (List<WeightedOutcome> members : buckets.values()) {
            double totalP = 0.0;
            double weightedBonus = 0.0;
            double minLo = Double.POSITIVE_INFINITY;
            double maxHi = Double.NEGATIVE_INFINITY;
            boolean structural = false;

            for (int i = 0, n = members.size(); i < n; i++) {
                WeightedOutcome m = members.get(i);
                totalP += m.probability();
                weightedBonus += m.probability() * m.foldedAoeBonusForActor();
                ValueInterval b = evaluator.provableBounds(m.engine(), myTeam, nextDepth);
                if (b.lower() < minLo) minLo = b.lower();
                if (b.upper() > maxHi) maxHi = b.upper();
                if (isStructuralOutcome(parentEngine, m.engine())) structural = true;
            }
            // Heuristic point estimate from highest-probability representative member (NEVER used as strict bound!)
            WeightedOutcome rep = members.get(0);
            double heur = evaluator.evaluate(rep.engine(), myTeam);
            double avgBonus = totalP > 0.0 ? (weightedBonus / totalP) : 0.0;

            groups.add(new OutcomeGroup(
                    members,
                    totalP,
                    avgBonus,
                    structural,
                    new ValueInterval(minLo, maxHi),
                    heur
            ));
        }
        return groups;
    }

    private static boolean isStructuralOutcome(ArenaEngine before, ArenaEngine after) {
        if (after.state.finished) return true;
        for (int t = 0; t < 2; t++) {
            ArrayList<UnitState> bList = before.state.teams[t];
            ArrayList<UnitState> aList = after.state.teams[t];
            int n = Math.min(bList.size(), aList.size());
            for (int i = 0; i < n; i++) {
                UnitState bu = bList.get(i);
                UnitState au = aList.get(i);
                if (bu.alive != au.alive
                        || bu.isCorpse != au.isCorpse
                        || bu.atDeathsDoor != au.atDeathsDoor
                        || bu.stunned != au.stunned
                        || bu.rank != au.rank
                        || !Objects.equals(bu.traitId, au.traitId)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static long mix(long h, long v) {
        long z = h ^ (v + 0x9E3779B97F4A7C15L);
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
