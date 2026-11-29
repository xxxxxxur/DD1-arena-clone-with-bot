package com.circus.bot.stochastic;

import com.circus.engine.ArenaEngine;
import com.circus.engine.ChanceOracle;
import com.circus.engine.Models;
import com.circus.engine.Models.Action;
import com.circus.engine.Models.ActiveDot;
import com.circus.engine.Models.SkillDef;
import com.circus.engine.Models.UnitState;

import java.util.*;

/**
 * Exact probability-transition engine built directly on top of {@link ArenaEngine} via
 * {@link ChanceOracle}.
 *
 * Reuses 100% of the authoritative combat rules (hit, crit, damage PMF, heal PMF, deathblow,
 * stun/daze, bleed/blight/horror/debuff, push/pull/shuffle, guard intercept, riposte,
 * resolve check, heart attack, turn-start trait barks, free actions) with zero rule duplication.
 *
 * Supports:
 * - {@link TransitionConfig#EXACT}: complete lossless probability distribution (reference solver).
 * - {@link TransitionConfig#AOE_FOLDED}: exact expansion for single-target and low-HP/structural
 *   AoE targets, while folding high-HP non-critical AoE targets deterministically (zero extra
 *   worldlines, additive utility bonus).
 * - {@link TransitionConfig#STRUCTURAL_AOE_FOLDED}: branches on structural events and collapses
 *   non-lethal damage/heal rolls into compact representatives for fast initial interval bounds.
 */
public final class ExactTransitionEngine {

    public record DiscretePmf(int[] values, double[] probs, int count) {
        public double expectedValue() {
            double e = 0.0;
            for (int i = 0; i < count; i++) e += values[i] * probs[i];
            return e;
        }
    }

    public record WeightedOutcome(
            double probability,
            ArenaEngine engine,
            CanonicalStateKey key,
            /**
             * Residual additive utility (from the acting team's perspective) for folded high-HP
             * AoE secondary effects (expected DoT / stress not already captured by applied chip HP).
             * Always 0.0 in {@link TransitionConfig#EXACT} mode.
             */
            double foldedAoeBonusForActor
    ) {}

    public record TransitionResult(
            List<WeightedOutcome> outcomes,
            int rawPaths,
            int mergedOutcomes,
            double probabilitySum,
            boolean truncated
    ) {}

    public enum ModelFidelity {
        /** 100% exact original game transition distribution (no AoE folding, no damage/heal collapse). */
        EXACT_GAME,
        /** Exact single-target & low-HP/structural AoE; high-HP non-critical AoE folded deterministically. */
        AOE_FOLDED_MODEL,
        /** Structural events exact + AoE high-HP folded + non-lethal damage/heal rolls collapsed. */
        STRUCTURAL_AOE_FOLDED_MODEL
    }

    public record TransitionConfig(
            boolean foldAoeHighHp,
            int aoeLowHpMargin,
            boolean expandDamageRolls,
            boolean expandHealRolls,
            boolean mergeIdenticalStates,
            int maxRawPaths
    ) {
        public ModelFidelity modelFidelity() {
            if (!foldAoeHighHp && expandDamageRolls && expandHealRolls && maxRawPaths == Integer.MAX_VALUE) {
                return ModelFidelity.EXACT_GAME;
            }
            if (expandDamageRolls && expandHealRolls) {
                return ModelFidelity.AOE_FOLDED_MODEL;
            }
            return ModelFidelity.STRUCTURAL_AOE_FOLDED_MODEL;
        }
        public static final TransitionConfig EXACT = new TransitionConfig(
                false, 0, true, true, true, Integer.MAX_VALUE
        );

        public static final TransitionConfig EXACT_UNMERGED = new TransitionConfig(
                false, 0, true, true, false, Integer.MAX_VALUE
        );

        public static final TransitionConfig AOE_FOLDED = new TransitionConfig(
                true, 8, true, true, true, 4096
        );

        public static final TransitionConfig STRUCTURAL_AOE_FOLDED = new TransitionConfig(
                true, 8, false, false, true, 1024
        );
    }

    private final ArenaEngine.SearchScratch scratch = new ArenaEngine.SearchScratch();

    /**
     * Analytically computes the exact discrete integer damage PMF for:
     * <pre>
     *   u ~ Uniform(lo, hi)
     *   dmg = max(1, ceil(u * scale))
     * </pre>
     * Any {@code dmg >= effectiveTargetHp} is losslessly merged into {@code effectiveTargetHp}
     * (when {@code effectiveTargetHp > 0}) because HP clamps at 0.
     */
    public static DiscretePmf computeDamagePmf(int lo, int hi, double scale, int effectiveTargetHp) {
        if (hi <= lo || scale <= 0.0) {
            int d = Math.max(1, (int) Math.ceil(lo * Math.max(0.0, scale)));
            if (effectiveTargetHp > 0 && d > effectiveTargetHp) d = effectiveTargetHp;
            return new DiscretePmf(new int[]{d}, new double[]{1.0}, 1);
        }
        int minDmg = Math.max(1, (int) Math.ceil(lo * scale));
        int maxDmg = Math.max(1, (int) Math.ceil(hi * scale));
        if (minDmg >= maxDmg) {
            int d = (effectiveTargetHp > 0 && minDmg > effectiveTargetHp) ? effectiveTargetHp : minDmg;
            return new DiscretePmf(new int[]{d}, new double[]{1.0}, 1);
        }

        double span = hi - lo;
        int cap = (effectiveTargetHp > 0 && effectiveTargetHp < maxDmg) ? effectiveTargetHp : maxDmg;
        int maxSlots = Math.max(1, cap - minDmg + 1);
        int[] vals = new int[maxSlots];
        double[] probs = new double[maxSlots];
        int count = 0;
        double overkillProb = 0.0;

        for (int k = minDmg; k <= maxDmg; k++) {
            double uLo = (k == 1) ? lo : Math.max(lo, (k - 1.0) / scale);
            double uHi = Math.min(hi, k / scale);
            double p = (uHi - uLo) / span;
            if (p <= 1e-15) continue;
            if (effectiveTargetHp > 0 && k >= effectiveTargetHp) {
                overkillProb += p;
            } else {
                vals[count] = k;
                probs[count] = p;
                count++;
            }
        }
        if (overkillProb > 1e-15) {
            vals[count] = effectiveTargetHp;
            probs[count] = overkillProb;
            count++;
        }
        if (count == 0) {
            int d = Math.min(effectiveTargetHp > 0 ? effectiveTargetHp : minDmg, minDmg);
            return new DiscretePmf(new int[]{Math.max(1, d)}, new double[]{1.0}, 1);
        }
        // Normalize tiny floating-point rounding drift
        double sum = 0.0;
        for (int i = 0; i < count; i++) sum += probs[i];
        if (sum > 0.0 && Math.abs(sum - 1.0) > 1e-15) {
            for (int i = 0; i < count; i++) probs[i] /= sum;
        }
        return new DiscretePmf(vals, probs, count);
    }

    /**
     * Enumerate all successor states and exact conditional probabilities for {@code (engine, action)}.
     */
    public TransitionResult expand(ArenaEngine engine, Action action, TransitionConfig cfg) {
        if (engine.state.finished) {
            CanonicalStateKey k = CanonicalStateKey.of(engine.state);
            return new TransitionResult(
                    List.of(new WeightedOutcome(1.0, engine.cloneForSearch(scratch), k, 0.0)),
                    1, 1, 1.0, false
            );
        }

        ReplayOracle oracle = new ReplayOracle(cfg);
        Map<CanonicalStateKey, MergedEntry> merged = cfg.mergeIdenticalStates ? new LinkedHashMap<>() : null;
        List<WeightedOutcome> unmerged = cfg.mergeIdenticalStates ? null : new ArrayList<>();

        int rawPaths = 0;
        double probSum = 0.0;
        boolean truncated = false;

        while (true) {
            if (rawPaths >= cfg.maxRawPaths) {
                truncated = true;
                break;
            }
            oracle.beginReplay();
            ArenaEngine sim = engine.cloneForSearch(scratch);
            sim.chanceOracle = oracle;
            sim.step(action);
            sim.chanceOracle = null;

            double p = oracle.pathProb;
            double bonus = oracle.foldedAoeBonus;
            rawPaths++;
            probSum += p;

            CanonicalStateKey key = CanonicalStateKey.of(sim.state);
            if (merged != null) {
                MergedEntry e = merged.get(key);
                if (e == null) {
                    merged.put(key, new MergedEntry(p, sim, key, bonus));
                } else {
                    e.add(p, bonus);
                }
            } else {
                unmerged.add(new WeightedOutcome(p, sim, key, bonus));
            }

            if (!oracle.advanceToNextPath()) {
                break;
            }
        }

        List<WeightedOutcome> out;
        if (merged != null) {
            out = new ArrayList<>(merged.size());
            for (MergedEntry e : merged.values()) {
                out.add(e.toOutcome());
            }
        } else {
            out = unmerged;
        }

        // Sort descending by probability for better Star1 / interval pruning order
        out.sort((a, b) -> Double.compare(b.probability(), a.probability()));

        return new TransitionResult(out, rawPaths, out.size(), probSum, truncated);
    }

    private static final class MergedEntry {
        double prob;
        final ArenaEngine engine;
        final CanonicalStateKey key;
        double weightedBonus;

        MergedEntry(double prob, ArenaEngine engine, CanonicalStateKey key, double bonus) {
            this.prob = prob;
            this.engine = engine;
            this.key = key;
            this.weightedBonus = prob * bonus;
        }

        void add(double p, double bonus) {
            this.prob += p;
            this.weightedBonus += p * bonus;
        }

        WeightedOutcome toOutcome() {
            double avgBonus = prob > 0.0 ? (weightedBonus / prob) : 0.0;
            return new WeightedOutcome(prob, engine, key, avgBonus);
        }
    }

    private static final class BranchFrame {
        final int[] values;
        final double[] probs;
        final int count;
        int cursor;

        BranchFrame(int[] values, double[] probs, int count) {
            this.values = values;
            this.probs = probs;
            this.count = count;
            this.cursor = 0;
        }
    }

    private static final class ReplayOracle implements ChanceOracle {
        private final TransitionConfig cfg;
        private final ArrayList<BranchFrame> stack = new ArrayList<>(16);
        private int depthCursor;
        double pathProb;
        double foldedAoeBonus;

        ReplayOracle(TransitionConfig cfg) {
            this.cfg = cfg;
        }

        void beginReplay() {
            this.depthCursor = 0;
            this.pathProb = 1.0;
            this.foldedAoeBonus = 0.0;
        }

        boolean advanceToNextPath() {
            while (!stack.isEmpty()) {
                BranchFrame top = stack.get(stack.size() - 1);
                if (top.cursor + 1 < top.count) {
                    top.cursor++;
                    return true;
                }
                stack.remove(stack.size() - 1);
            }
            return false;
        }

        private int choose(int[] values, double[] probs, int count) {
            if (count <= 1) return values[0];
            if (depthCursor < stack.size()) {
                BranchFrame f = stack.get(depthCursor++);
                pathProb *= f.probs[f.cursor];
                return f.values[f.cursor];
            }
            BranchFrame f = new BranchFrame(values, probs, count);
            stack.add(f);
            depthCursor++;
            pathProb *= f.probs[0];
            return f.values[0];
        }

        @Override
        public boolean bernoulliPct(double pct, EventKind kind) {
            double p = ArenaEngine.clamp(pct, 0.0, 100.0) / 100.0;
            if (p <= 0.0) return false;
            if (p >= 1.0) return true;
            int choice = choose(new int[]{1, 0}, new double[]{p, 1.0 - p}, 2);
            return choice == 1;
        }

        @Override
        public int uniformIntInclusive(int lo, int hi, EventKind kind) {
            if (hi <= lo) return lo;
            if (kind == EventKind.HEAL_ROLL && !cfg.expandHealRolls) {
                return (lo + hi) / 2;
            }
            int n = hi - lo + 1;
            int[] vals = new int[n];
            double[] probs = new double[n];
            double p = 1.0 / n;
            for (int i = 0; i < n; i++) {
                vals[i] = lo + i;
                probs[i] = p;
            }
            return choose(vals, probs, n);
        }

        @Override
        public int uniformInt(int bound, EventKind kind) {
            if (bound <= 1) return 0;
            int[] vals = new int[bound];
            double[] probs = new double[bound];
            double p = 1.0 / bound;
            for (int i = 0; i < bound; i++) {
                vals[i] = i;
                probs[i] = p;
            }
            return choose(vals, probs, bound);
        }

        @Override
        public int damageRoll(int lo, int hi, double scale, int effectiveTargetHp) {
            DiscretePmf pmf = computeDamagePmf(lo, hi, scale, effectiveTargetHp);
            if (pmf.count == 1) return pmf.values[0];
            if (!cfg.expandDamageRolls) {
                // Structural split: preserve exact probability of dropping target to Death's Door (dmg >= hp),
                // and collapse non-lethal rolls into their conditional expected damage!
                double pLethal = 0.0;
                double nonLethalSum = 0.0;
                double pNonLethal = 0.0;
                for (int i = 0; i < pmf.count; i++) {
                    if (effectiveTargetHp > 0 && pmf.values[i] >= effectiveTargetHp) {
                        pLethal += pmf.probs[i];
                    } else {
                        pNonLethal += pmf.probs[i];
                        nonLethalSum += pmf.probs[i] * pmf.values[i];
                    }
                }
                if (pLethal <= 1e-15) {
                    return Math.max(1, ArenaEngine.pyRound(nonLethalSum / Math.max(1e-15, pNonLethal)));
                }
                if (pNonLethal <= 1e-15) {
                    return effectiveTargetHp;
                }
                int expNonLethal = Math.max(1, Math.min(effectiveTargetHp - 1, ArenaEngine.pyRound(nonLethalSum / pNonLethal)));
                return choose(new int[]{effectiveTargetHp, expNonLethal}, new double[]{pLethal, pNonLethal}, 2);
            }
            return choose(pmf.values, pmf.probs, pmf.count);
        }

        @Override
        public boolean shouldFoldAoeTarget(
                UnitState actor,
                SkillDef sdef,
                UnitState target,
                int maxCritDmg,
                int maxStressDmg
        ) {
            if (!cfg.foldAoeHighHp) return false;
            // Never fold targets with structural risk: Death's Door, Riposte, stun/daze/move,
            // resolve check / heart attack risk, or HP within lethal + margin range!
            if (target.atDeathsDoor || target.hp <= 0) return false;
            if (target.riposteRounds > 0 && sdef.triggersRiposte()) return false;
            if (sdef.stunChance > 0 || sdef.dazeChance > 0 || sdef.push > 0 || sdef.pull > 0 || sdef.shuffleTarget) {
                return false;
            }
            if (maxStressDmg > 0) {
                if (target.stress < ArenaEngine.RESOLVE_CHECK_STRESS && target.stress + maxStressDmg >= ArenaEngine.RESOLVE_CHECK_STRESS) {
                    return false;
                }
                if (target.stress + maxStressDmg >= ArenaEngine.MAX_STRESS) {
                    return false;
                }
            }
            int existingDotDmg = 0;
            for (int i = 0, n = target.dots.size(); i < n; i++) {
                ActiveDot d = target.dots.get(i);
                if (d.kind == Models.DOT_BLEED || d.kind == Models.DOT_BLIGHT) {
                    existingDotDmg += d.amount;
                }
            }
            int dangerThreshold = maxCritDmg + existingDotDmg + cfg.aoeLowHpMargin;
            return target.hp > dangerThreshold;
        }

        @Override
        public void onFoldedAoeTarget(
                UnitState actor,
                SkillDef sdef,
                UnitState target,
                double pHit,
                double pCrit,
                double expectedDmg,
                int appliedChipDmg,
                double expectedStress,
                double expectedDotDmg
        ) {
            // Applied chip HP damage is already reflected in target.hp for evaluateState().
            // Add residual expected fractional HP + DoT + stress value as an additive bonus!
            double residualHp = Math.max(0.0, expectedDmg - appliedChipDmg);
            double bonus = residualHp * 5.0 + expectedDotDmg * 2.5 + expectedStress * 1.4;
            foldedAoeBonus += bonus;
        }
    }
}
