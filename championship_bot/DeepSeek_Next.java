package championship_bot;

import com.circus.bot.AbstractBot;
import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBot;
import com.circus.championship.DraftState.DraftSnapshot;
import com.circus.championship.DraftState.Step;
import com.circus.engine.ArenaEngine;
import com.circus.engine.ChanceOracle;
import com.circus.engine.ChanceOracle.EventKind;
import com.circus.engine.GameData;
import com.circus.engine.Models.*;
import com.circus.engine.StatKey;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;

/**
 * Championship bot: planned BO3 draft (saves two strongest available heroes for the
 * final double-pick), per-hero loadouts, and time-bounded alpha-beta search.
 */
public class DeepSeek_Next extends AbstractBot implements ChampionshipBot {
    private static final long SEARCH_BUDGET_NANOS = 185_000_000L;
    private static final double WIN_SCORE = 1_000_000.0;
    private static final double INF = 1_000_000_000.0;

    public static int lastDepth;
    public static long lastNodes;
    public static long lastMs;
    public static int lastRootCount;

    private static void logDebug(String line) {
        String file = System.getProperty("bot.debugFile");
        if (file == null) return;
        try {
            Files.writeString(Path.of(file), line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
        }
    }

    /** Deterministic expected-value oracle used by search clones. */
    private static final ChanceOracle ORACLE = new ChanceOracle() {
        @Override
        public boolean bernoulliPct(double pct, EventKind kind) {
            if (kind == EventKind.HIT) return pct >= 45.0;
            if (kind == EventKind.DEATHBLOW) return pct >= 50.0;
            if (kind == EventKind.STUN || kind == EventKind.DAZE) return pct >= 101.0;
            return pct >= 50.0;
        }

        @Override
        public int uniformIntInclusive(int min, int max, EventKind kind) {
            return (min + max) / 2;
        }

        @Override
        public int uniformInt(int bound, EventKind kind) {
            return bound <= 0 ? 0 : bound / 2;
        }

        @Override
        public int damageRoll(int min, int max, double multiplier, int targetHp) {
            return Math.max(1, (int) Math.round((min + max) * 0.5 * multiplier));
        }
    };

    /* ------------------------------- loadout plans ------------------------------- */

    private static final class HeroPlan {
        final String[] skills;
        final String[] trinkets;
        final int[] rankScore;

        HeroPlan(String[] skills, String[] trinkets, int[] rankScore) {
            this.skills = skills;
            this.trinkets = trinkets;
            this.rankScore = rankScore;
        }
    }

    private static final Map<String, HeroPlan> PLANS = new HashMap<>();
    private static final String[] DRAFT_ORDER = {
            "shieldbreaker", "houndmaster", "plague_doctor", "vestal",
            "bounty_hunter", "flagellant", "arbalest", "jester", "highwayman", "hellion",
            "man_at_arms", "abomination", "grave_robber", "crusader", "musketeer",
            "occultist", "leper", "antiquarian"
    };
    private static final Map<String, Integer> DRAFT_RANK = new HashMap<>();

    /** Rough value of one pending turn for each hero, used to cancel horizon effects. */
    private static final Map<String, Double> TURN_THREAT = new HashMap<>();

    static {
        for (int i = 0; i < DRAFT_ORDER.length; i++) DRAFT_RANK.put(DRAFT_ORDER[i], i);
        TURN_THREAT.put("bounty_hunter", 28.0);
        TURN_THREAT.put("shieldbreaker", 20.0);
        TURN_THREAT.put("plague_doctor", 18.0);
        TURN_THREAT.put("flagellant", 16.0);
        TURN_THREAT.put("houndmaster", 16.0);
        TURN_THREAT.put("highwayman", 14.0);
        TURN_THREAT.put("hellion", 14.0);
        TURN_THREAT.put("abomination", 14.0);
        TURN_THREAT.put("leper", 13.0);
        TURN_THREAT.put("grave_robber", 12.0);
        TURN_THREAT.put("jester", 12.5);
        TURN_THREAT.put("arbalest", 12.0);
        TURN_THREAT.put("vestal", 11.0);
        TURN_THREAT.put("musketeer", 11.0);
        TURN_THREAT.put("crusader", 11.0);
        TURN_THREAT.put("man_at_arms", 10.0);
        TURN_THREAT.put("occultist", 11.0);
        TURN_THREAT.put("antiquarian", 7.0);

        put("crusader",
                new String[]{"smite", "stunning_blow", "zealous_accusation", "bulwark_of_faith"},
                new String[]{"sacred_blade", "battle_scarred_helm"},
                new int[]{10, 9, 3, 0});
        put("highwayman",
                new String[]{"wicked_slice", "pistol_shot", "point_blank_shot", "duelist_advance"},
                new String[]{"parrying_dagger", "grim_bandana"},
                new int[]{9, 10, 5, 1});
        put("bounty_hunter",
                new String[]{"target_tag", "collect_bounty", "uppercut", "hook_and_slice"},
                new String[]{"heartseeker", "bounty_notice"},
                new int[]{7, 10, 9, 4});
        put("houndmaster",
                new String[]{"hounds_rush", "hounds_harry", "whistle", "lick_wounds"},
                new String[]{"attack_whistle", "training_whistle"},
                new int[]{2, 8, 9, 8});
        put("man_at_arms",
                new String[]{"rampart", "defender", "command", "bolster"},
                new String[]{"veteran_gauntlet", "protector_kite"},
                new int[]{10, 9, 4, 1});
        put("hellion",
                new String[]{"wicked_hack", "iron_swan", "if_it_bleeds", "adrenaline_rush"},
                new String[]{"executioner_halberd", "razor_pin"},
                new int[]{10, 8, 4, 1});
        put("leper",
                new String[]{"chop", "revenge", "solemnity", "focus"},
                new String[]{"durable_armlet", "gladiator_mask"},
                new int[]{10, 9, 2, 0});
        put("flagellant",
                new String[]{"punish", "rain_of_sorrows", "redeem", "exsanguinate"},
                new String[]{"gauntlet_of_absolution", "confessor_gauntlet"},
                new int[]{10, 8, 3, 1});
        put("shieldbreaker",
                new String[]{"pierce", "break_guard", "adders_kiss", "single_out"},
                new String[]{"fang_talisman", "scaled_shoulder"},
                new int[]{10, 8, 4, 2});
        put("abomination",
                new String[]{"transform", "manacles", "vomit", "absolution", "rake", "rage", "slam"},
                new String[]{"clasp_of_the_beast", "shattered_padlock"},
                new int[]{10, 8, 3, 1});
        put("grave_robber",
                new String[]{"lunge", "pick", "shadow_fade", "thrown_dagger"},
                new String[]{"cloak_and_dagger", "well_balanced_stiletto"},
                new int[]{2, 5, 8, 10});
        put("jester",
                new String[]{"dirk_stab", "heroic_end", "battle_ballad", "inspiring_tune"},
                new String[]{"reaper_shroud", "well_tuned_lute"},
                new int[]{1, 3, 8, 10});
        put("occultist",
                new String[]{"wyrd_reconstruction", "weakening_curse", "disruptive_curse", "daemons_pull"},
                new String[]{"bleeding_skull", "hand_of_glory"},
                new int[]{1, 3, 8, 10});
        put("plague_doctor",
                new String[]{"noxious_blast", "plague_grenade", "blinding_gas", "disorienting_blast"},
                new String[]{"volatile_concoction", "rotting_trophy"},
                new int[]{1, 1, 7, 10});
        put("vestal",
                new String[]{"divine_grace", "gods_comfort", "dazzling_light", "judgement"},
                new String[]{"tome_of_fury", "idol_of_purity"},
                new int[]{1, 1, 5, 10});
        put("arbalest",
                new String[]{"sniper_shot", "sniper_mark", "bola", "battlefield_bandage"},
                new String[]{"piercing_quarrel", "medic_fullplate"},
                new int[]{0, 2, 7, 10});
        put("musketeer",
                new String[]{"aimed_shot", "call_the_shot", "patch_up", "smokescreen"},
                new String[]{"minie_ball", "tincture_of_iodine"},
                new int[]{0, 2, 7, 10});
        put("antiquarian",
                new String[]{"kris_stab", "festering_vapours", "invigorating_vapours", "protect_me"},
                new String[]{"black_diamond_mirror", "materia_pestis"},
                new int[]{1, 3, 8, 10});
    }

    private static void put(String hero, String[] skills, String[] trinkets, int[] ranks) {
        PLANS.put(hero, new HeroPlan(skills, trinkets, ranks));
    }

    /* ---------------------------------- lifecycle --------------------------------- */

    public DeepSeek_Next(BotContext ctx) {
        super(ctx);
    }

    public DeepSeek_Next() {
        super("DeepSeek_Next", (String) null);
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
        return "core-reserve";
    }

    @Override
    public String getLabelZh() {
        return getName();
    }

    @Override
    public String getLabelEn() {
        return getName();
    }

    /* ------------------------------------ draft ----------------------------------- */

    private static List<String> sortedLegal(DraftSnapshot snapshot, boolean banStep) {
        Set<String> allowed = new LinkedHashSet<>(snapshot.legalHeroes());
        allowed.removeAll(snapshot.effectiveBans());
        allowed.removeAll(snapshot.myPicks());
        if (banStep) allowed.removeAll(snapshot.enemyPicks());
        else allowed.removeAll(snapshot.mySelfLocks());
        List<String> list = new ArrayList<>();
        for (String h : allowed) if (DRAFT_RANK.containsKey(h) || GameData.get().heroes.containsKey(h)) list.add(h);
        list.sort(Comparator.comparingInt(h -> DRAFT_RANK.getOrDefault(h, 999)));
        return list;
    }

    @Override
    public List<String> chooseDraftAction(DraftSnapshot snapshot, int seat, long seed) {
        Step step = snapshot.step();
        boolean ban = step.isBan;
        List<String> legal = sortedLegal(snapshot, ban);
        if (legal.isEmpty()) {
            return new ArrayList<>(snapshot.legalHeroes());
        }
        int need = Math.max(1, step.requiredCount);

        if (ban) {
            // Keep the two reserved P3 carries and our two best P2 candidates untouched.
            Set<String> protect = new HashSet<>();
            int keep = Math.min(4, legal.size());
            for (int i = 0; i < keep; i++) protect.add(legal.get(i));
            for (int i = keep; i < legal.size(); i++) {
                if (!protect.contains(legal.get(i))) return List.of(legal.get(i));
            }
            // Very small pool: ban the weakest legal hero.
            return List.of(legal.get(legal.size() - 1));
        }

        if (step == Step.P3) {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < legal.size() && out.size() < need; i++) out.add(legal.get(i));
            return out;
        }

        // P1 / P2: reserve the two strongest legal heroes for the final double-pick.
        int reserve = Math.min(2, legal.size());
        for (int i = reserve; i < legal.size(); i++) {
            if (!snapshot.myPicks().contains(legal.get(i))) return List.of(legal.get(i));
        }
        // Fallback when the pool is tiny.
        List<String> out = new ArrayList<>();
        for (int i = 0; i < legal.size() && out.size() < need; i++) {
            if (!snapshot.myPicks().contains(legal.get(i))) out.add(legal.get(i));
        }
        if (out.isEmpty()) out.add(legal.get(0));
        return out;
    }

    /* ----------------------------------- loadout ---------------------------------- */

    @Override
    public TeamConfig buildLoadout(List<String> pickedHeroes, DraftSnapshot snapshot, int seat, long seed) {
        GameData gd = GameData.get();
        int n = pickedHeroes.size();
        List<HeroPlan> plans = new ArrayList<>(n);
        List<List<String>> skills = new ArrayList<>(n);
        List<List<String>> trinkets = new ArrayList<>(n);
        for (String hid : pickedHeroes) {
            HeroDef def = gd.heroes.get(hid);
            HeroPlan plan = PLANS.getOrDefault(hid, new HeroPlan(new String[0], new String[0], new int[]{5, 5, 5, 5}));
            plans.add(plan);
            skills.add(validSkills(def, plan.skills));
            trinkets.add(validTrinkets(gd, hid, plan.trinkets));
        }

        int[] order = bestOrder(plans);
        List<HeroLoadout> loadouts = new ArrayList<>(n);
        String[] variants = {"A", "B", "C", "D"};
        for (int pos = 0; pos < n; pos++) {
            int idx = order[pos];
            loadouts.add(new HeroLoadout(pickedHeroes.get(idx), skills.get(idx), trinkets.get(idx),
                    variants[pos % variants.length], ""));
        }
        TeamConfig cfg = new TeamConfig(getName() + " G" + snapshot.seriesGame(), loadouts);
        String err = ArenaEngine.validateTeamConfig(cfg);
        if (err != null) {
            // Safe fallback: defaults and first legal trinkets.
            List<HeroLoadout> fallback = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                String hid = pickedHeroes.get(i);
                HeroDef def = gd.heroes.get(hid);
                List<String> sk;
                if ("abomination".equals(hid)) {
                    sk = Arrays.stream(def.skills).map(s -> s.id).toList();
                } else {
                    sk = Arrays.asList(def.defaultSkills);
                }
                fallback.add(new HeroLoadout(hid, sk, List.of(), variants[i % variants.length], ""));
            }
            cfg = new TeamConfig(getName() + " G" + snapshot.seriesGame(), fallback);
            if (ArenaEngine.validateTeamConfig(cfg) != null) {
                throw new IllegalStateException("Invalid fallback loadout: " + ArenaEngine.validateTeamConfig(cfg));
            }
        }
        return cfg;
    }

    private static List<String> validSkills(HeroDef def, String[] wanted) {
        if (def == null) return List.of();
        if ("abomination".equals(def.id)) {
            List<String> all = new ArrayList<>();
            for (SkillDef s : def.skills) all.add(s.id);
            return all;
        }
        List<String> out = new ArrayList<>();
        for (String id : wanted) {
            if (def.getSkill(id) != null && !out.contains(id)) out.add(id);
        }
        for (SkillDef s : def.skills) {
            if (out.size() >= 4) break;
            if (!out.contains(s.id)) out.add(s.id);
        }
        return out;
    }

    private static List<String> validTrinkets(GameData gd, String heroId, String[] wanted) {
        List<String> out = new ArrayList<>();
        for (String id : wanted) {
            TrinketDef t = gd.trinkets.get(id);
            if (t == null || out.contains(id)) continue;
            String cls = t.heroClass;
            if (cls == null || cls.isEmpty() || heroId.equals(cls)) out.add(id);
            if (out.size() >= 2) break;
        }
        if (out.size() < 2) {
            for (TrinketDef t : gd.trinkets.values()) {
                String cls = t.heroClass;
                if ((cls == null || cls.isEmpty() || heroId.equals(cls)) && !out.contains(t.id)) {
                    out.add(t.id);
                    if (out.size() >= 2) break;
                }
            }
        }
        return out;
    }

    private static int[] bestOrder(List<HeroPlan> plans) {
        int n = plans.size();
        int[] perm = new int[n];
        for (int i = 0; i < n; i++) perm[i] = i;
        int[] best = perm.clone();
        int bestScore = Integer.MIN_VALUE;
        // n is 4 in championship games; permutation enumeration is tiny.
        List<int[]> perms = new ArrayList<>();
        permute(perm, 0, perms);
        for (int[] p : perms) {
            int score = 0;
            for (int pos = 0; pos < n; pos++) score += plans.get(p[pos]).rankScore[pos];
            if (score > bestScore) {
                bestScore = score;
                best = p.clone();
            }
        }
        return best;
    }

    private static void permute(int[] a, int k, List<int[]> out) {
        if (k == a.length) {
            out.add(a.clone());
            return;
        }
        for (int i = k; i < a.length; i++) {
            int tmp = a[k]; a[k] = a[i]; a[i] = tmp;
            permute(a, k + 1, out);
            tmp = a[k]; a[k] = a[i]; a[i] = tmp;
        }
    }

    /* ----------------------------------- combat ----------------------------------- */

    private static final class TimeUp extends RuntimeException {
        TimeUp() { super(null, null, false, false); }
    }

    private static final TimeUp TIME_UP = new TimeUp();

    private static final class Ctx {
        long deadline;
        long nodes;
        boolean debug;
        Action[] pv = new Action[16];
        ArenaEngine.SearchScratch[] scratch;
    }

    @Override
    public Action chooseAction(Observation obs, ArenaEngine engine) {
        long start = System.nanoTime();
        List<Action> legal = obs.legalActions;
        if (legal == null || legal.isEmpty()) {
            List<UnitState> alive = engine.livingHeroes(obs.viewerTeam);
            return Action.pass(alive.isEmpty() ? "t0_0" : alive.get(0).uid);
        }
        int my = obs.viewerTeam;
        if (Boolean.getBoolean("bot.greedy")) {
            Action greedyBest = null;
            double greedyVal = -1e18;
            for (Action act : legal) {
                if (isPass(act)) continue;
                double v = actionPriority(engine, act);
                if (v > greedyVal) {
                    greedyVal = v;
                    greedyBest = act;
                }
            }
            return greedyBest == null ? legal.get(0) : greedyBest;
        }
        Ctx ctx = new Ctx();
        ctx.deadline = start + SEARCH_BUDGET_NANOS;
        ctx.debug = Boolean.getBoolean("bot.debug");
        ctx.scratch = new ArenaEngine.SearchScratch[10];
        for (int i = 0; i < ctx.scratch.length; i++) ctx.scratch[i] = new ArenaEngine.SearchScratch();

        final class RootChild {
            final Action action;
            final ArenaEngine engine;
            double score;
            RootChild(Action action, ArenaEngine engine, double score) {
                this.action = action; this.engine = engine; this.score = score;
            }
        }

        List<RootChild> rootChildren = new ArrayList<>(legal.size());
        for (Action act : legal) {
            if (isPass(act)) continue;
            if (System.nanoTime() >= ctx.deadline && !rootChildren.isEmpty()) break;
            try {
                ArenaEngine sim = engine.cloneForSearch(ctx.scratch[0]);
                sim.searchOutcomeMode = 0;
                sim.chanceOracle = ORACLE;
                sim.stepLegalForSearch(act);
                rootChildren.add(new RootChild(act, sim, evaluate(sim, my)));
            } catch (RuntimeException ex) {
                // Ignore an action the simulator rejects; the engine's list should be legal.
            }
        }
        if (rootChildren.isEmpty()) {
            for (Action act : legal) {
                try {
                    ArenaEngine sim = engine.cloneForSearch(ctx.scratch[0]);
                    sim.searchOutcomeMode = 0;
                    sim.chanceOracle = ORACLE;
                    sim.stepLegalForSearch(act);
                    rootChildren.add(new RootChild(act, sim, evaluate(sim, my)));
                } catch (RuntimeException ex) {
                    // try next
                }
            }
        }
        if (rootChildren.isEmpty()) return legal.get(0);
        rootChildren.sort((a, b) -> Double.compare(b.score, a.score));
        lastRootCount = rootChildren.size();
        if (Boolean.getBoolean("bot.debug")) {
            System.err.println("--- root static (my=" + my + ", active=" + engine.state.activeTeam + ") ---");
            for (RootChild rc : rootChildren) {
                System.err.println(String.format("%.2f  %s %s %s", rc.score, rc.action.kind, rc.action.skillId, rc.action.targetUids));
            }
            for (RootChild rc : rootChildren) {
                if (!"plague_grenade".equals(rc.action.skillId) && !"disorienting_blast".equals(rc.action.skillId)
                        && !"break_guard".equals(rc.action.skillId)) continue;
                System.err.println("  DBG " + rc.action.skillId + " -> " + rc.action.targetUids);
                for (int tm = 0; tm < 2; tm++) {
                    for (UnitState u : rc.engine.state.teams[tm]) {
                        if (!u.alive || u.isCorpse) continue;
                        StringBuilder ds = new StringBuilder();
                        for (ActiveDot d : u.dots) ds.append(d.kind).append(':').append(d.amount).append('x').append(d.roundsLeft).append(' ');
                        System.err.println("    " + u.uid + " hp=" + u.hp + "/" + u.maxHp + " st=" + u.stress
                                + " stun=" + u.stunned + " daze=" + u.dazed + " rank=" + u.rank + " dots=[" + ds + "]");
                    }
                }
            }
        }

        Action best = rootChildren.get(0).action;
        double bestScore = rootChildren.get(0).score;
        int completedDepth = 1;

        if (Boolean.getBoolean("bot.rollout")) {
            try {
                for (RootChild rc : rootChildren) {
                    if (System.nanoTime() >= ctx.deadline) throw TIME_UP;
                    rc.score = rollout(rc.engine, my, ctx);
                }
                rootChildren.sort((a, b) -> Double.compare(b.score, a.score));
                best = rootChildren.get(0).action;
                bestScore = rootChildren.get(0).score;
                completedDepth = 0;
            } catch (TimeUp t) {
                // Fall through to the regular search with whatever remains.
            }
        }

        // Even depths end after the opponent has had the same number of actions as
        // us, so a delayed (dazed) enemy is still seen inside the horizon.
        int maxDepth = Integer.getInteger("bot.maxDepth", 10);
        for (int depth = 2; depth <= maxDepth && completedDepth != 0; depth += 2) {
            if (System.nanoTime() >= ctx.deadline) break;
            try {
                double alpha = -INF;
                double beta = INF;
                Action depthBest = null;
                double depthBestScore = -INF;
                Action[] depthBestPv = ctx.debug ? new Action[16] : null;
                rootChildren.sort((a, b) -> Double.compare(b.score, a.score));
                for (RootChild rc : rootChildren) {
                    if (System.nanoTime() >= ctx.deadline) throw TIME_UP;
                    double v = search(rc.engine, depth - 1, alpha, beta, my, ctx, 1);
                    rc.score = v;
                    if (v > depthBestScore) {
                        depthBestScore = v;
                        depthBest = rc.action;
                        if (ctx.debug) {
                            depthBestPv[0] = rc.action;
                            for (int k = 1; k < depth; k++) depthBestPv[k] = ctx.pv[k];
                        }
                    }
                    if (v > alpha) alpha = v;
                }
                if (depthBest != null) {
                    best = depthBest;
                    bestScore = depthBestScore;
                    completedDepth = depth;
                }
                lastDepth = completedDepth;
                lastNodes = ctx.nodes;
                lastMs = (System.nanoTime() - start) / 1_000_000L;
                if (Boolean.getBoolean("bot.debug")) {
                    System.err.println("depth " + depth + " best=" + depthBest + " score=" + depthBestScore + " nodes=" + ctx.nodes);
                    if (true) {
                        for (RootChild rc : rootChildren) {
                            System.err.println(String.format("  d2 %.2f %s %s %s", rc.score, rc.action.kind, rc.action.skillId, rc.action.targetUids));
                        }
                    }
                    if (depthBestPv != null) {
                        StringBuilder pv = new StringBuilder("  pv:");
                        for (int k = 0; k < depth; k++) pv.append(" [").append(depthBestPv[k]).append("]");
                        System.err.println(pv);
                    }
                }
            } catch (TimeUp t) {
                break;
            }
        }
        lastDepth = completedDepth;
        lastNodes = ctx.nodes;
        lastMs = (System.nanoTime() - start) / 1_000_000L;
        if (best == null) best = rootChildren.get(0).action;
        if (System.getProperty("bot.debugFile") != null) {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format("round=%d my=%d active=%d turn=%d depth=%d nodes=%d ms=%d chosen=%s%n",
                    engine.state.roundNum, my, engine.state.activeTeam, engine.state.turnCount,
                    completedDepth, ctx.nodes, lastMs, best));
            rootChildren.sort((a, b) -> Double.compare(b.score, a.score));
            int k = 0;
            for (RootChild rc : rootChildren) {
                if (k++ >= 8) break;
                sb.append(String.format("  %.2f %s %s %s%n", rc.score, rc.action.kind, rc.action.skillId, rc.action.targetUids));
            }
            logDebug(sb.toString());
        }
        return best;
    }

    private static boolean isPass(Action a) {
        return a == null || "PASS".equals(a.kind) || "SURRENDER".equals(a.kind);
    }

    private static final int MAX_BEAM = 6;

    private static ArenaEngine.SearchScratch scratch(Ctx ctx, int level) {
        return ctx.scratch[Math.min(level, ctx.scratch.length - 1)];
    }

    /**
     * Alpha-beta with internal move ordering by a one-step static evaluation and
     * a beam on the most promising moves. Depth counts remaining plies.
     */
    private static double search(ArenaEngine e, int depth, double alpha, double beta, int my, Ctx ctx, int level) {
        if (((++ctx.nodes) & 15L) == 0L && System.nanoTime() >= ctx.deadline) throw TIME_UP;
        if (e.state.finished) return terminalScore(e, my);
        if (depth <= 0) {
            finishRound(e, ctx);
            return evaluate(e, my);
        }

        List<Action> legal;
        try {
            legal = e.getLegalActions();
        } catch (RuntimeException ex) {
            return evaluate(e, my);
        }
        if (legal == null || legal.isEmpty()) return evaluate(e, my);
        boolean maximizing = e.state.activeTeam == my;
        int n = legal.size();
        Action[] acts = new Action[n];
        double[] vals = new double[n];
        int m = 0;
        if (depth == 1) {
            for (int i = 0; i < n; i++) {
                Action act = legal.get(i);
                if (isPass(act) && n > 1) continue;
                ArenaEngine sim;
                try {
                    sim = e.cloneForSearch(scratch(ctx, level + 1));
                    sim.searchOutcomeMode = 0;
                    sim.chanceOracle = ORACLE;
                    sim.stepLegalForSearch(act);
                } catch (RuntimeException ex) {
                    continue;
                }
                acts[m] = act;
                vals[m] = evaluate(sim, my);
                m++;
            }
            if (m == 0) return evaluate(e, my);
            double best = maximizing ? -INF : INF;
            int bestIdx = 0;
            for (int i = 0; i < m; i++) {
                if (maximizing) {
                    if (vals[i] > best) { best = vals[i]; bestIdx = i; }
                } else {
                    if (vals[i] < best) { best = vals[i]; bestIdx = i; }
                }
            }
            if (ctx.debug) ctx.pv[level] = acts[bestIdx];
            return best;
        }
        // Shallow nodes: order by a cheap action estimate, then only clone/simulate
        // the beam. This removes the trial simulation of every legal action.
        for (int i = 0; i < n; i++) {
            Action act = legal.get(i);
            if (isPass(act) && n > 1) continue;
            acts[m] = act;
            vals[m] = actionPriority(e, act);
            m++;
        }
        if (m == 0) return evaluate(e, my);
        // insertion sort descending by actor-perspective priority
        for (int i = 1; i < m; i++) {
            double v = vals[i];
            Action a = acts[i];
            int j = i - 1;
            while (j >= 0 && vals[j] < v) {
                vals[j + 1] = vals[j];
                acts[j + 1] = acts[j];
                j--;
            }
            vals[j + 1] = v;
            acts[j + 1] = a;
        }
        int beam = Math.min(m, Integer.getInteger("bot.beam", MAX_BEAM));
        double best = maximizing ? -INF : INF;
        boolean any = false;
        Action[] bestLine = ctx.debug ? new Action[16] : null;
        for (int i = 0; i < beam; i++) {
            ArenaEngine child;
            try {
                child = e.cloneForSearch(scratch(ctx, level + 1));
                child.searchOutcomeMode = 0;
                child.chanceOracle = ORACLE;
                child.stepLegalForSearch(acts[i]);
            } catch (RuntimeException ex) {
                continue;
            }
            any = true;
            double v = search(child, depth - 1, alpha, beta, my, ctx, level + 1);
            if (maximizing) {
                if (v > best) {
                    best = v;
                    if (ctx.debug) {
                        bestLine[0] = acts[i];
                        for (int k = 1; k < depth; k++) bestLine[k] = ctx.pv[level + k];
                    }
                }
                if (best > alpha) alpha = best;
            } else {
                if (v < best) {
                    best = v;
                    if (ctx.debug) {
                        bestLine[0] = acts[i];
                        for (int k = 1; k < depth; k++) bestLine[k] = ctx.pv[level + k];
                    }
                }
                if (best < beta) beta = best;
            }
            if (alpha >= beta) break;
        }
        if (ctx.debug && any) {
            for (int k = 0; k < depth; k++) ctx.pv[level + k] = bestLine[k];
        }
        return any ? best : evaluate(e, my);
    }

    /**
     * Fast deterministic playout used as a long-horizon value estimate. Both sides
     * greedily pick the highest actor-perspective priority action.
     */
    private static double rollout(ArenaEngine e, int my, Ctx ctx) {
        int steps = 0;
        while (!e.state.finished && steps < 400) {
            if (((++steps) & 7) == 0 && System.nanoTime() >= ctx.deadline) throw TIME_UP;
            List<Action> legal;
            try {
                legal = e.getLegalActions();
            } catch (RuntimeException ex) {
                break;
            }
            if (legal == null || legal.isEmpty()) break;
            int n = legal.size();
            Action best = null;
            double bestVal = -1e18;
            for (int i = 0; i < n; i++) {
                Action act = legal.get(i);
                if (isPass(act) && n > 1) continue;
                double v = actionPriority(e, act);
                if (v > bestVal) {
                    bestVal = v;
                    best = act;
                }
            }
            if (best == null) best = legal.get(0);
            try {
                e.stepLegalForSearch(best);
            } catch (RuntimeException ex) {
                break;
            }
        }
        if (e.state.finished) return terminalScore(e, my);
        return evaluate(e, my);
    }

    private static double terminalScore(ArenaEngine e, int my) {
        Integer w = e.state.winner;
        if (w == null) return 0.0;
        return w == my ? WIN_SCORE : -WIN_SCORE;
    }

    /**
     * Playout the remainder of the current round with a cheap greedy policy so that
     * leaves are compared at a round boundary (no half-acted units distorting it).
     */
    private static void finishRound(ArenaEngine e, Ctx ctx) {
        int round = e.state.roundNum;
        int guard = 0;
        while (!e.state.finished && e.state.roundNum == round && guard++ < 8) {
            if (System.nanoTime() >= ctx.deadline) throw TIME_UP;
            List<Action> legal;
            try {
                legal = e.getLegalActions();
            } catch (RuntimeException ex) {
                break;
            }
            if (legal == null || legal.isEmpty()) break;
            int n = legal.size();
            Action best = null;
            double bestVal = -1e18;
            for (int i = 0; i < n; i++) {
                Action act = legal.get(i);
                if (isPass(act) && n > 1) continue;
                double v = actionPriority(e, act);
                if (v > bestVal) {
                    bestVal = v;
                    best = act;
                }
            }
            if (best == null) best = legal.get(0);
            try {
                e.stepLegalForSearch(best);
            } catch (RuntimeException ex) {
                break;
            }
        }
    }

    private static double evaluate(ArenaEngine e, int my) {
        GameState st = e.state;
        if (st.finished) return terminalScore(e, my);
        double score = 0.0;
        for (int team = 0; team < 2; team++) {
            double sign = team == my ? 1.0 : -1.0;
            for (UnitState u : st.teams[team]) {
                // A killed unit can still be present as a corpse with alive=true
                // and hp restored to maxHp. It has no turns and must be treated as dead.
                if (!u.alive || u.isCorpse) continue;
                double v;
                double maxHp = u.maxHp;
                boolean door = u.atDeathsDoor || u.hp <= 0;
                if (door) {
                    v = maxHp * 0.32;
                } else {
                    // Being alive is worth a lot: a unit with 1 HP still gets full turns.
                    v = maxHp * 0.42 + u.hp * 0.85;
                }

                int stress = Math.max(0, Math.min(200, u.stress));
                if (stress <= 100) {
                    double s = stress / 100.0;
                    v -= maxHp * 0.25 * s * s;
                } else {
                    double s = (stress - 100) / 100.0;
                    v -= maxHp * (0.25 + 0.55 * s * s);
                }

                double dot = 0.0;
                for (ActiveDot d : u.dots) {
                    // Long bleeds (e.g. Caltrops: 2 x 25) last for the rest of a typical
                    // fight, so cap at a realistic remaining battle length.
                    int rounds = Math.min(d.roundsLeft, 10);
                    dot += d.amount * rounds;
                }
                if (!door) {
                    dot = Math.min(dot, Math.max(0, u.hp));
                    v -= dot * 0.65;
                } else {
                    double heart = 0.0;
                    for (ActiveDot d : u.dots) heart += d.amount * Math.min(d.roundsLeft, 10) * 0.05;
                    v -= heart;
                }

                if (u.stunned) v -= maxHp * 0.30;
                // Daze only delays a unit's turn; it does not remove the threat. The
                // search itself captures the benefit of killing the delayed unit.
                // Still charge a modest amount so that a daze pushing the victim's turn
                // beyond the odd/even search horizon does not look like a free skipped turn.
                // Daze only reorders the unit's action within its team's round; the
                // search/finishRound horizon already resolves the actual turn order.
                // A unit that has not acted yet this round still owns an action. This
                // makes leaf values phase-independent when the horizon ends mid-round.
                if (!u.actedThisRound && !u.stunned) v += maxHp * 0.22;
                if (u.markedRounds > 0) v -= 2.0 + maxHp * 0.06;
                if (u.stealthRounds > 0) v += maxHp * 0.12;
                if (u.riposteRounds > 0) v += maxHp * 0.05;
                if (u.aegisBlocks > 0) v += maxHp * 0.10 * u.aegisBlocks;
                if (u.guardedByUid != null) v += maxHp * 0.05;
                if (u.isAfflicted) v -= maxHp * 0.15;
                if (u.isVirtuous) v += maxHp * 0.15;
                // Rank matters: a hero pulled out of its skill launch ranks can lose
                // its best action. Value the best usable action at the current rank
                // against the best rank.
                v -= positionPenalty(u) * (team == my ? 0.5 : 0.15);

                for (ActiveBuff b : u.buffs) {
                    double mag;
                    if (b.statId == StatKey.DMG_PCT) mag = Math.abs(b.value) * 0.12;
                    else if (b.statId == StatKey.PROT) mag = Math.abs(b.value) * 0.12;
                    else if (b.statId == StatKey.DODGE) mag = Math.abs(b.value) * 0.10;
                    else if (b.statId == StatKey.CRIT) mag = Math.abs(b.value) * 0.12;
                    else if (b.statId == StatKey.STRESS_DMG_PCT) mag = Math.abs(b.value) * 0.05;
                    else if (b.statId == StatKey.STRESS_RES) mag = Math.abs(b.value) * 0.04;
                    else if (b.statId == StatKey.ACC) mag = Math.abs(b.value) * 0.08;
                    else mag = 0.30;
                    int rounds = Math.min(4, Math.max(1, b.roundsLeft));
                    mag *= rounds * 0.6;
                    v += b.isDebuff ? -mag : mag;
                }

                score += sign * v;
            }
        }
        // Tempo: the side about to act has a small edge.
        score += st.activeTeam == my ? 2.0 : -2.0;
        return score;
    }

    private static UnitState findUnit(GameState st, String uid) {
        if (uid == null) return null;
        for (int team = 0; team < 2; team++) {
            for (UnitState u : st.teams[team]) {
                if (uid.equals(u.uid)) return u;
            }
        }
        return null;
    }

    /**
     * Cheap actor-perspective ordering score used to pick the beam at shallow
     * nodes. It must not mutate the engine and is only an ordering heuristic.
     */
    private static double actionPriority(ArenaEngine e, Action act) {
        if (act == null) return -1000.0;
        GameState st = e.state;
        UnitState actor = findUnit(st, act.actorUid);
        if (actor == null) return -1e9;
        if ("MOVE".equals(act.kind)) {
            int newRank = Math.max(1, Math.min(4, actor.rank + act.moveDelta));
            double gain = positionPenalty(actor) - positionPenaltyAt(actor, newRank);
            return gain * 0.5 + 0.5;
        }
        if (!"SKILL".equals(act.kind)) return -1000.0;
        SkillDef s = actor.heroDef.getSkill(act.skillId);
        if (s == null) return -1e9;
        double avg = (actor.heroDef.dmgMin + actor.heroDef.dmgMax) * 0.5;
        double pri = 0.0;
        int targets = 0;
        if (act.targetUids != null) {
            for (String uid : act.targetUids) {
                UnitState t = findUnit(st, uid);
                if (t == null) continue;
                if (t.isCorpse) continue;
                targets++;
                if (t.team != actor.team) {
                    double hit = Math.min(1.0, s.acc / 100.0) * 0.88;
                    double mult = 1.0 + s.dmgMod;
                    if (t.markedRounds > 0) mult += s.bonusDmgVsMarked;
                    if (t.stunned) mult += s.bonusDmgVsStunned;
                    if (t.guardedByUid != null) mult += s.bonusDmgVsGuarded;
                    boolean bleed = false, blight = false;
                    if (t.dots != null) {
                        for (ActiveDot d : t.dots) {
                            String k = String.valueOf(d.kind).toUpperCase();
                            if (k.contains("BLEED")) bleed = true;
                            if (k.contains("BLIGHT")) blight = true;
                        }
                    }
                    if (bleed) mult += s.bonusDmgVsBleed;
                    if (blight) mult += s.bonusDmgVsBlight;
                    double dmg = Math.max(0.0, avg * mult) * hit;
                    if (!t.atDeathsDoor && t.hp > 0 && dmg >= t.hp) dmg += t.maxHp * 0.32;
                    pri += dmg;
                    if (s.bleed != null) pri += s.bleed.amount * Math.min(s.bleed.rounds, 10) * 0.6 * hit;
                    if (s.blight != null) pri += s.blight.amount * Math.min(s.blight.rounds, 10) * 0.6 * hit;
                    pri += s.stressDmg * 0.35 * hit;
                    if (s.stunChance > 0) pri += 8.0 * hit;
                    if (s.dazeChance > 0) pri += 4.0 * hit;
                    if (s.markRounds > 0) pri += 4.0 * hit;
                } else {
                    double missing = t.atDeathsDoor ? t.maxHp : Math.max(0, t.maxHp - t.hp);
                    double heal = s.healPct * t.maxHp + s.healMin;
                    if (heal > 0 && missing > 0) pri += Math.min(heal, missing) * 0.9;
                    pri += s.stressHeal * 0.25;
                    if (s.guardRounds > 0) pri += 6.0;
                    if (s.aegisBlocks > 0) pri += 5.0 * s.aegisBlocks;
                    if (s.riposteRounds > 0) pri += 4.0;
                }
            }
        }
        if (targets == 0) {
            double missing = actor.atDeathsDoor ? actor.maxHp : Math.max(0, actor.maxHp - actor.hp);
            double heal = s.healPct * actor.maxHp + s.healMin;
            if (heal > 0 && missing > 0) pri += Math.min(heal, missing) * 0.8;
            pri += s.stressHeal * 0.25;
            if (s.guardRounds > 0) pri += 6.0;
            if (s.aegisBlocks > 0) pri += 5.0 * s.aegisBlocks;
            if (s.riposteRounds > 0) pri += 4.0;
        }
        if (s.pull != 0 || s.push != 0) pri += 1.5;
        return pri;
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, double[]> RANK_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Best single-action utility at each rank for this hero + skill loadout. */
    private static double[] rankTable(UnitState u) {
        StringBuilder key = new StringBuilder(u.heroId);
        double minReq = 2.0;
        for (SkillDef s : u.equippedSkillDefs) {
            if (s != null && s.requiresHpBelowPct > 0) minReq = Math.min(minReq, s.requiresHpBelowPct);
        }
        boolean low = minReq < 1.0 && u.maxHp > 0 && (double) u.hp / u.maxHp < minReq;
        key.append(low ? "|L" : "|H");
        for (SkillDef s : u.equippedSkillDefs) {
            if (s != null) key.append('|').append(s.id);
        }
        String k = key.toString();
        double[] cached = RANK_CACHE.get(k);
        if (cached != null) return cached;
        double[] table = new double[4];
        double avgDmg = (u.heroDef.dmgMin + u.heroDef.dmgMax) * 0.5;
        for (int rank = 1; rank <= 4; rank++) {
            double best = 0.0;
            for (SkillDef s : u.equippedSkillDefs) {
                if (s == null) continue;
                if (s.requiresHpBelowPct > 0 && !low) continue;
                if (!s.canLaunchFrom(rank)) continue;
                double util = 0.0;
                double mult = s.isAoe ? 2.0 : 1.0;
                util += Math.max(0.0, avgDmg * (1.0 + s.dmgMod)) * mult;
                if (s.bleed != null) util += s.bleed.amount * Math.min(s.bleed.rounds, 10) * 0.6 * mult;
                if (s.blight != null) util += s.blight.amount * Math.min(s.blight.rounds, 10) * 0.6 * mult;
                util += s.stressDmg * 0.35 * mult;
                if (s.healPct > 0) util += s.healPct * 36.0;
                util += s.healMin * 0.7;
                util += s.stressHeal * 0.25;
                if (s.guardRounds > 0) util += 6.0;
                if (s.aegisBlocks > 0) util += 5.0 * s.aegisBlocks;
                if (s.riposteRounds > 0) util += 4.0;
                if (s.stunChance > 0) util += 4.0;
                if (s.dazeChance > 0) util += 3.0;
                if (s.markRounds > 0) util += 2.0;
                if (s.pull != 0 || s.push != 0) util += 1.5;
                if (util > best) best = util;
            }
            table[rank - 1] = best;
        }
        RANK_CACHE.putIfAbsent(k, table);
        return table;
    }

    private static double positionPenalty(UnitState u) {
        return positionPenaltyAt(u, u.rank);
    }

    private static double positionPenaltyAt(UnitState u, int rank) {
        double[] table = rankTable(u);
        int idx = Math.max(0, Math.min(3, rank - 1));
        double best = 0.0;
        for (double v : table) if (v > best) best = v;
        return best - table[idx];
    }
}
