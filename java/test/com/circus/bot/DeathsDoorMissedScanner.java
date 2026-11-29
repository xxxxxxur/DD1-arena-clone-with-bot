package com.circus.bot;

import com.circus.bot.AdaptiveStochasticBot.Mode;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.*;

import java.util.*;

public final class DeathsDoorMissedScanner {
    public static void main(String[] args) {
        TeamConfig stunKill = TeamConfigStore.get("stun_kill").team();
        TeamConfig directKill = TeamConfigStore.get("direct_kill").team();

        for (boolean useDs : new boolean[]{false, true}) {
            Mode mode = Mode.ADAPTIVE_WORLDLINE;
            int ddTurns = 0;
            int bhAvailTurns = 0;
            int executedWithBh = 0;
            int executedWithOther = 0;
            int ignoredDd = 0;
            int ignoredNoAegis = 0;

            System.out.println("=== Scanning 6 real games of stun_kill (" + mode + ", useDeepSets=" + useDs + ") vs direct_kill ===");
            for (long seed : new long[]{42L, 101L, 202L, 303L, 404L, 505L}) {
                AdaptiveStochasticBot bot0 = new AdaptiveStochasticBot(mode.name(), 0.25, mode, 3, true, useDs, 8, "balanced", null);
                bot0.setNodeBudget(5000);
                CircusSearchBot bot1 = new CircusSearchBot("CSB", 0.25, "balanced", seed, null, 8, 12, 8);
                bot1.setNodeBudget(5000);

                ArenaEngine e = new ArenaEngine(stunKill.copy(), directKill.copy(), seed, 25);
                int turns = 0;
                while (!e.state.finished && turns < 250) {
                    int active = e.state.activeTeam;
                    Observation obs = e.getActionObservation(active);
                    if (obs.legalActions.isEmpty()) break;

                    if (active == 0) {
                        List<UnitState> ddEnemies = new ArrayList<>();
                        for (UnitState u : e.state.teams[1]) {
                            if (u.alive && !u.isCorpse && u.atDeathsDoor && u.hp <= 0) ddEnemies.add(u);
                        }
                        Action chosen = bot0.chooseAction(obs, e);
                        if (!ddEnemies.isEmpty()) {
                            ddTurns++;
                            boolean bhCanExec = false;
                            for (Action a : obs.legalActions) {
                                if ("SKILL".equals(a.kind) && "finish_him".equals(a.skillId)) {
                                    for (UnitState dd : ddEnemies) {
                                        if (a.targetUids.contains(dd.uid)) bhCanExec = true;
                                    }
                                }
                            }
                            if (bhCanExec) bhAvailTurns++;

                            boolean targetsDd = false;
                            for (UnitState dd : ddEnemies) {
                                if (chosen.targetUids != null && chosen.targetUids.contains(dd.uid)) {
                                    UnitState actor = e.findUnit(chosen.actorUid);
                                    SkillDef sd = actor != null ? actor.heroDef.getSkill(chosen.skillId) : null;
                                    if (sd != null && sd.isAttack && sd.dmgMod > -1.0) targetsDd = true;
                                }
                            }
                            if (targetsDd) {
                                if ("finish_him".equals(chosen.skillId)) executedWithBh++;
                                else executedWithOther++;
                            } else {
                                ignoredDd++;
                                if (ddEnemies.get(0).aegisBlocks == 0 && bhCanExec) ignoredNoAegis++;
                            }
                        }
                        e.step(chosen);
                    } else {
                        e.step(bot1.chooseAction(obs, e));
                    }
                    turns++;
                }
                bot0.close();
                bot1.close();
            }
            System.out.printf("Summary (useDeepSets=%-5s): ddTurns=%d | bhCanExec=%d | execWithBH=%d | execWithOther=%d | ignoredDD=%d (ignoredWhenBhCanExec&NoAegis=%d)%n%n",
                    useDs, ddTurns, bhAvailTurns, executedWithBh, executedWithOther, ignoredDd, ignoredNoAegis);
        }
    }
}
