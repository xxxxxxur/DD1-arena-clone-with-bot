package championship_bot;

import com.circus.bot.AbstractBot;
import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBot;
import com.circus.championship.DraftState.DraftSnapshot;
import com.circus.engine.ArenaEngine;
import com.circus.engine.GameData;
import com.circus.engine.Models.*;

import java.util.*;

/**
 * Official Random Sparring Bot for Championship Mode ("champ_random").
 * Picks random legal heroes in BP, builds random legal 4-hero loadouts,
 * and selects random legal actions in combat.
 */
public final class RandomChampionshipBot extends AbstractBot implements ChampionshipBot {
    private final SplittableRandom rng;

    public RandomChampionshipBot(BotContext ctx) {
        super(ctx);
        long seed = (ctx != null && ctx.seed() != null) ? ctx.seed() : 0x5EED1234L;
        this.rng = new SplittableRandom(seed);
    }

    public RandomChampionshipBot() {
        this(null);
    }

    @Override
    public String getChampionshipId() {
        return "champ_random";
    }

    @Override
    public String getTier() {
        return "Random";
    }

    @Override
    public String getBpStrategy() {
        return "random";
    }

    @Override
    public String getLabelZh() {
        return "[Random] 随机陪练 (RandomBot)";
    }

    @Override
    public String getLabelEn() {
        return "[Random] Random Sparring Bot";
    }

    @Override
    public List<String> chooseDraftAction(DraftSnapshot snapshot, int seat, long seed) {
        List<String> pool = new ArrayList<>(snapshot.legalHeroes());
        SplittableRandom r = new SplittableRandom(seed ^ ((long) seat << 16) ^ snapshot.seriesGame());
        int need = snapshot.step().requiredCount;
        List<String> out = new ArrayList<>(need);
        for (int i = 0; i < need && !pool.isEmpty(); i++) {
            out.add(pool.remove(r.nextInt(pool.size())));
        }
        return out;
    }

    @Override
    public TeamConfig buildLoadout(List<String> pickedHeroes, DraftSnapshot snapshot, int seat, long seed) {
        GameData gd = GameData.get();
        SplittableRandom r = new SplittableRandom(seed ^ 0x9E3779B97F4A7C15L ^ seat);
        List<String> order = new ArrayList<>(pickedHeroes);
        // Shuffle ranks randomly
        for (int i = order.size() - 1; i > 0; i--) {
            int j = r.nextInt(i + 1);
            String tmp = order.get(i);
            order.set(i, order.get(j));
            order.set(j, tmp);
        }

        String[] variants = {"A", "B", "C", "D"};
        List<HeroLoadout> loadouts = new ArrayList<>(order.size());
        for (int i = 0; i < order.size(); i++) {
            String hid = order.get(i);
            HeroDef def = gd.heroes.get(hid);
            if (def == null) continue;

            List<String> skills;
            if ("abomination".equals(hid)) {
                skills = Arrays.stream(def.skills).map(s -> s.id).toList();
            } else {
                List<String> allSk = new ArrayList<>(def.skills.length);
                for (SkillDef s : def.skills) allSk.add(s.id);
                for (int k = allSk.size() - 1; k > 0; k--) {
                    int j = r.nextInt(k + 1);
                    String t = allSk.get(k);
                    allSk.set(k, allSk.get(j));
                    allSk.set(j, t);
                }
                skills = allSk.subList(0, Math.min(4, allSk.size()));
            }

            List<String> legalTrinkets = new ArrayList<>();
            for (TrinketDef td : gd.trinkets.values()) {
                if (td.heroClass == null || td.heroClass.isEmpty() || hid.equals(td.heroClass)) {
                    legalTrinkets.add(td.id);
                }
            }
            List<String> trinkets = new ArrayList<>(2);
            for (int t = 0; t < 2 && !legalTrinkets.isEmpty(); t++) {
                trinkets.add(legalTrinkets.remove(r.nextInt(legalTrinkets.size())));
            }

            loadouts.add(new HeroLoadout(hid, skills, trinkets, variants[r.nextInt(variants.length)], ""));
        }

        TeamConfig cfg = new TeamConfig(getName() + " G" + snapshot.seriesGame(), loadouts);
        if (ArenaEngine.validateTeamConfig(cfg) != null) {
            List<HeroLoadout> safe = new ArrayList<>(order.size());
            for (int i = 0; i < order.size(); i++) {
                String hid = order.get(i);
                HeroDef def = gd.heroes.get(hid);
                List<String> sk = "abomination".equals(hid)
                        ? Arrays.stream(def.skills).map(s -> s.id).toList()
                        : Arrays.asList(def.defaultSkills);
                safe.add(new HeroLoadout(hid, sk, List.of(), "A", ""));
            }
            return new TeamConfig(getName() + " G" + snapshot.seriesGame(), safe);
        }
        return cfg;
    }

    @Override
    public Action chooseAction(Observation obs, ArenaEngine engine) {
        List<Action> nonSurrender = new ArrayList<>(obs.legalActions.size());
        for (Action a : obs.legalActions) {
            if (!"SURRENDER".equals(a.kind)) {
                nonSurrender.add(a);
            }
        }
        List<Action> pool = nonSurrender.isEmpty() ? obs.legalActions : nonSurrender;
        return pool.get(rng.nextInt(pool.size()));
    }
}
