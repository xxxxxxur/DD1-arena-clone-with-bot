package com.circus.bot.stochastic;

import com.circus.bot.stochastic.ExactTransitionEngine.ModelFidelity;
import com.circus.bot.stochastic.ExactTransitionEngine.WeightedOutcome;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models;
import com.circus.engine.Models.ActiveDot;
import com.circus.engine.Models.UnitState;

import java.util.ArrayList;

/**
 * Multi-precision worldline state representing one concrete successor outcome {@code (p_i, s_i)}
 * of a root action.
 *
 * Each worldline maintains:
 * - Its exact conditional probability {@code p_i} (never dropped, never re-normalized).
 * - Its own searched depth {@code d_i} and typed {@link SearchValue}.
 * - Its near-horizon anchor value ({@code d <= 6}) so long-horizon sampled worldlines beyond
 *   6 plies can be smoothly weight-decayed without introducing sign bias.
 * - Its conservative provable {@link ValueInterval} bounds (strictly separate from heuristics).
 * - Its Death's Door criticality and empirical uncertainty for adaptive budget scheduling.
 */
public final class WorldlineState {
    /** Full-weight near-term horizon (child search depth <= 6 plies). */
    public static final int HORIZON_FULL_WEIGHT_DEPTH = 6;
    /** Exponential weight decay per ply beyond {@link #HORIZON_FULL_WEIGHT_DEPTH}. */
    public static final double HORIZON_DECAY_PER_PLY = 0.82;

    public final WeightedOutcome outcome;
    public final double probability;
    public final double foldedAoeBonusForActor;
    public final double shallowValue;
    public final boolean tacticalDanger;
    public final boolean enemyLethalRisk;
    public final boolean deathsDoorWorldline;

    public SearchValue currentValue;
    public double nearHorizonValue;
    public int nearHorizonDepth;
    public ValueInterval strictBounds;
    public int depthSearched;
    public int ddDepthSearched;
    public double lastDelta;
    public double lastCostMs;
    public boolean verifiedThreat;

    public WorldlineState(
            ArenaEngine parentEngine,
            WeightedOutcome outcome,
            int myTeam,
            LeafEvaluator evaluator,
            ModelFidelity fidelity
    ) {
        this.outcome = outcome;
        this.probability = outcome.probability();
        this.foldedAoeBonusForActor = outcome.foldedAoeBonusForActor();
        this.shallowValue = evaluator.evaluate(outcome.engine(), myTeam);
        this.currentValue = outcome.engine().state.finished
                ? SearchValue.exact(shallowValue, 0, fidelity)
                : SearchValue.shallow(shallowValue, fidelity);
        this.nearHorizonValue = shallowValue;
        this.nearHorizonDepth = 0;
        this.strictBounds = evaluator.provableBounds(outcome.engine(), myTeam, 2);
        this.depthSearched = 0;
        this.ddDepthSearched = 0;
        this.lastDelta = 0.0;
        this.lastCostMs = 1.5; // initial conservative estimate (ms)
        this.tacticalDanger = detectTacticalDanger(parentEngine, outcome.engine(), myTeam);
        this.enemyLethalRisk = detectEnemyLethalRisk(outcome.engine(), myTeam);
        this.deathsDoorWorldline = detectDeathsDoorWorldline(parentEngine, outcome.engine());
        this.verifiedThreat = outcome.engine().state.finished;
    }

    /**
     * Horizon weight for a given child search depth: 1.0 within {@link #HORIZON_FULL_WEIGHT_DEPTH}
     * plies, decaying exponentially as {@code HORIZON_DECAY_PER_PLY^(depth - 6)} beyond 6 plies.
     */
    public static double horizonWeightForDepth(int depth) {
        if (depth <= HORIZON_FULL_WEIGHT_DEPTH) return 1.0;
        return Math.pow(HORIZON_DECAY_PER_PLY, depth - HORIZON_FULL_WEIGHT_DEPTH);
    }

    /**
     * Effective worldline value used for root Q(a) aggregation.
     * When {@code applyHorizonDecay} is true and {@code depthSearched > 6}, blends the long-horizon
     * delta {@code (V_deep - V_near)} by {@link #horizonWeightForDepth(int)} relative to the
     * near-horizon anchor ({@code d <= 6}) so small/noisy long-term gains cannot override immediate
     * Death's Door executions, rescues, or cross-round survival.
     */
    public double effectiveValue(boolean applyHorizonDecay) {
        double raw = currentValue.value();
        if (!applyHorizonDecay || isTerminal() || depthSearched <= HORIZON_FULL_WEIGHT_DEPTH) {
            return raw;
        }
        double w = horizonWeightForDepth(depthSearched);
        return nearHorizonValue + w * (raw - nearHorizonValue);
    }

    /**
     * Update this worldline's value after a completed search to {@code newDepth}.
     * Rejects unexpanded / fail-bound values so point estimates are never corrupted.
     */
    public void updateEstimate(SearchValue newVal, double elapsedMs) {
        if (!newVal.isPointEstimate()) return;
        double prevEff = effectiveValue(true);
        this.currentValue = newVal;
        int d = newVal.depth();
        if (d <= HORIZON_FULL_WEIGHT_DEPTH && d >= this.nearHorizonDepth) {
            this.nearHorizonValue = newVal.value();
            this.nearHorizonDepth = d;
        }
        this.depthSearched = Math.max(this.depthSearched, d);
        double newEff = effectiveValue(true);
        this.lastDelta = Math.abs(newEff - prevEff);
        this.lastCostMs = Math.max(0.4, elapsedMs);
        if (this.depthSearched >= 2) {
            this.verifiedThreat = true;
        }
    }

    public boolean isTerminal() {
        return outcome.engine().state.finished;
    }

    /**
     * Heuristic value uncertainty for scheduling (NEVER used for strict pruning).
     * Combines depth-decaying base uncertainty, empirical value shift across depths,
     * and tight provable bound width when informative.
     */
    public double valueUncertainty() {
        if (isTerminal()) return 0.0;
        // Base uncertainty shrinks with depthSearched (depth 0 -> high, depth 2 -> med, depth 4 -> lower)
        double baseUnc = 420.0 / (1.0 + 0.85 * depthSearched);
        // Empirical instability: if deepening changed value significantly, keep investigating!
        double empUnc = (depthSearched > 0)
                ? (0.55 * lastDelta + 0.25 * Math.abs(currentValue.value() - shallowValue))
                : 180.0;
        double heurUnc = baseUnc + empUnc;

        // If strict bounds are already tighter than heuristic uncertainty, cap by strict bound width
        if (strictBounds != null && strictBounds.width() < heurUnc) {
            return strictBounds.width();
        }
        return heurUnc;
    }

    /**
     * Adaptive scheduling priority: {@code probability * value_uncertainty * dangerBoost / estimatedCost}.
     * Low-probability danger worldlines (miss, deathblow resist, stun fail, ally at DD) are NEVER
     * permanently banned and receive a danger multiplier so tactical chain breaks get checked.
     */
    public double deepenPriority(int maxDepth) {
        return deepenPriority(maxDepth, false);
    }

    public double deepenPriority(int maxDepth, boolean horizonDecay) {
        if (isTerminal() || depthSearched >= maxDepth) return 0.0;
        double unc = valueUncertainty();
        double dangerMult = 1.0;
        if (tacticalDanger) dangerMult *= 1.55;
        if (enemyLethalRisk && depthSearched < 4) dangerMult *= 1.65;
        double hWeight = horizonDecay ? horizonWeightForDepth(depthSearched + 2) : 1.0;
        // Estimated cost grows with next depth step (+2 plies)
        double estCost = Math.max(0.5, lastCostMs * (depthSearched == 0 ? 1.0 : 2.2));
        return (probability * unc * dangerMult * hWeight) / estCost;
    }

    /**
     * Priority specifically for dedicated Death's Door worldline search within the 6-ply
     * tactical horizon (focusing on DD heals, executes, guards, stuns, and cross-round kills).
     */
    public double ddSearchPriority(int maxDdDepth) {
        if (isTerminal() || !deathsDoorWorldline || ddDepthSearched >= maxDdDepth) return 0.0;
        double urgency = 1.0;
        if (enemyLethalRisk) urgency *= 1.85;
        if (tacticalDanger) urgency *= 1.50;
        // Lift critical low-probability DD outcomes (deathblow resist, miss, stun fail)
        double probWeight = 0.75 * probability + 0.25 * Math.min(probability * 3.0, 0.35);
        double baseUnc = 420.0 / (1.0 + 0.70 * ddDepthSearched);
        double empUnc = (ddDepthSearched == 0) ? 200.0 : (0.50 * lastDelta);
        double estCost = Math.max(0.5, lastCostMs * (ddDepthSearched == 0 ? 1.0 : 2.0));
        return (probWeight * (baseUnc + empUnc) * urgency) / estCost;
    }

    /**
     * Priority specifically for {@code VERIFY} tasks checking unverified enemy counter-attacks
     * or lethal threats on a leading action's worldlines.
     */
    public double verifyPriority() {
        if (isTerminal() || verifiedThreat || depthSearched >= 2) return 0.0;
        if (probability < 0.05) return 0.0;
        double riskBoost = (enemyLethalRisk ? 2.0 : 1.0) * (tacticalDanger ? 1.5 : 1.0);
        return probability * riskBoost * (300.0 / Math.max(0.5, lastCostMs));
    }

    /**
     * Detects structural danger transitions: ally at Death's Door, Death's Door resist by enemy
     * (enemy still alive at 0 HP), stun/control failure, or enemy Riposte / Affliction trigger.
     */
    private static boolean detectTacticalDanger(ArenaEngine before, ArenaEngine after, int myTeam) {
        int oppTeam = 1 - myTeam;
        // Ally at Death's Door or newly stunned
        ArrayList<UnitState> myAfter = after.state.teams[myTeam];
        for (int i = 0, n = myAfter.size(); i < n; i++) {
            UnitState u = myAfter.get(i);
            if (u.alive && !u.isCorpse && (u.atDeathsDoor || u.hp <= 10 || u.stunned || hasLethalDot(u))) {
                return true;
            }
        }
        // Enemy survived on Death's Door (deathblow resist or miss!)
        ArrayList<UnitState> enBefore = before.state.teams[oppTeam];
        ArrayList<UnitState> enAfter = after.state.teams[oppTeam];
        for (int i = 0, n = Math.min(enBefore.size(), enAfter.size()); i < n; i++) {
            UnitState ub = enBefore.get(i);
            UnitState ua = enAfter.get(i);
            if (ub.alive && !ub.isCorpse && ub.atDeathsDoor && ua.alive && !ua.isCorpse && ua.atDeathsDoor) {
                return true;
            }
            // Enemy has active Riposte
            if (ua.alive && !ua.isCorpse && ua.riposteRounds > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Detects whether an ally is at immediate or cross-round lethal risk:
     * - Any ally at Death's Door (0 HP) or carrying lethal Bleed/Blight DoT is ALWAYS at risk
     *   (even if all enemies have acted this round, since next round starts immediately!).
     * - Low-HP allies (hp <= 14) are at risk whenever an enemy can still act this round.
     */
    private static boolean detectEnemyLethalRisk(ArenaEngine after, int myTeam) {
        int oppTeam = 1 - myTeam;
        boolean oppAlive = false;
        boolean oppCanAct = false;
        ArrayList<UnitState> opp = after.state.teams[oppTeam];
        for (int i = 0, n = opp.size(); i < n; i++) {
            UnitState u = opp.get(i);
            if (u.alive && !u.isCorpse) {
                oppAlive = true;
                if (!u.actedThisRound && !u.stunned) {
                    oppCanAct = true;
                }
            }
        }
        if (!oppAlive) return false;
        ArrayList<UnitState> mine = after.state.teams[myTeam];
        for (int i = 0, n = mine.size(); i < n; i++) {
            UnitState u = mine.get(i);
            if (!u.alive || u.isCorpse) continue;
            if ((u.atDeathsDoor && u.hp <= 0) || hasLethalDot(u)) {
                return true;
            }
            if (oppCanAct && u.hp <= 14) {
                return true;
            }
        }
        return false;
    }

    /**
     * Detects whether this worldline involves a Death's Door state or transition:
     * any unit at DD (0 HP), critical HP (<= 12), lethal DoT, or a kill/DD-change transition.
     */
    private static boolean detectDeathsDoorWorldline(ArenaEngine before, ArenaEngine after) {
        int aliveBefore = 0;
        int aliveAfter = 0;
        for (int t = 0; t < 2; t++) {
            ArrayList<UnitState> bList = before.state.teams[t];
            for (int i = 0, n = bList.size(); i < n; i++) {
                UnitState u = bList.get(i);
                if (!u.alive || u.isCorpse) continue;
                aliveBefore++;
                if (u.atDeathsDoor && u.hp <= 0) return true;
            }
            ArrayList<UnitState> aList = after.state.teams[t];
            for (int i = 0, n = aList.size(); i < n; i++) {
                UnitState u = aList.get(i);
                if (!u.alive || u.isCorpse) continue;
                aliveAfter++;
                if ((u.atDeathsDoor && u.hp <= 0) || u.hp <= 12 || hasLethalDot(u)) return true;
            }
        }
        return aliveAfter < aliveBefore;
    }

    public static boolean hasLethalDot(UnitState u) {
        if (u == null || !u.alive || u.isCorpse || u.dots.isEmpty()) return false;
        int tickDot = 0;
        for (int i = 0, n = u.dots.size(); i < n; i++) {
            ActiveDot d = u.dots.get(i);
            if (d.roundsLeft > 0 && (d.kind == Models.DOT_BLEED || d.kind == Models.DOT_BLIGHT)) {
                tickDot += d.amount;
            }
        }
        return tickDot > 0 && (u.atDeathsDoor || tickDot >= u.hp);
    }
}
