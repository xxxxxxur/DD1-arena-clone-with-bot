import com.circus.bot.AbstractBot;
import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBot;
import com.circus.championship.DraftState.DraftSnapshot;
import com.circus.engine.ArenaEngine;
import com.circus.engine.GameData;
import com.circus.engine.Models.*;
import com.circus.util.Json;

import java.util.*;

/**
 * 参赛选手交卷 Bot（MyChampionshipBot）。
 *
 * 请在此文件中实现你的 BO3 BP 策略、配装逻辑（buildLoadout）与 0.6s 战斗搜索算法（chooseAction）。
 * 比赛硬超时：0.6 秒（600ms）。建议在 540ms 时主动收手返回当前最优动作。
 */
public class MyChampionshipBot extends AbstractBot implements ChampionshipBot {
    private static final long SAFE_BUDGET_NANOS = 540_000_000L; // 540ms，留 60ms 安全余量

    public MyChampionshipBot(BotContext ctx) {
        super(ctx);
    }

    public MyChampionshipBot() {
        super("MyChampionshipBot", (String) null);
    }

    @Override
    public String getChampionshipId() {
        return getClass().getName();
    }

    @Override
    public String getTier() {
        return "Custom";
    }

    @Override
    public String getBpStrategy() {
        return "custom";
    }

    @Override
    public String getLabelZh() {
        return getName();
    }

    @Override
    public String getLabelEn() {
        return getName();
    }

    @Override
    public List<String> chooseDraftAction(DraftSnapshot snapshot, int seat, long seed) {
        int need = snapshot.step().requiredCount;
        List<String> legal = new ArrayList<>(snapshot.legalHeroes());
        SplittableRandom rng = new SplittableRandom(seed ^ ((long) seat << 16) ^ snapshot.seriesGame());
        List<String> chosen = new ArrayList<>(need);
        for (int i = 0; i < need && !legal.isEmpty(); i++) {
            chosen.add(legal.remove(rng.nextInt(legal.size())));
        }
        return chosen;
    }

    @Override
    public TeamConfig buildLoadout(List<String> pickedHeroes, DraftSnapshot snapshot, int seat, long seed) {
        GameData gd = GameData.get();
        List<HeroLoadout> loadouts = new ArrayList<>(pickedHeroes.size());
        String[] variants = {"A", "B", "C", "D"};

        for (int i = 0; i < pickedHeroes.size(); i++) {
            String hid = pickedHeroes.get(i);
            HeroDef def = gd.heroes.get(hid);
            if (def == null) continue;

            List<String> skills;
            if ("abomination".equals(hid)) {
                skills = Arrays.stream(def.skills).map(s -> s.id).toList();
            } else {
                skills = Arrays.asList(def.defaultSkills);
            }

            List<String> trinkets = new ArrayList<>(2);
            for (TrinketDef td : gd.trinkets.values()) {
                if (hid.equals(td.heroClass) || td.heroClass == null || td.heroClass.isEmpty()) {
                    if (!trinkets.contains(td.id)) {
                        trinkets.add(td.id);
                    }
                    if (trinkets.size() == 2) break;
                }
            }

            loadouts.add(new HeroLoadout(hid, skills, trinkets, variants[i % 4], ""));
        }

        TeamConfig cfg = new TeamConfig(getName() + " G" + snapshot.seriesGame(), loadouts);
        String err = ArenaEngine.validateTeamConfig(cfg);
        if (err != null) {
            throw new IllegalStateException("Invalid loadout: " + err);
        }
        return cfg;
    }

    @Override
    public Action chooseAction(Observation obs, ArenaEngine engine) {
        long deadline = System.nanoTime() + SAFE_BUDGET_NANOS;

        // 示例：优先终结处于死门（at_deaths_door）的敌方英雄
        for (Action act : obs.legalActions) {
            if (System.nanoTime() >= deadline) break;
            if (!"SKILL".equals(act.kind)) continue;
            for (Map<String, Object> enemy : obs.enemyUnits) {
                if (Json.boolVal(enemy, "at_deaths_door", false)
                        && act.targetUids.contains(Json.str(enemy, "uid", ""))) {
                    return act;
                }
            }
        }

        for (Action act : obs.legalActions) {
            if ("SKILL".equals(act.kind)) return act;
        }
        return obs.legalActions.get(0);
    }
}
