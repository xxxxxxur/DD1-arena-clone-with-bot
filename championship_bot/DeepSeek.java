package championship_bot;

import com.circus.bot.AbstractBot;
import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBot;
import com.circus.championship.DraftState.DraftSnapshot;
import com.circus.championship.DraftState.Step;
import com.circus.engine.ArenaEngine;
import com.circus.engine.EffectiveStats;
import com.circus.engine.GameData;
import com.circus.engine.StatKey;
import com.circus.engine.Models;
import com.circus.engine.Models.*;

import java.util.*;

/**
 * Championship bot: role-aware BO3 draft, pre-built loadouts, and a
 * beam/alpha-beta combat search that always returns a legal action well
 * inside the 250 ms step budget.
 */
public class DeepSeek extends AbstractBot implements ChampionshipBot {
    private static final long SEARCH_BUDGET_NANOS = 190_000_000L;
    private static final double INF = 1e18;

    // All three lineups use a houndmaster/occultist back pair, which tested
    // best against the official strong bot.  Only the first two picks are
    // fearless-locked, so the shared P3 pair can legally be reused in every
    // game while the front pair stays different.
    private static final String[][] PACKAGES = {
            {"man_at_arms", "crusader", "houndmaster", "occultist", "highwayman", "flagellant", "bounty_hunter", "musketeer"},
            {"shieldbreaker", "hellion", "houndmaster", "occultist", "crusader", "flagellant", "bounty_hunter", "arbalest"},
            {"leper", "bounty_hunter", "houndmaster", "occultist", "flagellant", "plague_doctor", "vestal", "arbalest"}
    };
    private static final String[][] CORE_PICKS = {
            {"man_at_arms", "crusader"},
            {"shieldbreaker", "hellion"},
            {"leper", "bounty_hunter"}
    };
    // Canonical front-to-back order for every hero.  This preserves the
    // tested lineups and keeps squishy supports out of rank 1 on fallbacks.
    private static final List<String> FRONT_ORDER = Arrays.asList(
            "man_at_arms", "crusader", "hellion", "leper", "shieldbreaker",
            "highwayman", "bounty_hunter", "flagellant", "abomination", "antiquarian");
    private static final List<String> BACK_ORDER = Arrays.asList(
            "houndmaster", "occultist", "plague_doctor", "vestal", "arbalest", "musketeer",
            "grave_robber", "jester");
    private static final String[] BAN_ORDER = {
            "abomination", "grave_robber", "jester", "vestal",
            "plague_doctor", "antiquarian", "flagellant"
    };
    private static final String[] TIER = {
            "leper", "hellion", "man_at_arms", "houndmaster", "plague_doctor", "vestal",
            "crusader", "shieldbreaker", "highwayman", "occultist", "bounty_hunter",
            "flagellant", "abomination", "arbalest", "musketeer", "grave_robber",
            "jester", "antiquarian"
    };
    private static final Set<String> G3_SHARED = new HashSet<>(Arrays.asList(PACKAGES[2]));
    private static final Set<String> HEALERS = new HashSet<>(Arrays.asList(
            "vestal", "plague_doctor", "occultist", "flagellant"));
    private static final Set<String> FRONTS = new HashSet<>(Arrays.asList(
            "hellion", "leper", "man_at_arms", "crusader", "shieldbreaker",
            "bounty_hunter", "flagellant", "houndmaster", "abomination"));
    private static final Set<String> BACKS = new HashSet<>(Arrays.asList(
            "plague_doctor", "vestal", "occultist", "arbalest", "musketeer",
            "jester", "grave_robber", "antiquarian", "houndmaster"));

    private static final Map<String, Integer> HERO_VALUE = new HashMap<>();
    private static final Map<String, HeroBuild> BUILDS = new HashMap<>();

    static {
        String[] order = {
                "leper", "hellion", "man_at_arms", "houndmaster", "plague_doctor", "vestal",
                "crusader", "shieldbreaker", "highwayman", "occultist", "bounty_hunter",
                "flagellant", "abomination", "arbalest", "musketeer", "grave_robber",
                "jester", "antiquarian"
        };
        int[] value = {18, 17, 16, 15, 14, 14, 13, 13, 12, 12, 11, 11, 10, 9, 9, 8, 7, 5};
        for (int i = 0; i < order.length; i++) HERO_VALUE.put(order[i], value[i]);

        put("hellion", new String[]{"wicked_hack", "iron_swan", "if_it_bleeds", "adrenaline_rush"},
                new String[]{"executioner_halberd", "razor_pin"}, 1, 2);
        put("leper", new String[]{"chop", "hew", "revenge", "solemnity"},
                new String[]{"gladiator_mask", "invigorating_balm"}, 1, 2);
        put("plague_doctor", new String[]{"plague_grenade", "blinding_gas", "noxious_blast", "battlefield_medicine"},
                new String[]{"volatile_concoction", "hazard_mask"}, 3, 4);
        put("vestal", new String[]{"judgement", "divine_grace", "gods_comfort", "dazzling_light"},
                new String[]{"idol_of_purity", "tome_of_fury"}, 3, 4);
        put("man_at_arms", new String[]{"crush", "rampart", "defender", "bellow"},
                new String[]{"protector_kite", "veteran_gauntlet"}, 1, 2);
        put("highwayman", new String[]{"wicked_slice", "pistol_shot", "duelist_advance", "opened_vein"},
                new String[]{"powder_flask", "parrying_dagger"}, 2, 3);
        put("houndmaster", new String[]{"hounds_rush", "whistle", "guard_dog", "lick_wounds"},
                new String[]{"attack_whistle", "training_whistle"}, 2, 3);
        put("occultist", new String[]{"abyssal_artillery", "weakening_curse", "wyrd_reconstruction", "daemons_pull"},
                new String[]{"calling_saltes", "bleeding_skull"}, 3, 4);
        put("crusader", new String[]{"smite", "stunning_blow", "battle_heal", "holy_lance"},
                new String[]{"sacred_blade", "battle_scarred_helm"}, 1, 2);
        put("shieldbreaker", new String[]{"pierce", "break_guard", "spearing", "serpents_sway"},
                new String[]{"fang_talisman", "viper_spear_tip"}, 1, 2);
        put("abomination", new String[]{"transform", "manacles", "vomit", "absolution", "rake", "rage", "slam"},
                new String[]{"shattered_padlock", "clasp_of_the_beast"}, 1, 2);
        put("arbalest", new String[]{"sniper_shot", "bola", "battlefield_bandage", "flare"},
                new String[]{"piercing_quarrel", "medic_fullplate"}, 3, 4);
        put("musketeer", new String[]{"aimed_shot", "buckshot", "patch_up", "skeet_shot"},
                new String[]{"minie_ball", "tincture_of_iodine"}, 3, 4);
        put("jester", new String[]{"dirk_stab", "harvest", "heroic_end", "battle_ballad"},
                new String[]{"reaper_shroud", "blood_red_coin"}, 2, 3, 4);
        put("bounty_hunter", new String[]{"collect_bounty", "target_tag", "finish_him", "uppercut"},
                new String[]{"heartseeker", "bounty_notice"}, 1, 2);
        put("flagellant", new String[]{"punish", "rain_of_sorrows", "redeem", "endure"},
                new String[]{"crown_of_thorns", "gauntlet_of_absolution"}, 1, 2);
        put("grave_robber", new String[]{"pick", "lunge", "thrown_dagger", "shadow_fade"},
                new String[]{"cloak_and_dagger", "well_balanced_stiletto"}, 3, 4);
        put("antiquarian", new String[]{"kris_stab", "festering_vapours", "fortifying_vapours", "protect_me"},
                new String[]{"ghoul_claw", "black_diamond_mirror"}, 3, 4);
    }

    private static void put(String id, String[] skills, String[] trinkets, int... pref) {
        BUILDS.put(id, new HeroBuild(id, skills, trinkets, pref));
    }

    private static final class HeroBuild {
        final String id;
        final List<String> skills;
        final List<String> trinkets;
        final int[] pref;

        HeroBuild(String id, String[] skills, String[] trinkets, int[] pref) {
            this.id = id;
            this.skills = Arrays.asList(skills);
            this.trinkets = Arrays.asList(trinkets);
            this.pref = pref;
        }
    }

    // ---------- search state ----------
    private final EffectiveStats statScratch = new EffectiveStats();
    private final double[][] st = new double[8][StatKey.STAT_COUNT];
    private final UnitState[] unitAt = new UnitState[8];
    private final int[] hpAt = new int[8];
    private final int[] maxHpAt = new int[8];
    private final int[] stressAt = new int[8];
    private final boolean[] aliveAt = new boolean[8];
    private final boolean[] corpseAt = new boolean[8];
    private final int[] rankAt = new int[8];
    private final ArenaEngine.SearchScratch[] scratches = new ArenaEngine.SearchScratch[8];

    private long deadlineNs;
    private boolean timedOut;
    private int nodes;

    private static final int[] ROOT_BEAM = {0, 99, 14, 12, 10};
    private static final int[] BEAM = {0, 0, 14, 10, 8};
    private static final int[] EXPAND = {0, 28, 18, 16, 14};

    public DeepSeek(BotContext ctx) {
        super(ctx);
        initScratches();
    }

    public DeepSeek() {
        super("DeepSeek", (String) null);
        initScratches();
    }

    private void initScratches() {
        for (int i = 0; i < scratches.length; i++) scratches[i] = new ArenaEngine.SearchScratch();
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
        return "packages+roles";
    }

    @Override
    public String getLabelZh() {
        return getName();
    }

    @Override
    public String getLabelEn() {
        return getName();
    }

    // =====================================================================
    // Draft
    // =====================================================================

    @Override
    public List<String> chooseDraftAction(DraftSnapshot snapshot, int seat, long seed) {
        try {
            if (snapshot == null || snapshot.step() == null) return Collections.emptyList();
            Step step = snapshot.step();
            if (!step.isDraftActionStep()) return Collections.emptyList();
            int need = step.requiredCount;
            List<String> legal = snapshot.legalHeroes() == null ? Collections.emptyList() : snapshot.legalHeroes();
            if (legal.isEmpty()) return Collections.emptyList();

            if (step.isBan) return chooseBans(snapshot, need);
            return choosePicks(snapshot, need, legal);
        } catch (RuntimeException ex) {
            if (snapshot != null && snapshot.legalHeroes() != null && !snapshot.legalHeroes().isEmpty()) {
                return new ArrayList<>(snapshot.legalHeroes().subList(0, Math.min(
                        snapshot.step() == null ? 1 : snapshot.step().requiredCount,
                        snapshot.legalHeroes().size())));
            }
            return Collections.emptyList();
        }
    }

    private List<String> chooseBans(DraftSnapshot snap, int need) {
        List<String> legal = snap.legalHeroes();
        List<String> mine = snap.myPicks() == null ? Collections.emptyList() : snap.myPicks();
        List<String> enemy = snap.enemyPicks() == null ? Collections.emptyList() : snap.enemyPicks();
        List<String> result = new ArrayList<>(need);

        for (String h : BAN_ORDER) {
            if (result.size() >= need) break;
            if (legal.contains(h) && !mine.contains(h) && !enemy.contains(h) && !result.contains(h)) {
                result.add(h);
            }
        }
        for (String h : legal) {
            if (result.size() >= need) break;
            if (!mine.contains(h) && !enemy.contains(h) && !result.contains(h)) result.add(h);
        }
        return result;
    }

    private List<String> choosePicks(DraftSnapshot snap, int need, List<String> legal) {
        int game = Math.max(1, Math.min(3, snap.seriesGame()));
        List<String> mine = snap.myPicks() == null
                ? new ArrayList<>() : new ArrayList<>(snap.myPicks());
        List<String> result = new ArrayList<>(need);

        if (need == 1) {
            String core = CORE_PICKS[game - 1][mine.isEmpty() ? 0 : 1];
            if (legal.contains(core) && !mine.contains(core)) {
                result.add(core);
            } else {
                result.add(bestSingle(game, mine, legal));
            }
        } else {
            boolean hm = legal.contains("houndmaster") && !mine.contains("houndmaster");
            boolean occ = legal.contains("occultist") && !mine.contains("occultist");
            String ranged = firstLegal(legal, mine, "arbalest", "musketeer");
            String healer = firstLegal(legal, mine, "plague_doctor", "vestal", "flagellant");
            if (hm && occ) {
                result.add("houndmaster");
                result.add("occultist");
            } else if ((hm || occ) && ranged != null) {
                result.add(hm ? "houndmaster" : "occultist");
                result.add(ranged);
            } else if (ranged != null && healer != null) {
                result.add(ranged);
                result.add(healer);
            } else {
                List<String> cand = candidates(game, mine, legal);
                if (cand.size() >= 2) {
                    String bestA = null;
                    String bestB = null;
                    double best = -INF;
                    for (int i = 0; i < cand.size(); i++) {
                        for (int j = i + 1; j < cand.size(); j++) {
                            String a = cand.get(i);
                            String b = cand.get(j);
                            double sc = draftScore(game, a, mine) + draftScore(game, b, mine) + pairSynergy(a, b, mine);
                            if (sc > best) {
                                best = sc;
                                bestA = a;
                                bestB = b;
                            }
                        }
                    }
                    if (bestA != null) {
                        result.add(bestA);
                        result.add(bestB);
                    }
                } else if (!cand.isEmpty()) {
                    result.add(cand.get(0));
                }
            }
        }

        for (String h : legal) {
            if (result.size() >= need) break;
            if (!mine.contains(h) && !result.contains(h)) result.add(h);
        }
        return result;
    }

    private List<String> candidates(int game, List<String> mine, List<String> legal) {
        List<String> cand = new ArrayList<>();
        for (String h : PACKAGES[game - 1]) {
            if (legal.contains(h) && !mine.contains(h) && !cand.contains(h)) cand.add(h);
        }
        for (String h : TIER) {
            if (legal.contains(h) && !mine.contains(h) && !cand.contains(h)) cand.add(h);
        }
        return cand;
    }

    private String bestSingle(int game, List<String> mine, List<String> legal) {
        String best = null;
        double bestScore = -INF;
        for (String h : candidates(game, mine, legal)) {
            double sc = draftScore(game, h, mine);
            if (sc > bestScore) {
                bestScore = sc;
                best = h;
            }
        }
        if (best == null) {
            for (String h : legal) {
                if (!mine.contains(h)) return h;
            }
            return legal.isEmpty() ? "" : legal.get(0);
        }
        return best;
    }

    private double draftScore(int game, String h, List<String> mine) {
        double score = HERO_VALUE.getOrDefault(h, 5);
        int fronts = countRole(mine, FRONTS);
        int healers = countRole(mine, HEALERS);
        int backs = countRole(mine, BACKS);

        if (HEALERS.contains(h)) score += healers == 0 ? 55 : 8;
        if (FRONTS.contains(h)) {
            if (fronts < 2) score += 30;
            else if (fronts >= 3) score -= 8;
        }
        if (BACKS.contains(h) && backs < 2) score += 10;

        // Do not spend a game-1/game-2 pick on a game-3 package hero unless
        // there is no sensible alternative.
        if (game < 3 && mine.size() < 2 && G3_SHARED.contains(h)) score -= 60;
        // Keep the next game's front core available if this pick is a
        // fallback caused by a ban.  Picking it now would self-lock it.
        if (game < 3 && mine.size() < 2
                && ("shieldbreaker".equals(h) || "hellion".equals(h))) score -= 40;

        if ("bounty_hunter".equals(h) && (mine.contains("houndmaster") || mine.contains("highwayman")
                || mine.contains("occultist"))) score += 6;
        // Highwayman is the best fallback partner for the armor-break fronts;
        // keep him ahead of the generic healer bonus in those spots.
        if ("highwayman".equals(h) && (mine.contains("man_at_arms") || mine.contains("crusader")
                || mine.contains("shieldbreaker") || mine.contains("hellion"))) score += 60;
        if ("plague_doctor".equals(h) && (mine.contains("shieldbreaker") || mine.contains("hellion"))) score += 4;
        if ("vestal".equals(h) && (mine.contains("crusader") || mine.contains("man_at_arms"))) score += 4;

        return score;
    }

    private double pairSynergy(String a, String b, List<String> mine) {
        double s = 0;
        if (("plague_doctor".equals(a) && "shieldbreaker".equals(b))
                || ("shieldbreaker".equals(a) && "plague_doctor".equals(b))) s += 5;
        if (("bounty_hunter".equals(a) && ("houndmaster".equals(b) || "occultist".equals(b)))
                || ("bounty_hunter".equals(b) && ("houndmaster".equals(a) || "occultist".equals(a)))) s += 5;
        if (("vestal".equals(a) && "crusader".equals(b)) || ("vestal".equals(b) && "crusader".equals(a))) s += 4;
        if (("plague_doctor".equals(a) && "hellion".equals(b)) || ("plague_doctor".equals(b) && "hellion".equals(a))) s += 3;
        return s;
    }

    private int countRole(List<String> hs, Set<String> role) {
        int n = 0;
        for (String h : hs) if (role.contains(h)) n++;
        return n;
    }

    private String firstLegal(List<String> legal, List<String> mine, String... heroes) {
        for (String h : heroes) {
            if (legal.contains(h) && !mine.contains(h)) return h;
        }
        return null;
    }

    // =====================================================================
    // Loadout
    // =====================================================================

    @Override
    public TeamConfig buildLoadout(List<String> pickedHeroes, DraftSnapshot snapshot, int seat, long seed) {
        try {
            int game = snapshot == null ? 1 : Math.max(1, Math.min(3, snapshot.seriesGame()));
            List<String> picked = new ArrayList<>();
            GameData gd = GameData.get();
            if (pickedHeroes != null) {
                for (String h : pickedHeroes) {
                    if (gd.heroes.containsKey(h) && !picked.contains(h)) picked.add(h);
                }
            }
            for (String h : TIER) {
                if (picked.size() >= 4) break;
                if (gd.heroes.containsKey(h) && !picked.contains(h)) picked.add(h);
            }
            if (picked.size() > 4) picked = new ArrayList<>(picked.subList(0, 4));

            List<HeroLoadout> loadouts = canonicalOrder(picked);
            if (loadouts == null) loadouts = bestPermutation(picked, game);
            TeamConfig cfg = new TeamConfig(getName() + " G" + game, loadouts);
            String err = ArenaEngine.validateTeamConfig(cfg);
            if (err == null) return cfg;
            return fallbackLoadout(picked, game);
        } catch (RuntimeException ex) {
            return fallbackLoadout(Collections.emptyList(), 1);
        }
    }

    /** Canonical front-to-back order; null if any hero is unknown. */
    private List<HeroLoadout> canonicalOrder(List<String> picked) {
        if (picked == null || picked.size() != 4) return null;
        List<String> order = new ArrayList<>(4);
        for (String h : FRONT_ORDER) if (picked.contains(h)) order.add(h);
        for (String h : BACK_ORDER) if (picked.contains(h)) order.add(h);
        if (order.size() != 4) return null;
        List<HeroLoadout> loads = new ArrayList<>(4);
        for (int pos = 0; pos < 4; pos++) {
            String hid = order.get(pos);
            HeroBuild hb = BUILDS.get(hid);
            if (hb == null) return null;
            loads.add(new HeroLoadout(hid, hb.skills, hb.trinkets,
                    String.valueOf((char) ('A' + pos)), ""));
        }
        return loads;
    }

    private List<HeroLoadout> bestPermutation(List<String> picked, int game) {
        int n = picked.size();
        if (n == 0) return fallbackLoadout(Collections.emptyList(), game).heroes;
        if (n > 4) n = 4;

        double bestScore = -INF;
        int[] bestPerm = new int[n];
        int[] perm = new int[n];
        boolean[] used = new boolean[n];
        // The number of permutations is at most 24; recursion is simplest.
        PermState ps = new PermState(picked, game, bestScore, bestPerm);
        permute(ps, perm, used, 0, n);
        bestScore = ps.bestScore;
        bestPerm = ps.bestPerm;

        List<HeroLoadout> loads = new ArrayList<>(n);
        for (int pos = 0; pos < n; pos++) {
            String hid = picked.get(bestPerm[pos]);
            HeroBuild b = BUILDS.get(hid);
            if (b == null) {
                loads.add(defaultLoadout(hid, pos));
            } else {
                loads.add(new HeroLoadout(hid, b.skills, b.trinkets,
                        String.valueOf((char) ('A' + pos)), ""));
            }
        }
        return loads;
    }

    private static final class PermState {
        final List<String> picked;
        final int game;
        double bestScore;
        int[] bestPerm;

        PermState(List<String> picked, int game, double bestScore, int[] bestPerm) {
            this.picked = picked;
            this.game = game;
            this.bestScore = bestScore;
            this.bestPerm = bestPerm.clone();
        }
    }

    private void permute(PermState ps, int[] perm, boolean[] used, int pos, int n) {
        if (pos == n) {
            double score = 0;
            for (int p = 0; p < n; p++) score += rankScore(ps.picked.get(perm[p]), p);
            if (score > ps.bestScore) {
                ps.bestScore = score;
                ps.bestPerm = perm.clone();
            }
            return;
        }
        for (int i = 0; i < n; i++) {
            if (used[i]) continue;
            used[i] = true;
            perm[pos] = i;
            permute(ps, perm, used, pos + 1, n);
            used[i] = false;
        }
    }

    private double rankScore(String heroId, int rank) {
        HeroBuild b = BUILDS.get(heroId);
        GameData gd = GameData.get();
        HeroDef def = gd.heroes.get(heroId);
        if (b == null || def == null) return 0;

        double[] vals = new double[b.skills.size()];
        for (int i = 0; i < vals.length; i++) {
            SkillDef s = def.getSkill(b.skills.get(i));
            if (s == null || !s.canLaunchFrom(rank)) continue;
            vals[i] = skillValue(s, def);
        }
        Arrays.sort(vals);
        double raw = at(vals, 0) + 0.35 * at(vals, 1) + 0.15 * at(vals, 2) + 0.10 * at(vals, 3);
        raw *= rankFactor(b.pref, rank);
        // Squishy supports belong in the back; durable frontliners belong in
        // the front.  This hard bias matters more than the skill-value term.
        if (rank <= 1 && BACKS.contains(heroId)) raw -= 1000.0;
        if (rank >= 3 && FRONTS.contains(heroId)) raw -= 1000.0;
        if (rank <= 1) raw += def.maxHp * 0.04;
        raw += (3 - rank) * 0.15;
        return raw;
    }

    private static double at(double[] sorted, int fromTop) {
        int idx = sorted.length - 1 - fromTop;
        return idx >= 0 ? sorted[idx] : 0;
    }

    private static double rankFactor(int[] pref, int rank) {
        int r = rank + 1;
        for (int p : pref) if (p == r) return 1.0;
        for (int p : pref) if (Math.abs(p - r) == 1) return 0.9;
        return 0.75;
    }

    private static double skillValue(SkillDef s, HeroDef def) {
        double v;
        if (s.isAttack) {
            double avg = (def.dmgMin + def.dmgMax) * 0.5;
            v = avg * (1.0 + s.dmgMod);
            if (s.isAoe) v *= 1.30;
            if (s.armorPiercing) v *= 1.10;
            if (s.deathblowBonus > 0) v += s.deathblowBonus * 0.12;
            if (s.isFinale) v += 6;
            if (s.stunChance > 0) v += s.stunChance * 0.12;
            if (s.dazeChance > 0) v += s.dazeChance * 0.04;
            if (s.markRounds > 0) v += 3;
            v += dotValue(s.bleed, 0.40);
            v += dotValue(s.blight, 0.40);
            v += dotValue(s.horror, 0.25);
        } else if (s.healMax > 0 || s.healPct > 0 || s.selfHealMax > 0) {
            v = (s.healMin + s.healMax) * 0.5 + s.healPct * 30 + (s.selfHealMin + s.selfHealMax) * 0.5;
            v += s.stressHeal * 0.5 + s.partyStressHeal * 0.3;
        } else {
            v = 2;
            if (s.guardRounds > 0 || s.guardMeRounds > 0) v = 14;
            if (s.riposteRounds > 0) v = 10;
            if (s.stealthRounds > 0) v = 8;
            if (s.aegisBlocks > 0) v = 12;
            if (s.isTransform) v = 12;
            if (s.markRounds > 0) v = 5;
            if (s.targetBuffs != null && s.targetBuffs.length > 0) v = 8;
            if (s.selfBuffs != null && s.selfBuffs.length > 0) v = 8;
            if (s.partyBuffs != null && s.partyBuffs.length > 0) v = 12;
            if (s.curesBleed || s.curesBlight || s.curesHorror || s.clearsStun || s.clearsDebuffs) v += 3;
            if (s.clearsCorpses) v += 2;
        }
        if (s.maxUses > 0) v *= 1.0 + Math.min(4, s.maxUses) * 0.03;
        if (s.cooldown > 0) v *= 0.9;
        return v;
    }

    private static double dotValue(DotSpec d, double factor) {
        if (d == null) return 0;
        return d.chance * 0.01 * d.amount * d.rounds * factor;
    }

    private HeroLoadout defaultLoadout(String hid, int pos) {
        GameData gd = GameData.get();
        HeroDef def = gd.heroes.get(hid);
        if (def == null) return new HeroLoadout(hid, Collections.emptyList(), Collections.emptyList(), "", "");
        List<String> skills = new ArrayList<>();
        if ("abomination".equals(hid)) {
            for (SkillDef s : def.skills) skills.add(s.id);
        } else {
            for (String s : def.defaultSkills) if (s != null) skills.add(s);
            if (skills.isEmpty()) for (SkillDef s : def.skills) if (skills.size() < 4) skills.add(s.id);
        }
        return new HeroLoadout(hid, skills, Collections.emptyList(), String.valueOf((char) ('A' + pos)), "");
    }

    private TeamConfig fallbackLoadout(List<String> picked, int game) {
        List<String> use = new ArrayList<>();
        GameData gd = GameData.get();
        for (String h : picked) if (gd.heroes.containsKey(h) && !use.contains(h)) use.add(h);
        for (String h : TIER) {
            if (use.size() >= 4) break;
            if (gd.heroes.containsKey(h) && !use.contains(h)) use.add(h);
        }
        if (use.size() > 4) use = new ArrayList<>(use.subList(0, 4));

        List<HeroLoadout> loads = new ArrayList<>();
        for (int i = 0; i < use.size(); i++) loads.add(defaultLoadout(use.get(i), i));
        TeamConfig cfg = new TeamConfig(getName() + " G" + game, loads);
        // If even the default package is invalid, return it anyway; the bot
        // must not throw on the loadout step.
        return cfg;
    }

    // =====================================================================
    // Combat search
    // =====================================================================

    @Override
    public Action chooseAction(Observation obs, ArenaEngine engine) {
        if (obs == null || engine == null) return Action.pass("");
        if (obs.finished || engine.state == null || engine.state.finished) return fallbackPass(engine, obs.viewerTeam, obs);

        int me = obs.viewerTeam;
        List<Action> legal = obs.legalActions;
        if (legal == null || legal.isEmpty()) legal = engine.getLegalActions(me);
        if (legal == null || legal.isEmpty()) return fallbackPass(engine, me, obs);

        Action fallback = firstNonSurrender(legal);
        if (fallback == null) fallback = legal.get(0);

        deadlineNs = System.nanoTime() + SEARCH_BUDGET_NANOS;
        timedOut = false;
        nodes = 0;

        Action best = fallback;
        try {
            RootResult last = null;
            for (int depth = 1; depth <= 4; depth++) {
                if (depth > 1 && System.nanoTime() > deadlineNs - 60_000_000L) break;
                RootResult r = searchRoot(engine, me, depth);
                if (r == null) break;
                last = r;
                if (System.nanoTime() > deadlineNs - 25_000_000L) break;
            }
            if (last != null) best = last.action;
        } catch (RuntimeException ex) {
            best = fallback;
        }
        return best;
    }

    private Action firstNonSurrender(List<Action> legal) {
        for (Action a : legal) if (!"SURRENDER".equals(a.kind)) return a;
        return null;
    }

    private Action fallbackPass(ArenaEngine e, int me, Observation obs) {
        if (obs != null && obs.legalActions != null && !obs.legalActions.isEmpty()) {
            return obs.legalActions.get(0);
        }
        if (e != null) {
            List<UnitState> act = e.getSelectableActors(me);
            if (act != null && !act.isEmpty()) return Action.pass(act.get(0).uid);
            List<UnitState> liv = e.livingHeroes(me);
            if (liv != null && !liv.isEmpty()) return Action.pass(liv.get(0).uid);
        }
        return Action.pass("");
    }

    private static final class Scored {
        final Action action;
        final double value;
        final ArenaEngine child;

        Scored(Action action, double value, ArenaEngine child) {
            this.action = action;
            this.value = value;
            this.child = child;
        }
    }

    private static final class RootResult {
        final Action action;
        final double value;

        RootResult(Action action, double value) {
            this.action = action;
            this.value = value;
        }
    }

    private RootResult searchRoot(ArenaEngine e, int me, int depth) {
        List<Action> legal = e.getLegalActions(me);
        if (legal == null || legal.isEmpty()) return null;

        List<Scored> scored = new ArrayList<>(legal.size());
        for (Action a : legal) {
            if ("SURRENDER".equals(a.kind)) continue;
            if (depth > 1 && System.nanoTime() > deadlineNs) {
                timedOut = true;
                return null;
            }
            ArenaEngine child = e.cloneForSearch(scratches[0]);
            child.stepLegalForSearch(a);
            double v = evaluate(child, me);
            scored.add(new Scored(a, v, depth > 1 ? child : null));
        }
        if (scored.isEmpty()) return null;
        scored.sort((x, y) -> Double.compare(y.value, x.value));
        if (depth == 1) return new RootResult(scored.get(0).action, scored.get(0).value);

        int beam = Math.min(scored.size(), ROOT_BEAM[Math.min(depth, 4)]);
        double alpha = -INF;
        Action bestAction = scored.get(0).action;
        double bestValue = -INF;
        for (int i = 0; i < beam; i++) {
            Scored sc = scored.get(i);
            double v = search(sc.child, me, depth - 1, alpha, INF);
            if (timedOut) return null;
            if (v > bestValue) {
                bestValue = v;
                bestAction = sc.action;
            }
            if (v > alpha) alpha = v;
        }
        return new RootResult(bestAction, bestValue);
    }

    private double search(ArenaEngine e, int me, int depth, double alpha, double beta) {
        if (timedOut) return 0;
        if ((++nodes & 15) == 0 && System.nanoTime() > deadlineNs) {
            timedOut = true;
            return 0;
        }
        if (e.state == null) return 0;
        if (e.state.finished) return terminal(e, me);
        if (depth <= 0) return evaluate(e, me);

        int active = e.state.activeTeam;
        boolean max = active == me;
        List<Action> legal = e.getLegalActions(active);
        if (legal == null || legal.isEmpty()) return evaluate(e, me);

        prepare(e);
        try {
            legal.sort((a, b) -> Double.compare(quickScore(e, b), quickScore(e, a)));
        } catch (RuntimeException ex) {
            // Ordering is only a heuristic; legality is unaffected.
        }

        int expand = Math.min(legal.size(), EXPAND[Math.min(depth, 4)]);
        List<Scored> scored = new ArrayList<>(expand);
        for (int i = 0; i < expand; i++) {
            Action a = legal.get(i);
            if ("SURRENDER".equals(a.kind)) continue;
            if (System.nanoTime() > deadlineNs) {
                timedOut = true;
                return 0;
            }
            ArenaEngine child = e.cloneForSearch(scratches[Math.min(depth, 7)]);
            child.stepLegalForSearch(a);
            double v = evaluate(child, me);
            scored.add(new Scored(a, v, depth > 1 ? child : null));
        }
        if (scored.isEmpty()) return evaluate(e, me);

        scored.sort((x, y) -> max ? Double.compare(y.value, x.value) : Double.compare(x.value, y.value));
        if (depth == 1) return scored.get(0).value;

        int beam = Math.min(scored.size(), BEAM[Math.min(depth, 4)]);
        double best = max ? -INF : INF;
        for (int i = 0; i < beam; i++) {
            Scored sc = scored.get(i);
            double v = search(sc.child, me, depth - 1, alpha, beta);
            if (timedOut) return 0;
            if (max) {
                if (v > best) best = v;
                if (best > alpha) alpha = best;
                if (alpha >= beta) break;
            } else {
                if (v < best) best = v;
                if (best < beta) beta = best;
                if (alpha >= beta) break;
            }
        }
        return best;
    }

    private double terminal(ArenaEngine e, int me) {
        Integer w = e.state.winner;
        if (w == null) return 0;
        return w == me ? 1e7 : -1e7;
    }

    // ---------- position evaluation ----------

    private void prepare(ArenaEngine e) {
        for (int t = 0; t < 2; t++) {
            List<UnitState> list = e.state.teams[t];
            for (int i = 0; i < 4; i++) {
                int idx = t * 4 + i;
                UnitState u = i < list.size() ? list.get(i) : null;
                unitAt[idx] = u;
                if (u == null) {
                    aliveAt[idx] = false;
                    corpseAt[idx] = false;
                    hpAt[idx] = 0;
                    maxHpAt[idx] = 0;
                    stressAt[idx] = 0;
                    rankAt[idx] = i;
                    continue;
                }
                e.computeEffectiveStats(u, u, "", statScratch);
                int n = Math.min(st[idx].length, statScratch.values.length);
                System.arraycopy(statScratch.values, 0, st[idx], 0, n);
                aliveAt[idx] = u.alive;
                corpseAt[idx] = u.isCorpse;
                hpAt[idx] = u.hp;
                maxHpAt[idx] = u.maxHp;
                stressAt[idx] = u.stress;
                rankAt[idx] = u.rank;
            }
        }
    }

    private double evaluate(ArenaEngine e, int me) {
        if (e.state.finished) return terminal(e, me);
        prepare(e);
        double a = teamValue(0, me);
        double b = teamValue(1, me);
        double v = me == 0 ? a - b : b - a;
        v += e.state.activeTeam == me ? 3.0 : -3.0;
        return v;
    }

    private double teamValue(int team, int me) {
        double total = 0;
        int base = team * 4;
        for (int i = 0; i < 4; i++) {
            UnitState u = unitAt[base + i];
            if (u == null) continue;
            if (!u.alive) {
                if (u.isCorpse) total += 2;
                continue;
            }
            total += unitValue(u, base + i, 1 - team);
        }
        return total;
    }

    private double unitValue(UnitState u, int idx, int enemyTeam) {
        double hpRatio = maxHpAt[idx] > 0 ? clamp(hpAt[idx] / (double) maxHpAt[idx], 0, 1) : 0;
        double v = 95 + 55 * hpRatio;
        if (u.atDeathsDoor) v -= 35;
        if (stressAt[idx] >= 100) v -= 10 + Math.min(20, (stressAt[idx] - 100) * 0.10);

        if (u.dots != null) {
            for (ActiveDot d : u.dots) {
                if (d.kind == Models.DOT_HORROR) v -= d.amount * d.roundsLeft * 0.35;
                else if (d.kind == Models.DOT_REGEN) v += d.amount * d.roundsLeft * 0.40;
                else v -= d.amount * d.roundsLeft * 0.50;
            }
        }
        v += u.aegisBlocks * 7 + u.riposteRounds * 1.5 + u.stealthRounds * 2 + u.guardRounds * 2;
        if (u.guardedByUid != null) v += 8;
        if (u.markedRounds > 0) v -= u.markedRounds * 1.5;
        if (u.isVirtuous) v += 10;
        if (u.isAfflicted) v -= 12;

        v += threat(u, idx, enemyTeam) * 1.10;
        v += support(u, idx) * 0.50;
        return v;
    }

    private double threat(UnitState u, int idx, int enemyTeam) {
        double[] vals = new double[4];
        int n = 0;
        for (SkillDef s : u.equippedSkillDefs) {
            if (s == null || !s.isAttack) continue;
            if (!s.canLaunchFrom(u.rank)) continue;
            if (s.maxUses > 0) {
                Integer used = u.skillUses.get(s.id);
                if (used != null && used >= s.maxUses) continue;
            }
            if (s.cooldown > 0) {
                Integer cd = u.skillCooldowns.get(s.id);
                if (cd != null && cd > 0) continue;
            }

            double best = 0;
            int base = enemyTeam * 4;
            if (s.isAoe) {
                double sum = 0;
                for (int j = 0; j < 4; j++) {
                    UnitState t = unitAt[base + j];
                    if (t == null || !t.alive || t.isCorpse) continue;
                    if (!s.canTargetRank(t.rank)) continue;
                    if (t.stealthRounds > 0 && !s.ignoresStealth) continue;
                    sum += expectedDamage(u, t, s, idx, base + j) + controlValue(s, t);
                }
                best = sum * 0.85;
            } else {
                for (int j = 0; j < 4; j++) {
                    UnitState t = unitAt[base + j];
                    if (t == null || !t.alive || t.isCorpse) continue;
                    if (!s.canTargetRank(t.rank)) continue;
                    if (t.stealthRounds > 0 && !s.ignoresStealth) continue;
                    double dmg = expectedDamage(u, t, s, idx, base + j);
                    double val = dmg + controlValue(s, t);
                    if (val > best) best = val;
                }
            }
            if (best > 0) {
                if (n < 4) vals[n++] = best;
                else {
                    int min = 0;
                    for (int k = 1; k < 4; k++) if (vals[k] < vals[min]) min = k;
                    if (best > vals[min]) vals[min] = best;
                }
            }
        }
        Arrays.sort(vals);
        return vals[3] + 0.35 * vals[2] + 0.15 * vals[1] + 0.05 * vals[0];
    }

    private double support(UnitState u, int idx) {
        double total = 0;
        int team = u.team;
        int base = team * 4;
        for (SkillDef s : u.equippedSkillDefs) {
            if (s == null) continue;
            if (!s.canLaunchFrom(u.rank)) continue;
            boolean heal = s.healMax > 0 || s.healPct > 0 || s.selfHealMax > 0
                    || s.stressHeal > 0 || s.partyStressHeal > 0;
            boolean other = s.guardRounds > 0 || s.guardMeRounds > 0 || s.riposteRounds > 0
                    || s.stealthRounds > 0 || s.aegisBlocks > 0 || s.isTransform
                    || (s.targetBuffs != null && s.targetBuffs.length > 0)
                    || (s.selfBuffs != null && s.selfBuffs.length > 0)
                    || (s.partyBuffs != null && s.partyBuffs.length > 0);
            if (!heal && !other) continue;

            double val = 0;
            for (int j = 0; j < 4; j++) {
                UnitState ally = unitAt[base + j];
                if (ally == null || !ally.alive || ally.isCorpse) continue;
                double h = (s.healMin + s.healMax) * 0.5 + s.healPct * ally.maxHp;
                if (ally == u) h += (s.selfHealMin + s.selfHealMax) * 0.5;
                if (h > 0) {
                    double missing = Math.max(0, ally.maxHp - ally.hp);
                    double hv = Math.min(h, missing) * 0.9 + (ally.atDeathsDoor ? 25 : 0);
                    if (hv > val) val = hv;
                }
                if (s.stressHeal > 0 && ally.stress > 0) {
                    double sv = Math.min(s.stressHeal, ally.stress) * 0.7;
                    if (sv > val) val = sv;
                }
            }
            if (s.partyStressHeal > 0) {
                double sv = 0;
                for (int j = 0; j < 4; j++) {
                    UnitState ally = unitAt[base + j];
                    if (ally != null && ally.alive) sv += Math.min(s.partyStressHeal, ally.stress);
                }
                sv *= 0.5;
                if (sv > val) val = sv;
            }
            if (s.guardRounds > 0 || s.guardMeRounds > 0) val = Math.max(val, 14);
            if (s.riposteRounds > 0) val = Math.max(val, 10);
            if (s.stealthRounds > 0) val = Math.max(val, 7);
            if (s.aegisBlocks > 0) val = Math.max(val, s.aegisBlocks * 8);
            if (s.isTransform) val = Math.max(val, 10);
            if (s.targetBuffs != null && s.targetBuffs.length > 0) val = Math.max(val, 8);
            if (s.selfBuffs != null && s.selfBuffs.length > 0) val = Math.max(val, 8);
            if (s.partyBuffs != null && s.partyBuffs.length > 0) val = Math.max(val, 12);
            total += val * 0.6;
        }
        return total;
    }

    private double expectedDamage(UnitState a, UnitState t, SkillDef s, int ai, int ti) {
        double base = avgDamage(a) * (1.0 + s.dmgMod) * (1.0 + st[ai][StatKey.DMG_PCT]);
        if (t.markedRounds > 0) {
            base *= 1.0 + s.bonusDmgVsMarked + st[ti][StatKey.DMG_VS_MARKED_PCT];
        }
        if (t.hasDotKind(Models.DOT_BLEED)) {
            base *= 1.0 + s.bonusDmgVsBleed + st[ti][StatKey.DMG_VS_BLEED_PCT];
        }
        if (t.hasDotKind(Models.DOT_BLIGHT)) {
            base *= 1.0 + s.bonusDmgVsBlight + st[ti][StatKey.DMG_VS_BLIGHT_PCT];
        }
        if (t.stunned) {
            base *= 1.0 + s.bonusDmgVsStunned + st[ti][StatKey.DMG_VS_STUNNED_PCT];
        }
        double prot = st[ti][StatKey.PROT];
        if (s.armorPiercing) prot *= 0.25;
        base *= 1.0 - clamp(prot, 0, 0.90);
        base *= 1.0 + st[ti][StatKey.DAMAGE_TAKEN_PCT];

        double hit = ArenaEngine.computeHitChance(s.acc + st[ai][StatKey.ACC], st[ti][StatKey.DODGE]);
        hit = clamp(hit, 0.05, 1.0);
        double crit = (heroCrit(a) + s.critMod + st[ai][StatKey.CRIT]) / 100.0;
        crit = clamp(crit, 0, 1);
        double dmg = base * hit * (1.0 + 0.5 * crit);
        if (t.guardedByUid != null && !s.ignoresGuard) dmg *= 0.70;
        return dmg;
    }

    private static double avgDamage(UnitState u) {
        if (u.isBeast) return (u.heroDef.beastDmgMin + u.heroDef.beastDmgMax) * 0.5;
        return (u.heroDef.dmgMin + u.heroDef.dmgMax) * 0.5;
    }

    private static double heroCrit(UnitState u) {
        return u.isBeast ? u.heroDef.beastCrit : u.heroDef.crit;
    }

    private double controlValue(SkillDef s, UnitState t) {
        double v = 0;
        if (s.stunChance > 0) v += s.stunChance * 0.20;
        if (s.dazeChance > 0) v += s.dazeChance * 0.05;
        if (s.markRounds > 0) v += 3;
        if (s.bleed != null) v += s.bleed.chance * 0.01 * s.bleed.amount * s.bleed.rounds * 0.50;
        if (s.blight != null) v += s.blight.chance * 0.01 * s.blight.amount * s.blight.rounds * 0.50;
        if (s.horror != null) v += s.horror.chance * 0.01 * s.horror.amount * s.horror.rounds * 0.30;
        if (s.deathblowBonus > 0) v += s.deathblowBonus * 0.10;
        if (s.isFinale) v += 5;
        if (s.push > 0 || s.pull > 0) v += 2;
        return v;
    }

    private double quickScore(ArenaEngine e, Action a) {
        if ("PASS".equals(a.kind)) return -30;
        if ("MOVE".equals(a.kind)) return 0;
        if (!"SKILL".equals(a.kind)) return -100;
        UnitState actor = e.findUnit(a.actorUid);
        if (actor == null) return -100;
        SkillDef s = findSkill(actor, a.skillId);
        if (s == null) return -50;
        int ai = idxOf(e, actor);
        double score = 0;

        if (s.isAttack) {
            if (a.targetUids != null) {
                for (String uid : a.targetUids) {
                    UnitState t = e.findUnit(uid);
                    if (t == null || t.team == actor.team) continue;
                    score += expectedDamage(actor, t, s, ai, idxOf(e, t)) + controlValue(s, t);
                }
            }
            if (s.isAoe) score *= 0.9;
        } else {
            if (a.targetUids != null) {
                for (String uid : a.targetUids) {
                    UnitState t = e.findUnit(uid);
                    if (t == null || t.team != actor.team) continue;
                    if (s.healMax > 0 || s.healPct > 0 || s.selfHealMax > 0) {
                        double h = (s.healMin + s.healMax) * 0.5 + s.healPct * t.maxHp;
                        if (t == actor) h += (s.selfHealMin + s.selfHealMax) * 0.5;
                        score += Math.min(h, Math.max(0, t.maxHp - t.hp)) * 0.9;
                        if (t.atDeathsDoor) score += 20;
                    }
                    if (s.stressHeal > 0) score += Math.min(s.stressHeal, t.stress) * 0.5;
                }
            }
            if (s.guardRounds > 0 || s.guardMeRounds > 0) score += 12;
            if (s.riposteRounds > 0) score += 8;
            if (s.stealthRounds > 0) score += 6;
            if (s.aegisBlocks > 0) score += s.aegisBlocks * 7;
            if (s.isTransform) score += 8;
            if ((s.targetBuffs != null && s.targetBuffs.length > 0)
                    || (s.selfBuffs != null && s.selfBuffs.length > 0)
                    || (s.partyBuffs != null && s.partyBuffs.length > 0)) score += 6;
        }
        return score;
    }

    private static SkillDef findSkill(UnitState u, String id) {
        if (id == null) return null;
        if (u.equippedSkillDefs != null) {
            for (SkillDef s : u.equippedSkillDefs) {
                if (s != null && id.equals(s.id)) return s;
            }
        }
        return u.heroDef == null ? null : u.heroDef.getSkill(id);
    }

    private int idxOf(ArenaEngine e, UnitState u) {
        if (u == null) return -1;
        int t = u.team;
        List<UnitState> list = e.state.teams[t];
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == u) return t * 4 + i;
        }
        return t * 4 + Math.max(0, Math.min(3, u.rank));
    }

    private static double clamp(double x, double lo, double hi) {
        return x < lo ? lo : (x > hi ? hi : x);
    }
}
