package com.circus.bot.stochastic;

import com.circus.bot.CircusSearchBot;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.UnitState;

import java.util.ArrayList;

/**
 * Deterministic leaf evaluator and mathematically conservative provable value-bound provider.
 */
public interface LeafEvaluator {
    /** Deterministic evaluation of {@code engine} from {@code myTeam}'s perspective. */
    double evaluate(ArenaEngine engine, int myTeam);

    /**
     * Conservative, provably valid value interval {@code [lower, upper]} for the finite-depth
     * Expectiminimax value of {@code engine} at {@code remainingDepth} plies from {@code myTeam}'s
     * perspective.
     */
    ValueInterval provableBounds(ArenaEngine engine, int myTeam, int remainingDepth);

    /**
     * Default deterministic leaf evaluator delegating to {@link CircusSearchBot#evaluateState}
     * with the standard balanced profile, paired with depth-aware provable bounds.
     */
    final class Balanced implements LeafEvaluator {
        private static final double TERMINAL_WIN = 100_000.0;
        private static final double MAX_UNIT_SCORE = 3_600.0;
        private static final double MIN_UNIT_SCORE = -600.0;
        private static final double GLOBAL_MARGIN = 250.0;

        private final CircusSearchBot evalDelegate;

        public Balanced() {
            this.evalDelegate = new CircusSearchBot("eval_delegate", 0.05, "balanced", 0L, null, 1, 1, 1);
        }

        public Balanced(String profileName) {
            this.evalDelegate = new CircusSearchBot("eval_delegate", 0.05, profileName, 0L, null, 1, 1, 1);
        }

        @Override
        public double evaluate(ArenaEngine engine, int myTeam) {
            return evalDelegate.evaluateState(engine, myTeam);
        }

        @Override
        public ValueInterval provableBounds(ArenaEngine engine, int myTeam, int remainingDepth) {
            if (remainingDepth <= 0 || engine.state.finished) {
                return ValueInterval.exact(evaluate(engine, myTeam));
            }
            int oppTeam = 1 - myTeam;
            int myAlive = countLivingHeroes(engine, myTeam);
            int enAlive = countLivingHeroes(engine, oppTeam);
            int myNonDd = countNonDeathsDoorHeroes(engine, myTeam);
            int enNonDd = countNonDeathsDoorHeroes(engine, oppTeam);

            boolean roundLimitReachable = (engine.state.roundNum + remainingDepth) >= engine.state.maxRounds;

            // Provable reachability of full team wipe within remainingDepth plies:
            // - A non-Death's-Door hero with hp > 28 cannot be killed in 1 non-Finale hit,
            //   and no AoE in Butcher's Circus deals > 28 damage to multiple healthy targets.
            // - At most 1 hero can die to Jester Finale per ply.
            int enHealthy = countHealthyHeroes(engine, oppTeam, 28);
            int myHealthy = countHealthyHeroes(engine, myTeam, 28);

            boolean canTerminalWin = roundLimitReachable
                    || enAlive == 0
                    || (remainingDepth == 1 && enNonDd <= 1)
                    || (remainingDepth == 2 && enHealthy <= 2)
                    || (remainingDepth >= 3 && enHealthy <= 3);
            boolean canTerminalLoss = roundLimitReachable
                    || myAlive == 0
                    || (remainingDepth == 1 && myNonDd <= 1)
                    || (remainingDepth == 2 && myHealthy <= 2)
                    || (remainingDepth >= 3 && myHealthy <= 3);

            double upper;
            if (canTerminalWin) {
                upper = TERMINAL_WIN;
            } else {
                upper = myAlive * MAX_UNIT_SCORE - enAlive * MIN_UNIT_SCORE + GLOBAL_MARGIN;
            }

            double lower;
            if (canTerminalLoss) {
                lower = -TERMINAL_WIN;
            } else {
                lower = myAlive * MIN_UNIT_SCORE - enAlive * MAX_UNIT_SCORE - GLOBAL_MARGIN;
            }

            // Lipschitz local bound around current state score when terminal win/loss is unreachable:
            // In 1 ply, each unit killed changes score by at most ~2700, plus status/HP/stress swing <= 1600.
            if (!canTerminalWin || !canTerminalLoss) {
                double v0 = evaluate(engine, myTeam);
                int enAtDd = enAlive - enNonDd;
                int myAtDd = myAlive - myNonDd;
                // Max possible kills against enemy in remainingDepth plies (conservative)
                double maxPosDelta = (Math.min(enAlive, enAtDd + remainingDepth) * 2800.0) + remainingDepth * 1800.0;
                double maxNegDelta = (Math.min(myAlive, myAtDd + remainingDepth) * 2800.0) + remainingDepth * 1800.0;
                if (!canTerminalWin) {
                    upper = Math.min(upper, v0 + maxPosDelta);
                }
                if (!canTerminalLoss) {
                    lower = Math.max(lower, v0 - maxNegDelta);
                }
            }

            return new ValueInterval(lower, upper);
        }

        private static int countHealthyHeroes(ArenaEngine engine, int team, int hpThreshold) {
            int c = 0;
            ArrayList<UnitState> list = engine.state.teams[team];
            for (int i = 0, n = list.size(); i < n; i++) {
                UnitState u = list.get(i);
                if (u.alive && !u.isCorpse && !u.atDeathsDoor && u.hp > hpThreshold && u.stress < 150) c++;
            }
            return c;
        }

        private static int countLivingHeroes(ArenaEngine engine, int team) {
            int c = 0;
            ArrayList<UnitState> list = engine.state.teams[team];
            for (int i = 0, n = list.size(); i < n; i++) {
                UnitState u = list.get(i);
                if (u.alive && !u.isCorpse) c++;
            }
            return c;
        }

        private static int countNonDeathsDoorHeroes(ArenaEngine engine, int team) {
            int c = 0;
            ArrayList<UnitState> list = engine.state.teams[team];
            for (int i = 0, n = list.size(); i < n; i++) {
                UnitState u = list.get(i);
                if (u.alive && !u.isCorpse && !u.atDeathsDoor && u.hp > 0) c++;
            }
            return c;
        }
    }
}
