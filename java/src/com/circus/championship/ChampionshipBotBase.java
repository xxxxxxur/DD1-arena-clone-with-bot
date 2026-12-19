package com.circus.championship;

import com.circus.bot.*;
import com.circus.championship.DraftState.DraftSnapshot;
import com.circus.engine.ArenaEngine;
import com.circus.engine.GameData;
import com.circus.engine.Models.*;

import java.util.*;

/**
 * Shared base class for all 6 Championship Bots.
 *
 * Combines:
 * 1. Two distinct BO3 Ban/Pick strategies:
 *    - {@link BpStrategy#COUNTER} (体系反制流): prioritizes high-impact meta cores, bans opponent's
 *      top P1 synergy partner, and builds aggressive mark / burst / bleed / shuffle counters.
 *    - {@link BpStrategy#DENIAL}  (稳健封锁流): prioritizes high-floor flexible anchors (guard / heal /
 *      control), bans global S-tier threats, and completes resilient anti-burst / sustain comps.
 * 2. Meta-informed 4-hero rank sorting & loadout builder (harvested from TeamConfigStore + GameData,
 *    always validated via {@link ArenaEngine#validateTeamConfig}).
 * 3. Unified 0.25s wall-clock combat budget (internal search budget set to 0.21s with step-budget
 *    disabled so the bot uses the full wall-clock allocation safely under the 250ms hard timeout).
 */
public abstract class ChampionshipBotBase extends AbstractBot implements ChampionshipBot {

    public enum BpStrategy {
        COUNTER("counter", "体系反制", "Counter-Synergy"),
        DENIAL("denial", "稳健封锁", "Control & Denial");

        public final String id;
        public final String nameZh;
        public final String nameEn;

        BpStrategy(String id, String nameZh, String nameEn) {
            this.id = id;
            this.nameZh = nameZh;
            this.nameEn = nameEn;
        }
    }

    public enum CombatTier {
        S("S", "随机博弈", "AdaptiveStochastic", "adaptive_stochastic"),
        A("A", "深度神经", "DeepSets", "deepsets_neural"),
        B_PLUS("B+", "经典搜索", "CircusSearch", "search");

        public final String code;
        public final String nameZh;
        public final String nameEn;
        public final String botAlias;

        CombatTier(String code, String nameZh, String nameEn, String botAlias) {
            this.code = code;
            this.nameZh = nameZh;
            this.nameEn = nameEn;
            this.botAlias = botAlias;
        }
    }

    /** Internal search budget (210ms) leaving 40ms headroom under the 250ms hard timeout. */
    private static final double INTERNAL_SEARCH_BUDGET_SEC = 0.21;

    // Base hero power & archetype metadata for smart BP reasoning
    private static final Map<String, Double> COUNTER_BASE_VALUE = Map.ofEntries(
            Map.entry("houndmaster", 96.0),
            Map.entry("bounty_hunter", 95.0),
            Map.entry("highwayman", 92.0),
            Map.entry("flagellant", 93.0),
            Map.entry("jester", 91.0),
            Map.entry("shieldbreaker", 90.0),
            Map.entry("crusader", 88.0),
            Map.entry("musketeer", 86.0),
            Map.entry("arbalest", 85.0),
            Map.entry("occultist", 84.0),
            Map.entry("man_at_arms", 83.0),
            Map.entry("grave_robber", 82.0),
            Map.entry("hellion", 81.0),
            Map.entry("abomination", 80.0),
            Map.entry("vestal", 79.0),
            Map.entry("plague_doctor", 78.0),
            Map.entry("leper", 75.0),
            Map.entry("antiquarian", 74.0)
    );

    private static final Map<String, Double> DENIAL_BASE_VALUE = Map.ofEntries(
            Map.entry("man_at_arms", 96.0),
            Map.entry("vestal", 95.0),
            Map.entry("crusader", 93.0),
            Map.entry("houndmaster", 92.0),
            Map.entry("occultist", 90.0),
            Map.entry("abomination", 89.0),
            Map.entry("flagellant", 88.0),
            Map.entry("antiquarian", 87.0),
            Map.entry("plague_doctor", 86.0),
            Map.entry("shieldbreaker", 85.0),
            Map.entry("bounty_hunter", 84.0),
            Map.entry("highwayman", 83.0),
            Map.entry("arbalest", 82.0),
            Map.entry("jester", 81.0),
            Map.entry("leper", 80.0),
            Map.entry("musketeer", 79.0),
            Map.entry("hellion", 78.0),
            Map.entry("grave_robber", 76.0)
    );

    // Pairwise synergy bonuses (symmetric)
    private static final Map<String, Map<String, Double>> SYNERGY = buildSynergyMatrix();
    // Counter matrix: COUNTER_MAP.get(myHero).get(enemyHero) = bonus for picking myHero vs enemyHero
    private static final Map<String, Map<String, Double>> COUNTER_MAP = buildCounterMatrix();

    // Preferred frontline->backline rank (1.0 = Rank 1 front, 4.0 = Rank 4 back)
    private static final Map<String, Double> PREFERRED_RANK = Map.ofEntries(
            Map.entry("leper", 1.0),
            Map.entry("hellion", 1.2),
            Map.entry("flagellant", 1.4),
            Map.entry("crusader", 1.6),
            Map.entry("man_at_arms", 1.7),
            Map.entry("shieldbreaker", 1.8),
            Map.entry("bounty_hunter", 2.1),
            Map.entry("abomination", 2.2),
            Map.entry("highwayman", 2.4),
            Map.entry("grave_robber", 2.7),
            Map.entry("jester", 3.0),
            Map.entry("houndmaster", 3.1),
            Map.entry("occultist", 3.2),
            Map.entry("plague_doctor", 3.5),
            Map.entry("vestal", 3.6),
            Map.entry("antiquarian", 3.7),
            Map.entry("arbalest", 3.85),
            Map.entry("musketeer", 3.9)
    );

    private static final Set<String> HEALERS = Set.of("vestal", "occultist", "flagellant", "crusader", "arbalest", "musketeer", "antiquarian");
    private static final Set<String> FRONTLINE = Set.of("leper", "hellion", "flagellant", "crusader", "man_at_arms", "shieldbreaker", "bounty_hunter", "abomination");
    private static final Set<String> BACKLINE = Set.of("vestal", "plague_doctor", "arbalest", "musketeer", "antiquarian", "houndmaster", "jester", "occultist");
    private static final Set<String> STRESS_HEALERS = Set.of("jester", "crusader", "houndmaster", "man_at_arms", "flagellant");

    private final String champId;
    private final CombatTier tier;
    private final BpStrategy strategy;
    private final String labelZh;
    private final String labelEn;
    private final Bot combatDelegate;
    private final SplittableRandom bpRng;

    protected ChampionshipBotBase(
            BotContext ctx,
            String champId,
            CombatTier tier,
            BpStrategy strategy,
            String labelZh,
            String labelEn
    ) {
        super(ctx != null ? ctx : new BotContext(champId, labelZh, null, null, Map.of(), null, CHAMPIONSHIP_BUDGET_SEC));
        this.champId = champId;
        this.tier = tier;
        this.strategy = strategy;
        this.labelZh = labelZh;
        this.labelEn = labelEn;
        long seed = (ctx != null && ctx.seed() != null) ? ctx.seed() : System.nanoTime();
        this.bpRng = new SplittableRandom(seed ^ champId.hashCode());
        this.combatDelegate = createCombatDelegate(tier, ctx);
        if (ctx == null || ctx.name() == null || ctx.name().isBlank()) {
            setName(labelZh);
        }
    }

    private static Bot createCombatDelegate(CombatTier tier, BotContext parentCtx) {
        Map<String, Object> opts = new LinkedHashMap<>();
        if (parentCtx != null && parentCtx.options() != null) {
            opts.putAll(parentCtx.options());
        }
        double reqTimeSec = CHAMPIONSHIP_BUDGET_SEC;
        Object tbObj = opts.get("time_budget");
        if (tbObj instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() > 0) {
            reqTimeSec = n.doubleValue();
        }
        double internalSearchSec = Math.max(0.05, reqTimeSec * 0.9);
        opts.put("time_budget", internalSearchSec);

        int stepBudget = 0;
        Object sbObj = opts.get("step_budget");
        if (sbObj instanceof Number n && n.intValue() > 0) {
            stepBudget = n.intValue();
        }

        BotContext delegateCtx = new BotContext(
                tier.botAlias,
                parentCtx != null ? parentCtx.name() : tier.nameEn,
                null,
                null,
                opts,
                parentCtx != null ? parentCtx.seed() : null,
                internalSearchSec
        );
        Bot delegate = switch (tier) {
            case S -> new AdaptiveStochasticBot(delegateCtx);
            case A -> new DeepSetsBot(delegateCtx);
            case B_PLUS -> new CircusSearchBot(delegateCtx);
        };
        // 0 = wall-clock budget mode; > 0 = deterministic step budget mode
        delegate.setStepBudget(stepBudget);
        return delegate;
    }

    @Override
    public void setStepBudget(int stepBudget) {
        combatDelegate.setStepBudget(stepBudget);
    }

    @Override public String getChampionshipId() { return champId; }
    @Override public String getTier() { return tier.code; }
    @Override public String getBpStrategy() { return strategy.id; }
    @Override public String getLabelZh() { return labelZh; }
    @Override public String getLabelEn() { return labelEn; }
    @Override public boolean requiresUnitObservations() { return combatDelegate.requiresUnitObservations(); }

    @Override
    public void onMatchStart(int teamId, long seed) {
        combatDelegate.onMatchStart(teamId, seed);
    }

    @Override
    public void onMatchEnd(Integer winner, String reason) {
        combatDelegate.onMatchEnd(winner, reason);
    }

    @Override
    public Action chooseAction(Observation obs, ArenaEngine engine) {
        return combatDelegate.chooseAction(obs, engine);
    }

    @Override
    public Map<String, Object> getLastSearchStats() {
        Map<String, Object> base = combatDelegate.getLastSearchStats();
        Map<String, Object> out = base != null ? new LinkedHashMap<>(base) : new LinkedHashMap<>();
        out.put("bot_name", getName());
        out.put("bot_class", getClass().getSimpleName());
        out.put("championship_tier", tier.code);
        out.put("bp_strategy", strategy.nameZh);
        out.put("budget_ms", CHAMPIONSHIP_TIMEOUT_MS);
        return out;
    }

    @Override
    public void close() {
        combatDelegate.close();
    }

    @Override
    public List<String> chooseDraftAction(DraftSnapshot snap, int seat, long seed) {
        SplittableRandom rng = new SplittableRandom(seed ^ ((long) seat * 31337L) ^ champId.hashCode());
        List<String> legal = snap.legalHeroes();
        if (legal.isEmpty()) return List.of();

        return switch (snap.step()) {
            case P1 -> List.of(pickBestHero(snap, legal, List.of(), rng));
            case B1 -> List.of(pickBestBan(snap, legal, rng));
            case P2 -> List.of(pickBestHero(snap, legal, snap.myPicks(), rng));
            case P3 -> pickBestPair(snap, legal, rng);
            default -> List.of();
        };
    }

    private String pickBestHero(DraftSnapshot snap, List<String> legal, List<String> currentMyPicks, SplittableRandom rng) {
        String best = legal.get(0);
        double bestScore = Double.NEGATIVE_INFINITY;
        for (String h : legal) {
            double sc = scorePick(h, snap, currentMyPicks) + rng.nextDouble() * 3.5;
            if (sc > bestScore) {
                bestScore = sc;
                best = h;
            }
        }
        return best;
    }

    private List<String> pickBestPair(DraftSnapshot snap, List<String> legal, SplittableRandom rng) {
        if (legal.size() <= 2) return List.copyOf(legal);
        String bestA = legal.get(0);
        String bestB = legal.get(1);
        double bestScore = Double.NEGATIVE_INFINITY;

        for (int i = 0; i < legal.size(); i++) {
            String a = legal.get(i);
            List<String> withA = new ArrayList<>(snap.myPicks());
            withA.add(a);
            double scA = scorePick(a, snap, snap.myPicks());
            for (int j = i + 1; j < legal.size(); j++) {
                String b = legal.get(j);
                double scB = scorePick(b, snap, withA);
                List<String> full4 = new ArrayList<>(withA);
                full4.add(b);
                double compBonus = scoreCompleteComposition(full4, snap.enemyPicks());
                double total = scA + scB + compBonus + rng.nextDouble() * 3.0;
                if (total > bestScore) {
                    bestScore = total;
                    bestA = a;
                    bestB = b;
                }
            }
        }
        return List.of(bestA, bestB);
    }

    private String pickBestBan(DraftSnapshot snap, List<String> legal, SplittableRandom rng) {
        String best = legal.get(0);
        double bestScore = Double.NEGATIVE_INFINITY;

        for (String h : legal) {
            double sc = 0.0;
            // Base threat
            double baseThreat = Math.max(
                    COUNTER_BASE_VALUE.getOrDefault(h, 80.0),
                    DENIAL_BASE_VALUE.getOrDefault(h, 80.0)
            );
            sc += baseThreat * (strategy == BpStrategy.DENIAL ? 1.15 : 0.85);

            // Deny synergy with opponent's P1 pick
            for (String ep : snap.enemyPicks()) {
                sc += synergy(h, ep) * (strategy == BpStrategy.COUNTER ? 1.8 : 1.25);
            }

            // Deny counters to our own P1 pick
            for (String mp : snap.myPicks()) {
                sc += counterBonus(h, mp) * (strategy == BpStrategy.COUNTER ? 1.4 : 1.15);
            }

            // Don't waste ban on a hero that opponent already self-locked from Game 1/2!
            if (snap.enemySelfLocks().contains(h)) {
                sc -= 60.0;
            }
            // Slight penalty if we ourselves strongly wanted this hero (since B1 is global)
            for (String mp : snap.myPicks()) {
                sc -= synergy(h, mp) * 0.45;
            }

            sc += rng.nextDouble() * 3.0;
            if (sc > bestScore) {
                bestScore = sc;
                best = h;
            }
        }
        return best;
    }

    private double scorePick(String hero, DraftSnapshot snap, List<String> myCurrentPicks) {
        Map<String, Double> baseMap = (strategy == BpStrategy.COUNTER) ? COUNTER_BASE_VALUE : DENIAL_BASE_VALUE;
        double sc = baseMap.getOrDefault(hero, 80.0);

        // Synergy with our already-picked heroes
        for (String ally : myCurrentPicks) {
            sc += synergy(hero, ally) * (strategy == BpStrategy.COUNTER ? 1.35 : 1.10);
        }

        // Countering opponent's revealed picks
        for (String enemy : snap.enemyPicks()) {
            sc += counterBonus(hero, enemy) * (strategy == BpStrategy.COUNTER ? 1.45 : 1.15);
            // Avoid picking into a hard counter
            sc -= counterBonus(enemy, hero) * 0.65;
        }

        // BO3 Fearless pool conservation: in Game 1 P1/P2, slightly diversify if Denial strategy
        if (snap.seriesGame() == 1 && (snap.step() == DraftState.Step.P1 || snap.step() == DraftState.Step.P2)) {
            if (strategy == BpStrategy.DENIAL && ("man_at_arms".equals(hero) || "vestal".equals(hero))) {
                sc += 4.0; // Anchor early to lock down Game 1
            }
        }

        // Positional balance check as team grows
        int frontCount = 0;
        int backCount = 0;
        for (String ally : myCurrentPicks) {
            if (FRONTLINE.contains(ally)) frontCount++;
            if (BACKLINE.contains(ally)) backCount++;
        }
        if (frontCount >= 2 && FRONTLINE.contains(hero) && !BACKLINE.contains(hero)) sc -= 12.0;
        if (backCount >= 2 && BACKLINE.contains(hero) && !FRONTLINE.contains(hero)) sc -= 12.0;

        return sc;
    }

    private double scoreCompleteComposition(List<String> full4, List<String> enemyPicks) {
        double sc = 0.0;
        int front = 0, back = 0, healers = 0, stressHealers = 0;
        for (String h : full4) {
            if (FRONTLINE.contains(h)) front++;
            if (BACKLINE.contains(h)) back++;
            if (HEALERS.contains(h)) healers++;
            if (STRESS_HEALERS.contains(h)) stressHealers++;
        }
        // Good rank distribution
        if (front >= 1 && front <= 3) sc += 14.0;
        else sc -= 22.0;
        if (back >= 1 && back <= 3) sc += 14.0;
        else sc -= 22.0;

        // Sustain bonus (heavier for Denial strategy)
        if (healers >= 1) sc += (strategy == BpStrategy.DENIAL ? 22.0 : 12.0);
        else sc -= (strategy == BpStrategy.DENIAL ? 18.0 : 6.0);

        // Stress resilience if opponent looks stress-heavy
        boolean enemyStress = enemyPicks.stream().anyMatch(e ->
                e.equals("houndmaster") || e.equals("jester") || e.equals("abomination")
                        || e.equals("man_at_arms") || e.equals("flagellant") || e.equals("occultist"));
        if (enemyStress && stressHealers >= 1) {
            sc += (strategy == BpStrategy.DENIAL ? 16.0 : 10.0);
        }

        // Total pairwise synergy across all 4 heroes
        for (int i = 0; i < full4.size(); i++) {
            for (int j = i + 1; j < full4.size(); j++) {
                sc += synergy(full4.get(i), full4.get(j)) * 0.5;
            }
        }
        return sc;
    }

    @Override
    public TeamConfig buildLoadout(List<String> pickedHeroes, DraftSnapshot snapshot, int seat, long seed) {
        GameData gd = GameData.get();
        List<String> ordered = new ArrayList<>(pickedHeroes);
        // Sort into optimal combat ranks: Rank 1 (front) -> Rank 4 (back)
        ordered.sort(Comparator.comparingDouble(h -> PREFERRED_RANK.getOrDefault(h, 2.5)));

        // Harvest proven meta builds from TeamConfigStore
        Map<String, HeroLoadout> metaTemplates = harvestMetaHeroTemplates();
        String[] variants = {"A", "B", "C", "D"};
        List<HeroLoadout> loadouts = new ArrayList<>(4);

        for (int rankIdx = 0; rankIdx < ordered.size(); rankIdx++) {
            String hid = ordered.get(rankIdx);
            HeroDef def = gd.heroes.get(hid);
            if (def == null) continue;

            HeroLoadout template = metaTemplates.get(hid);
            List<String> skills = pickSkillsForHero(def, template, rankIdx + 1);
            List<String> trinkets = pickTrinketsForHero(gd, hid, template);
            String variant = variants[(rankIdx + seat) % variants.length];
            loadouts.add(new HeroLoadout(hid, skills, trinkets, variant, ""));
        }

        TeamConfig cfg = new TeamConfig(getName() + " G" + snapshot.seriesGame(), loadouts);
        String err = ArenaEngine.validateTeamConfig(cfg);
        if (err != null) {
            // Safe fallback using GameData default skills + empty trinkets
            List<HeroLoadout> safe = new ArrayList<>(4);
            for (int i = 0; i < ordered.size(); i++) {
                String hid = ordered.get(i);
                HeroDef def = gd.heroes.get(hid);
                List<String> sk = "abomination".equals(hid)
                        ? Arrays.stream(def.skills).map(s -> s.id).toList()
                        : Arrays.asList(def.defaultSkills);
                safe.add(new HeroLoadout(hid, sk, List.of(), variants[i % 4], ""));
            }
            cfg = new TeamConfig(getName() + " G" + snapshot.seriesGame(), safe);
        }
        return cfg;
    }

    private static List<String> pickSkillsForHero(HeroDef def, HeroLoadout template, int rank1Based) {
        if ("abomination".equals(def.id)) {
            List<String> all = new ArrayList<>(def.skills.length);
            for (SkillDef s : def.skills) all.add(s.id);
            return all;
        }
        Set<String> validIds = new HashSet<>();
        for (SkillDef s : def.skills) validIds.add(s.id);

        if (template != null && template.skills != null && template.skills.size() == 4) {
            boolean allValid = true;
            for (String sid : template.skills) {
                if (!validIds.contains(sid)) { allValid = false; break; }
            }
            if (allValid) return new ArrayList<>(template.skills);
        }

        // Rank-aware fallback: prioritize skills launchable from assigned rank
        List<SkillDef> sorted = new ArrayList<>(Arrays.asList(def.skills));
        sorted.sort((a, b) -> {
            boolean aOk = containsRank(a.launchRanks, rank1Based);
            boolean bOk = containsRank(b.launchRanks, rank1Based);
            if (aOk != bOk) return aOk ? -1 : 1;
            return 0;
        });
        List<String> out = new ArrayList<>(4);
        for (int i = 0; i < Math.min(4, sorted.size()); i++) out.add(sorted.get(i).id);
        return out;
    }

    private static boolean containsRank(int[] ranks, int target) {
        if (ranks == null) return false;
        for (int r : ranks) if (r == target) return true;
        return false;
    }

    private static List<String> pickTrinketsForHero(GameData gd, String hid, HeroLoadout template) {
        List<String> chosen = new ArrayList<>(2);
        if (template != null && template.trinkets != null) {
            for (String tid : template.trinkets) {
                TrinketDef td = gd.trinkets.get(tid);
                if (td != null && (td.heroClass == null || td.heroClass.isEmpty() || td.heroClass.equals(hid))) {
                    if (!chosen.contains(tid)) chosen.add(tid);
                }
                if (chosen.size() == 2) return chosen;
            }
        }
        // Fallback: pick class trinket first, then strong universal trinkets
        for (TrinketDef td : gd.trinkets.values()) {
            if (hid.equals(td.heroClass) && !chosen.contains(td.id)) {
                chosen.add(td.id);
                if (chosen.size() == 2) return chosen;
            }
        }
        for (String uni : List.of("monkey_paw", "the_finisher", "brass_knuckles", "eagle_eye_talisman")) {
            if (gd.trinkets.containsKey(uni) && !chosen.contains(uni)) {
                chosen.add(uni);
                if (chosen.size() == 2) return chosen;
            }
        }
        return chosen;
    }

    private static volatile Map<String, HeroLoadout> CACHED_META_TEMPLATES;

    private static Map<String, HeroLoadout> harvestMetaHeroTemplates() {
        Map<String, HeroLoadout> cached = CACHED_META_TEMPLATES;
        if (cached != null) return cached;

        Map<String, HeroLoadout> map = new HashMap<>();
        for (TeamConfigStore.TeamEntry entry : TeamConfigStore.list()) {
            if (entry.team() == null || entry.team().heroes == null) continue;
            for (HeroLoadout hl : entry.team().heroes) {
                map.putIfAbsent(hl.heroId, hl);
            }
        }
        for (PresetDef p : GameData.get().getPresets()) {
            if (p.team == null || p.team.heroes == null) continue;
            for (HeroLoadout hl : p.team.heroes) {
                map.putIfAbsent(hl.heroId, hl);
            }
        }
        CACHED_META_TEMPLATES = map;
        return map;
    }

    private static double synergy(String a, String b) {
        if (a.equals(b)) return 0.0;
        Map<String, Double> m = SYNERGY.get(a);
        return m != null ? m.getOrDefault(b, 0.0) : 0.0;
    }

    private static double counterBonus(String attacker, String target) {
        Map<String, Double> m = COUNTER_MAP.get(attacker);
        return m != null ? m.getOrDefault(target, 0.0) : 0.0;
    }

    private static void addSym(Map<String, Map<String, Double>> m, String a, String b, double val) {
        m.computeIfAbsent(a, k -> new HashMap<>()).put(b, val);
        m.computeIfAbsent(b, k -> new HashMap<>()).put(a, val);
    }

    private static Map<String, Map<String, Double>> buildSynergyMatrix() {
        Map<String, Map<String, Double>> m = new HashMap<>();
        // Mark core
        addSym(m, "bounty_hunter", "houndmaster", 20.0);
        addSym(m, "bounty_hunter", "musketeer", 18.0);
        addSym(m, "bounty_hunter", "arbalest", 18.0);
        addSym(m, "bounty_hunter", "occultist", 16.0);
        addSym(m, "bounty_hunter", "shieldbreaker", 14.0);
        addSym(m, "houndmaster", "musketeer", 15.0);
        addSym(m, "houndmaster", "arbalest", 15.0);
        addSym(m, "occultist", "arbalest", 14.0);
        addSym(m, "occultist", "musketeer", 14.0);
        // Bleed / DoT
        addSym(m, "flagellant", "houndmaster", 18.0);
        addSym(m, "flagellant", "jester", 17.0);
        addSym(m, "flagellant", "hellion", 12.0);
        addSym(m, "plague_doctor", "abomination", 15.0);
        addSym(m, "plague_doctor", "shieldbreaker", 14.0);
        addSym(m, "plague_doctor", "antiquarian", 13.0);
        addSym(m, "grave_robber", "plague_doctor", 15.0);
        // Dance / Direct Kill / Finale
        addSym(m, "jester", "highwayman", 16.0);
        addSym(m, "jester", "crusader", 14.0);
        addSym(m, "crusader", "highwayman", 15.0);
        addSym(m, "grave_robber", "crusader", 14.0);
        addSym(m, "shieldbreaker", "highwayman", 14.0);
        // Fortress / Guard / Riposte / Stress
        addSym(m, "man_at_arms", "vestal", 18.0);
        addSym(m, "man_at_arms", "houndmaster", 16.0);
        addSym(m, "man_at_arms", "crusader", 15.0);
        addSym(m, "man_at_arms", "antiquarian", 14.0);
        addSym(m, "man_at_arms", "highwayman", 15.0);
        addSym(m, "antiquarian", "leper", 16.0);
        addSym(m, "antiquarian", "highwayman", 15.0);
        addSym(m, "vestal", "crusader", 14.0);
        addSym(m, "vestal", "leper", 13.0);
        addSym(m, "abomination", "houndmaster", 16.0);
        addSym(m, "abomination", "jester", 15.0);
        return m;
    }

    private static Map<String, Map<String, Double>> buildCounterMatrix() {
        Map<String, Map<String, Double>> m = new HashMap<>();
        // Shieldbreaker breaks guard & pierces prot
        m.put("shieldbreaker", Map.of("man_at_arms", 18.0, "leper", 16.0, "crusader", 14.0, "antiquarian", 14.0));
        // Bounty Hunter disrupts tanks & pulls backline
        m.put("bounty_hunter", Map.of("man_at_arms", 14.0, "vestal", 16.0, "leper", 15.0, "arbalest", 14.0));
        // Occultist pulls backline & debuffs damage
        m.put("occultist", Map.of("arbalest", 15.0, "musketeer", 15.0, "vestal", 14.0, "leper", 13.0));
        // Arbalest / Musketeer clear stealth & mark
        m.put("arbalest", Map.of("grave_robber", 14.0, "highwayman", 12.0, "bounty_hunter", 13.0));
        m.put("musketeer", Map.of("grave_robber", 14.0, "highwayman", 12.0, "bounty_hunter", 13.0));
        // Highwayman riposte punishes AoE
        m.put("highwayman", Map.of("houndmaster", 14.0, "flagellant", 13.0, "abomination", 13.0, "jester", 12.0));
        // Man-at-Arms guards against burst & mark
        m.put("man_at_arms", Map.of("bounty_hunter", 14.0, "jester", 15.0, "highwayman", 13.0, "arbalest", 13.0));
        // Plague Doctor cures bleed/blight & stuns backline
        m.put("plague_doctor", Map.of("flagellant", 16.0, "vestal", 14.0, "arbalest", 14.0, "musketeer", 14.0));
        // Crusader stress-heals & stuns frontline
        m.put("crusader", Map.of("houndmaster", 12.0, "abomination", 13.0, "jester", 12.0));
        // Jester stress-heals & bypasses guard with Finale
        m.put("jester", Map.of("vestal", 14.0, "man_at_arms", 12.0, "antiquarian", 13.0));
        return m;
    }
}
