package com.circus.bot;

import com.circus.bot.AdaptiveStochasticBot.Mode;
import com.circus.bot.stochastic.AdaptiveSearchScheduler;
import com.circus.bot.stochastic.AdaptiveSearchScheduler.SchedulerConfig;
import com.circus.bot.stochastic.ExactTransitionEngine;
import com.circus.bot.stochastic.ExactTransitionEngine.TransitionConfig;
import com.circus.bot.stochastic.ExactTransitionEngine.TransitionResult;
import com.circus.bot.stochastic.ExactTransitionEngine.WeightedOutcome;
import com.circus.bot.stochastic.LeafEvaluator;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.*;

import java.util.*;

public final class DeathsDoorDiagnostic {
    public static void main(String[] args) {
        TeamConfig t0 = TeamConfigStore.get("stun_kill").team().copy();
        TeamConfig t1 = TeamConfigStore.get("direct_kill").team().copy();
        ArenaEngine e = new ArenaEngine(t0, t1, 42L);
        e.state.activeTeam = 0; // stun_kill (with Bounty Hunter!) to act

        // Put enemy rank 1 (Shieldbreaker) at Death's Door (hp=0, atDeathsDoor=true)
        UnitState ddEnemy = e.state.teams[1].get(0);
        ddEnemy.hp = 0;
        ddEnemy.atDeathsDoor = true;

        System.out.println("=== Diagnostic: Enemy " + ddEnemy.uid + " (" + ddEnemy.heroId + ") at Death's Door ===");
        ExactTransitionEngine tx = new ExactTransitionEngine();
        LeafEvaluator eval = new LeafEvaluator.Balanced();

        List<Action> legal = e.getLegalActions(0);
        record Row(Action a, double exact1, double pKill, int wls, String desc) {}
        List<Row> rows = new ArrayList<>();

        for (Action a : legal) {
            TransitionResult tr = tx.expand(e, a, TransitionConfig.STRUCTURAL_AOE_FOLDED);
            double q = 0.0;
            double pKill = 0.0;
            StringBuilder sb = new StringBuilder();
            for (WeightedOutcome o : tr.outcomes()) {
                double v = eval.evaluate(o.engine(), 0) + o.foldedAoeBonusForActor();
                q += o.probability() * v;
                UnitState u = o.engine().findUnit(ddEnemy.uid);
                boolean killed = (u == null || !u.alive || u.isCorpse);
                if (killed) pKill += o.probability();
                sb.append(String.format("[p=%.2f %s v=%.0f] ", o.probability(), killed ? "KILL" : "SURV", v));
            }
            rows.add(new Row(a, q, pKill, tr.outcomes().size(), sb.toString()));
        }
        rows.sort((x, y) -> Double.compare(y.exact1, x.exact1));
        System.out.println("\nTop 12 actions by Exact-1 (Balanced evaluator):");
        for (int i = 0; i < Math.min(12, rows.size()); i++) {
            Row r = rows.get(i);
            System.out.printf("  #%2d %-34s | Exact1=%7.1f | pKill=%5.1f%% | wls=%d | %s%n",
                    i + 1, r.a, r.exact1, r.pKill * 100.0, r.wls, r.desc);
        }

        // Now check what each bot actually chooses!
        Observation obs = e.getActionObservation(0);
        for (Mode m : new Mode[]{Mode.HYBRID_3, Mode.ADAPTIVE_WORLDLINE, Mode.ADAPTIVE_SCHEDULER}) {
            AdaptiveStochasticBot bot = new AdaptiveStochasticBot(m.name(), 0.25, m, 3, true, false, 8, "balanced", null);
            bot.setNodeBudget(5000);
            Action chosen = bot.chooseAction(obs, e);
            System.out.printf("  Bot %-20s (5000 nodes) chose: %s%n", m.name(), chosen);
            bot.close();
        }
        CircusSearchBot csb = new CircusSearchBot("CSB", 0.25, "balanced", 42L, null, 8, 12, 8);
        csb.setNodeBudget(5000);
        System.out.printf("  Bot %-20s (5000 nodes) chose: %s%n", "CircusSearchBot", csb.chooseAction(obs, e));
        csb.close();

        // Also test when enemy has a healer (Vestal) unacted vs acted, and when enemy is at rank 2/3!
        System.out.println("\n--- Scenario 2: Enemy rank 3 (Jester) at Death's Door, enemy Vestal UNACTED ---");
        ArenaEngine e2 = new ArenaEngine(t0.copy(), t1.copy(), 42L);
        e2.state.activeTeam = 0;
        UnitState ddBack = e2.state.teams[1].get(2); // rank 3
        ddBack.hp = 0;
        ddBack.atDeathsDoor = true;
        Observation obs2 = e2.getActionObservation(0);
        for (Mode m : new Mode[]{Mode.HYBRID_3, Mode.ADAPTIVE_WORLDLINE, Mode.ADAPTIVE_SCHEDULER, Mode.COMPLETE_3_THEN_DEEP}) {
            AdaptiveStochasticBot bot = new AdaptiveStochasticBot(m.name(), 0.25, m, 3, true, false, 8, "balanced", null);
            bot.setNodeBudget(5000);
            Action chosen = bot.chooseAction(obs2, e2);
            System.out.printf("  Bot %-20s (5000 nodes) chose: %s%n", m.name(), chosen);
            bot.close();
        }
        // Scenario 5: Ally rank 1 at Death's Door, enemy unacted, Vestal healer available!
        System.out.println("\n--- Scenario 5: Ally rank 1 (Shieldbreaker) at Death's Door, enemy unacted, Vestal available ---");
        ArenaEngine e5 = new ArenaEngine(TeamConfigStore.get("direct_kill").team().copy(), t0.copy(), 42L);
        e5.state.activeTeam = 0;
        UnitState ddAlly = e5.state.teams[0].get(0);
        ddAlly.hp = 0;
        ddAlly.atDeathsDoor = true;
        Observation obs5 = e5.getActionObservation(0);
        for (Mode m : new Mode[]{Mode.HYBRID_3, Mode.ADAPTIVE_SCHEDULER, Mode.COMPLETE_3_THEN_DEEP}) {
            AdaptiveStochasticBot bot = new AdaptiveStochasticBot(m.name(), 0.25, m, 3, true, false, 8, "balanced", null);
            bot.setNodeBudget(5000);
            Action chosen = bot.chooseAction(obs5, e5);
            System.out.printf("  Bot %-20s (5000 nodes) chose: %s%n", m.name(), chosen);
            bot.close();
        }
        // Scenario 3: Same Death's Door position with DeepSets neural evaluator (default BotContext)!
        System.out.println("\n--- Scenario 3: Enemy rank 1 at Death's Door with DeepSets neural evaluator (default!) ---");
        for (Mode m : new Mode[]{Mode.HYBRID_3, Mode.ADAPTIVE_WORLDLINE, Mode.ADAPTIVE_SCHEDULER}) {
            AdaptiveStochasticBot bot = new AdaptiveStochasticBot(m.name(), 0.25, m, 3, true, true, 8, "balanced", null);
            bot.setNodeBudget(5000);
            Action chosen = bot.chooseAction(obs, e);
            System.out.printf("  Bot %-20s (DeepSets, 5000 nodes) chose: %s%n", m.name(), chosen);
            bot.close();
        }

        // Scenario 4: Enemy with high Deathblow Res (e.g. Crusader / Flagellant / Leper at DD, or +15 Dodge Round 1)
        System.out.println("\n--- Scenario 4: Enemy Crusader (75% DB Res + Round1 +15 Dodge) at Death's Door ---");
        ArenaEngine e4 = new ArenaEngine(t0.copy(), TeamConfigStore.get("iron_wall").team().copy(), 42L);
        e4.state.activeTeam = 0;
        UnitState ddTank = e4.state.teams[1].get(0);
        ddTank.hp = 0;
        ddTank.atDeathsDoor = true;
        Observation obs4 = e4.getActionObservation(0);
        for (boolean ds : new boolean[]{false, true}) {
            for (Mode m : new Mode[]{Mode.HYBRID_3, Mode.ADAPTIVE_WORLDLINE, Mode.ADAPTIVE_SCHEDULER}) {
                AdaptiveStochasticBot bot = new AdaptiveStochasticBot(m.name(), 0.25, m, 3, true, ds, 8, "balanced", null);
                bot.setNodeBudget(5000);
                Action chosen = bot.chooseAction(obs4, e4);
                System.out.printf("  Bot %-20s (ds=%-5s) chose: %s%n", m.name(), ds, chosen);
                bot.close();
            }
        }
    }
}
