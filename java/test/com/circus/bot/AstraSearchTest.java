package com.circus.bot;

import com.circus.engine.ArenaEngine;
import java.util.Map;

/** Check weighted budgets and isolation across repeated decisions, including the learned policy. */
public final class AstraSearchTest {
    public static void main(String[] args) {
        var left = TeamConfigStore.get("stun_kill");
        var right = TeamConfigStore.get("direct_kill");
        var engine = new ArenaEngine(left.team(), right.team(), 42L);
        var obs = engine.getActionObservation(engine.state.activeTeam);
        var before = engine.getObservation(0).toMap();
        long nextRandom = engine.rng.copy().nextLong();

        for (boolean hybrid : new boolean[]{false, true}) {
            var ctx = new BotContext(left.id(), "Astra", null, left.team(),
                    Map.of("use_deepsets_hybrid", hybrid), 7L, .010);
            try (var bot = new AstraBot(ctx)) {
                for (int budget : new int[]{1, 7, 31, 500, 801, 5000}) {
                    bot.setStepBudget(budget);
                    var action = bot.chooseAction(obs, engine);
                    var stats = bot.getLastSearchStats();
                    int nodes = ((Number) stats.get("nodes")).intValue();
                    if (!obs.legalActions.contains(action) || nodes * bot.stepCostPerNode() > budget)
                        throw new AssertionError("Illegal action or overspent budget " + stats);
                    if (!action.equals(bot.chooseAction(obs, engine))
                            || !stats.get("nodes").equals(bot.getLastSearchStats().get("nodes")))
                        throw new AssertionError("Decision depends on the previous search " + stats);
                    int depth = ((Number) stats.get("depth")).intValue();
                    if (!hybrid && ((budget == 500 && depth != 8) || (budget == 5000 && depth != 14)))
                        throw new AssertionError("Unexpected fixed-budget search depth " + stats);
                    if (budget == 5000 && ((Number) stats.get("tt_hits")).intValue() == 0)
                        throw new AssertionError("No repeated root outcome exercised");
                }
                var independentRng = engine.cloneForSearch();
                independentRng.rng.reseed(99999L);
                var differentDice = bot.chooseAction(obs, independentRng);
                if (!differentDice.equals(bot.chooseAction(obs, engine)))
                    throw new AssertionError("Search decision depends on the match RNG");
                bot.setStepBudget(0);
                if (!obs.legalActions.contains(bot.chooseAction(obs, engine)))
                    throw new AssertionError("Invalid timed decision");
            }
        }
        // Afflicted activations and reactive barks use the native game RNG rather than
        // the structural oracle. These draws must stay private to each search scenario.
        var afflicted = engine.cloneForSearch();
        var hero = afflicted.state.teams[afflicted.state.activeTeam].get(0);
        hero.isAfflicted = true;
        hero.traitId = "irrational";
        hero.stress = 130;
        var afflictedObs = afflicted.getActionObservation(afflicted.state.activeTeam);
        try (var bot = new AstraBot(new BotContext(left.id(), "Astra", null, left.team(), Map.of(), 19L, .01))) {
            bot.setStepBudget(1500);
            var a = bot.chooseAction(afflictedObs, afflicted);
            var stats = bot.getLastSearchStats();
            if (!afflictedObs.legalActions.contains(a) || ((Number)stats.get("nodes")).intValue() > 1500
                    || ((Number)stats.get("tt_hits")).intValue() != 0)
                throw new AssertionError("Untracked native draws were cached or over budget: " + stats);
            var fork = afflicted.cloneForSearch();
            fork.rng.reseed(123456);
            if (!a.equals(bot.chooseAction(afflictedObs, fork))) throw new AssertionError("Used the live affliction rolls");
        }
        if (engine.rng.copy().nextLong() != nextRandom || !before.equals(engine.getObservation(0).toMap()))
            throw new AssertionError("Search changed the live position or its RNG");
        try {
            engine.stepLegalForSearch(obs.legalActions.get(0));
            throw new AssertionError("The live engine accepted the search-only entry point");
        } catch (IllegalStateException expected) {
            // Live decisions must go through step's validation.
        }
        System.out.println("PASS: Astra legal actions, budgets, repeatability and live engine isolation");
    }
}
