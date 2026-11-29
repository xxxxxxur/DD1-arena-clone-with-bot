package com.circus.engine;

import com.circus.engine.Models.SkillDef;
import com.circus.engine.Models.UnitState;

/**
 * Pluggable stochastic decision source for {@link ArenaEngine}.
 *
 * When {@code ArenaEngine.chanceOracle == null} (the default), the engine executes its original
 * zero-overhead {@link ArenaEngine.FastRng} path untouched.
 *
 * When a {@code ChanceOracle} is attached, every random event inside {@link ArenaEngine#step}
 * routes through this interface so exact probability-transition enumerators, structural-only
 * expanders, and AoE high-HP folding policies reuse 100% of the authoritative combat rules.
 */
public interface ChanceOracle {
    enum EventKind {
        HIT,
        CRIT,
        DAMAGE_ROLL,
        HEAL_ROLL,
        DEATHBLOW,
        STUN,
        DAZE,
        BLEED,
        BLIGHT,
        HORROR,
        DEBUFF,
        MOVE,
        SHUFFLE_SLOT,
        RANDOM_TARGET,
        STRESS_HEAL_CHANCE,
        RESOLVE_VIRTUE,
        RESOLVE_TRAIT,
        TRAIT_BARK_STRESS
    }

    /** Bernoulli trial with probability {@code pct}% (clamped to [0, 100]). */
    boolean bernoulliPct(double pct, EventKind kind);

    /** Discrete uniform integer in {@code [lo, hi]} inclusive. */
    int uniformIntInclusive(int lo, int hi, EventKind kind);

    /** Discrete uniform integer in {@code [0, bound)}. */
    int uniformInt(int bound, EventKind kind);

    /**
     * Exact discrete damage roll corresponding to:
     * <pre>
     *   u ~ Uniform(lo, hi)
     *   dmg = max(1, ceil(u * scale))
     * </pre>
     * {@code effectiveTargetHp} is the target's remaining HP (or {@link Integer#MAX_VALUE} if
     * clamping overkill damage is not applicable). Any {@code dmg >= effectiveTargetHp} produces
     * the exact same HP=0 state and may be losslessly merged by the oracle.
     */
    int damageRoll(int lo, int hi, double scale, int effectiveTargetHp);

    /**
     * Whether a target of an AoE attack should be folded deterministically (no extra worldlines)
     * rather than expanded into full stochastic branches.
     *
     * Default is {@code false} (exact full expansion for reference solvers).
     */
    default boolean shouldFoldAoeTarget(
            UnitState actor,
            SkillDef sdef,
            UnitState target,
            int maxCritDmg,
            int maxStressDmg
    ) {
        return false;
    }

    /**
     * Notification when a high-HP AoE target was folded deterministically, supplying the exact
     * expected damage and secondary effect metrics so the caller can account for residual
     * additive utility if desired.
     */
    default void onFoldedAoeTarget(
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
        // Optional hook
    }
}
