package com.circus.bot.stochastic;

import com.circus.bot.stochastic.ExactTransitionEngine.ModelFidelity;
import com.circus.bot.stochastic.ExactTransitionEngine.WeightedOutcome;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.UnitState;

import java.util.ArrayList;

/**
 * Multi-precision worldline state representing one concrete successor outcome {@code (p_i, s_i)}
 * of a root action.
 *
 * Each worldline maintains:
 * - Its exact conditional probability {@code p_i} (never dropped, never re-normalized).
 * - Its own searched depth {@code d_i} and typed {@link SearchValue}.
 * - Its conservative provable {@link ValueInterval} bounds (strictly separate from heuristics).
 * - Its empirical uncertainty ({@code |V(d) - V(d_prev)|}, shallow-vs-deep shift, tactical danger)
 *   for adaptive budget scheduling via {@code priority = p * uncertainty / estimatedCost}.
 */
public final class WorldlineState {
    public final WeightedOutcome outcome;
    public final double probability;
    public final double foldedAoeBonusForActor;
    public final double shallowValue;
    public final boolean tacticalDanger;
    public final boolean enemyLethalRisk;

    public SearchValue currentValue;
    public ValueInterval strictBounds;
    public int depthSearched;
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
        this.strictBounds = evaluator.provableBounds(outcome.engine(), myTeam, 2);
        this.depthSearched = 0;
        this.lastDelta = 0.0;
        this.lastCostMs = 1.5; // initial conservative estimate (ms)
        this.tacticalDanger = detectTacticalDanger(parentEngine, outcome.engine(), myTeam);
        this.enemyLethalRisk = detectEnemyLethalRisk(outcome.engine(), myTeam);
        this.verifiedThreat = outcome.engine().state.finished;
    }

    /**
     * Update this worldline's value after a completed search to {@code newDepth}.
     * Rejects unexpanded / fail-bound values so point estimates are never corrupted.
     */
    public void updateEstimate(SearchValue newVal, double elapsedMs) {
        if (!newVal.isPointEstimate()) return;
        double prev = this.currentValue.value();
        this.lastDelta = Math.abs(newVal.value() - prev);
        this.currentValue = newVal;
        this.depthSearched = Math.max(this.depthSearched, newVal.depth());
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
        if (isTerminal() || depthSearched >= maxDepth) return 0.0;
        double unc = valueUncertainty();
        double dangerMult = 1.0;
        if (tacticalDanger) dangerMult *= 1.55;
        if (enemyLethalRisk && depthSearched < 2) dangerMult *= 1.65;
        // Estimated cost grows with next depth step (+2 plies)
        double estCost = Math.max(0.5, lastCostMs * (depthSearched == 0 ? 1.0 : 2.2));
        return (probability * unc * dangerMult) / estCost;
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
            if (u.alive && !u.isCorpse && (u.atDeathsDoor || u.hp <= 10 || u.stunned)) {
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

    /** Detects whether the opponent has unacted heroes while an ally is at Death's Door or low HP. */
    private static boolean detectEnemyLethalRisk(ArenaEngine after, int myTeam) {
        int oppTeam = 1 - myTeam;
        boolean oppCanAct = false;
        ArrayList<UnitState> opp = after.state.teams[oppTeam];
        for (int i = 0, n = opp.size(); i < n; i++) {
            UnitState u = opp.get(i);
            if (u.alive && !u.isCorpse && !u.actedThisRound && !u.stunned) {
                oppCanAct = true;
                break;
            }
        }
        if (!oppCanAct) return false;
        ArrayList<UnitState> mine = after.state.teams[myTeam];
        for (int i = 0, n = mine.size(); i < n; i++) {
            UnitState u = mine.get(i);
            if (u.alive && !u.isCorpse && (u.atDeathsDoor || u.hp <= 14)) {
                return true;
            }
        }
        return false;
    }
}
