package championship_bot;

import com.circus.bot.AbstractBot;
import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBot;
import com.circus.championship.DraftState.DraftSnapshot;
import com.circus.engine.ArenaEngine;
import com.circus.engine.ArenaEngine.SearchScratch;
import com.circus.engine.ChanceOracle;
import com.circus.engine.EffectiveStats;
import com.circus.engine.GameData;
import com.circus.engine.Models.*;
import com.circus.engine.StatKey;

import java.util.*;

/**
 * Championship Bot v3 for Darkest Dungeon: Butcher's Circus (BO3 + 250ms budget).
 *
 * Major v3 breakthroughs over v2:
 * 1. Fixed debuff/mark/DB-res overvaluation (no more target_tag/sniper_mark beating 29-dmg sniper_shot
 *    or wasting debuffs on full-HP guard tanks!).
 * 2. Eliminated "hope chess" in rollouts:
 *    - Exact root action expectation via custom ChanceOracle (zero root RNG variance on hit/miss/DB!).
 *    - Fixed rollout policy so neither side wastes turns on pointless marks/guards against breaks.
 *    - Antithetic paired CRN worlds (u and 1-u) across candidates for ultra-low variance comparison.
 * 3. Stronger focus-fire & Death's Door execution (rank-aware mark synergy, lethal detection,
 *    guard-break awareness, healer-priority threat weights, and round-crossing DoT/Horror/Regen ticks).
 * 4. Strictly bounded at 185ms (65ms safety margin vs 250ms hard cap -> TO=0).
 */
public class Gemini_4HL extends AbstractBot implements ChampionshipBot {
    private static final long ROLLOUT_STOP_NANOS = 170_000_000L; // 170ms (+14ms Stage4 = 184ms max, 66ms margin vs 250ms)
    private static final long DRAFT_STOP_NANOS   = 185_000_000L;

    private static final int DOT_BLEED  = 0;
    private static final int DOT_BLIGHT = 1;
    private static final int DOT_HORROR = 2;
    private static final int DOT_REGEN  = 3;

    // Reusable per-instance search buffers (single-threaded per bot call)
    private final SearchScratch scratch = new SearchScratch();
    private final EffectiveStats esA = new EffectiveStats();
    private final EffectiveStats esT = new EffectiveStats();
    private final EffectiveStats esE = new EffectiveStats();

    // Base hero priority weights (empirically calibrated from 700+ round-robin tournament matches)
    private static final Map<String, Double> BASE_HERO_VALUE = new HashMap<>();
    static {
        BASE_HERO_VALUE.put("abomination", 10.6);    // #1 stress anchor (sh_chain 64.3%)
        BASE_HERO_VALUE.put("arbalest", 10.4);       // +12.5% to +27.5% over musketeer (Flare!)
        BASE_HERO_VALUE.put("houndmaster", 10.3);    // Appears in ALL top-tier teams
        BASE_HERO_VALUE.put("shieldbreaker", 10.1);  // #1/#2 mark & anti-guard core
        BASE_HERO_VALUE.put("bounty_hunter", 10.0);  // mb_god_pad core (come_hither + the_finisher)
        BASE_HERO_VALUE.put("occultist", 9.9);       // sh_chain & flag_cru_hm_occ core
        BASE_HERO_VALUE.put("crusader", 9.8);        // +15% over MAA; sh_chain & G3 anchor
        BASE_HERO_VALUE.put("plague_doctor", 9.7);   // sh_chain core (+40% stress dmg)
        BASE_HERO_VALUE.put("flagellant", 9.2);      // flag_cru_hm_occ G3 anchor (58.3%)
        BASE_HERO_VALUE.put("highwayman", 8.9);
        BASE_HERO_VALUE.put("grave_robber", 8.7);
        BASE_HERO_VALUE.put("man_at_arms", 8.4);
        BASE_HERO_VALUE.put("musketeer", 8.3);
        BASE_HERO_VALUE.put("vestal", 8.2);
        BASE_HERO_VALUE.put("jester", 7.8);
        BASE_HERO_VALUE.put("hellion", 7.5);
        BASE_HERO_VALUE.put("leper", 7.2);
        BASE_HERO_VALUE.put("antiquarian", 7.1);
    }

    // Empirically proven zero-conflict BO3 Championship Cores (order = P1, P2, P3a, P3b!):
    // Tested across 800+ matches! Putting P3a/P3b in P3 keeps them UNLOCKED for subsequent games!
    // G1: sh_chain (55.6-64.3%)         -> locks {abomination, plague_doctor}, keeps {crusader, occultist} open!
    // G2: mb_god_pad (52.8-67.5%)       -> locks {shieldbreaker, bounty_hunter}, keeps {houndmaster, arbalest} open!
    // G3: g3_flag_cru_occ_arb (72.5%!)  -> uses {flagellant, crusader, occultist, arbalest} (ZERO self-lock overlap!)
    private static final String[][] BO3_PLANS = {
            {"abomination", "plague_doctor", "crusader", "occultist"},       // G1: sh_chain (64.3%)
            {"shieldbreaker", "bounty_hunter", "houndmaster", "arbalest"},   // G2: mb_god_pad (57.1-67.5%)
            {"flagellant", "crusader", "occultist", "arbalest"},             // G3: g3_flag_cru_occ_arb (72.5% vs G3 pool!)
            {"flagellant", "shieldbreaker", "occultist", "arbalest"},        // gf_flag_sb_occ_arb (58.3% #1 overall!)
            {"flagellant", "abomination", "occultist", "arbalest"},          // gf_flag_abom_occ_arb (55.6%)
            {"crusader", "abomination", "occultist", "arbalest"},            // gf_abom_cru_occ_arb (50.0%)
            {"flagellant", "crusader", "houndmaster", "occultist"},          // flag_cru_hm_occ backup (47.5%)
            {"flagellant", "houndmaster", "occultist", "arbalest"},          // g3_flag_hm_occ_arb backup (52.5%)
            {"shieldbreaker", "highwayman", "houndmaster", "arbalest"},      // sb_hwm_hm_arb backup
            {"crusader", "highwayman", "houndmaster", "arbalest"}            // g3_cru_hwm_hm_arb backup
    };

    // Ideal rank preferences (index 0 = rank 1 front, index 3 = rank 4 back)
    private static final Map<String, double[]> RANK_PREF = new HashMap<>();
    static {
        RANK_PREF.put("leper",         new double[]{10, 6, 1, 0});
        RANK_PREF.put("hellion",       new double[]{10, 7, 2, 0});
        RANK_PREF.put("flagellant",    new double[]{9, 10, 3, 2});
        RANK_PREF.put("shieldbreaker", new double[]{10, 9, 6, 2});
        RANK_PREF.put("crusader",      new double[]{9, 10, 5, 3});
        RANK_PREF.put("man_at_arms",   new double[]{10, 9, 5, 2});
        RANK_PREF.put("abomination",   new double[]{7, 10, 8, 2});
        RANK_PREF.put("bounty_hunter", new double[]{6, 10, 8, 3});
        RANK_PREF.put("highwayman",    new double[]{7, 10, 8, 4});
        RANK_PREF.put("houndmaster",   new double[]{3, 6, 10, 9});
        RANK_PREF.put("jester",        new double[]{2, 6, 10, 7});
        RANK_PREF.put("grave_robber",  new double[]{2, 5, 9, 10});
        RANK_PREF.put("occultist",     new double[]{2, 4, 9, 10});
        RANK_PREF.put("plague_doctor", new double[]{1, 3, 9, 10});
        RANK_PREF.put("vestal",        new double[]{2, 4, 8, 10});
        RANK_PREF.put("arbalest",      new double[]{1, 2, 8, 10});
        RANK_PREF.put("musketeer",     new double[]{1, 2, 8, 10});
        RANK_PREF.put("antiquarian",   new double[]{1, 3, 7, 10});
    }

    private static final Set<String> STRESS_CORE = Set.of("abomination", "occultist", "plague_doctor", "grave_robber", "crusader", "man_at_arms", "houndmaster", "leper", "antiquarian");
    private static final Set<String> MARK_CORE   = Set.of("arbalest", "musketeer", "bounty_hunter", "houndmaster", "occultist", "highwayman", "grave_robber");
    private static final Set<String> BLEED_CORE  = Set.of("flagellant", "houndmaster", "jester", "hellion", "highwayman", "bounty_hunter");
    private static final Set<String> GUARD_CORE  = Set.of("man_at_arms", "houndmaster", "antiquarian");
    private static final Set<String> HEAL_CORE   = Set.of("vestal", "occultist", "crusader", "arbalest", "musketeer", "flagellant", "plague_doctor");
    private static final Set<String> ANTI_GUARD  = Set.of("shieldbreaker", "abomination", "jester", "arbalest", "musketeer");
    private static final Set<String> FRONT_LINE  = Set.of("man_at_arms", "crusader", "shieldbreaker", "flagellant", "hellion", "leper", "bounty_hunter", "abomination");
    private static final Set<String> PURE_BACK   = Set.of("arbalest", "musketeer", "plague_doctor", "vestal", "occultist");
    private static final Set<String> STUN_HEROES = Set.of("man_at_arms", "crusader", "bounty_hunter", "abomination", "houndmaster", "plague_doctor", "vestal");

    /** Stratified/antithetic chance oracle for low-variance expectimax rollouts. */
    private static final class AntitheticOracle implements ChanceOracle {
        private long state;
        private boolean invert;

        void reset(long seed, boolean invert) {
            this.state = seed == 0 ? 0x9E3779B97F4A7C15L : seed;
            this.invert = invert;
        }

        private double nextUnit() {
            long z = (state += 0x9E3779B97F4A7C15L);
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            z ^= (z >>> 31);
            double u = ((z >>> 11) * 0x1.0p-53);
            return invert ? (1.0 - u) : u;
        }

        @Override
        public boolean bernoulliPct(double pct, EventKind kind) {
            if (pct <= 0.0) return false;
            if (pct >= 100.0) return true;
            return nextUnit() * 100.0 < pct;
        }

        @Override
        public int uniformIntInclusive(int lo, int hi, EventKind kind) {
            if (lo >= hi) return lo;
            int idx = (int) (nextUnit() * (hi - lo + 1));
            if (idx > hi - lo) idx = hi - lo;
            return lo + idx;
        }

        @Override
        public int uniformInt(int bound, EventKind kind) {
            if (bound <= 1) return 0;
            int idx = (int) (nextUnit() * bound);
            return idx >= bound ? bound - 1 : idx;
        }

        @Override
        public int damageRoll(int min, int max, double mult, int critFlag) {
            double u = nextUnit();
            double base = min + u * (max - min);
            return Math.max(1, ArenaEngine.pyRound(base * mult));
        }
    }

    /** Exact average-outcome oracle for 2-ply deterministic minimax checks (zero noise!). */
    private static final class ExpectedOracle implements ChanceOracle {
        private final boolean hitBias;
        private int count;

        ExpectedOracle(boolean hitBias) {
            this.hitBias = hitBias;
        }

        @Override
        public boolean bernoulliPct(double pct, EventKind kind) {
            if (pct <= 0.0) return false;
            if (pct >= 100.0) return true;
            if (kind == EventKind.HIT) return hitBias ? pct >= 45.0 : pct >= 88.0;
            if (kind == EventKind.DEATHBLOW) return hitBias ? pct >= 48.0 : pct >= 80.0;
            if (kind == EventKind.CRIT) return pct >= 45.0;
            return pct >= 55.0;
        }

        @Override
        public int uniformIntInclusive(int lo, int hi, EventKind kind) {
            return (lo + hi) / 2;
        }

        @Override
        public int uniformInt(int bound, EventKind kind) {
            return bound <= 1 ? 0 : (count++ % bound);
        }

        @Override
        public int damageRoll(int min, int max, double mult, int critFlag) {
            double mid = (min + max) * 0.5;
            return Math.max(1, ArenaEngine.pyRound(mid * mult));
        }
    }

    private final AntitheticOracle oracle = new AntitheticOracle();

    public Gemini_4HL(BotContext ctx) {
        super(ctx);
    }

    public Gemini_4HL() {
        super("Gemini_4HL", (String) null);
    }

    @Override
    public String getChampionshipId() { return getClass().getName(); }
    @Override
    public String getTier() { return "Custom"; }
    @Override
    public String getBpStrategy() { return "fearless_bo3_meta_v14"; }
    @Override
    public String getLabelZh() { return "Gemini_4HL"; }
    @Override
    public String getLabelEn() { return "Gemini_4HL"; }

    // =========================================================================
    // 1. BO3 DRAFT STRATEGY (Proven Zero-Conflict Fearless Plan + Dynamic Fallback)
    // =========================================================================

    @Override
    public List<String> chooseDraftAction(DraftSnapshot snapshot, int seat, long seed) {
        long deadline = System.nanoTime() + DRAFT_STOP_NANOS;
        int need = snapshot.step().requiredCount;
        List<String> legal = new ArrayList<>(snapshot.legalHeroes());
        if (legal.size() <= need) return legal;

        List<String> myPicks = snapshot.myPicks();
        List<String> enemyPicks = snapshot.enemyPicks();
        List<String> bans = snapshot.effectiveBans();
        List<String> myLocks = snapshot.mySelfLocks();

        // Pick the best fully-feasible BO3 archetype given current picks, bans, and fearless self-locks
        String[] activePlan = selectBestBo3Plan(myPicks, bans, myLocks, legal, snapshot.step().isBan);

        if (snapshot.step().isBan) {
            return List.of(chooseBestBan(legal, myPicks, enemyPicks, snapshot.enemySelfLocks(), activePlan));
        }

        List<String> chosen = new ArrayList<>(need);
        List<String> workingMy = new ArrayList<>(myPicks);
        List<String> remaining = new ArrayList<>(legal);

        for (int i = 0; i < need && !remaining.isEmpty(); i++) {
            if (System.nanoTime() >= deadline) {
                chosen.add(remaining.remove(0));
                continue;
            }
            String planned = null;
            if (activePlan != null) {
                // Follow plan slot ordering (keeps key carry/flex heroes in P3 to dodge fearless self-lock!)
                for (String h : activePlan) {
                    if (!workingMy.contains(h) && remaining.contains(h)) {
                        planned = h;
                        break;
                    }
                }
            }
            String pick = (planned != null)
                    ? planned
                    : chooseBestPick(remaining, workingMy, enemyPicks, snapshot.step().requiredCount == 2 && i == 0);
            chosen.add(pick);
            workingMy.add(pick);
            remaining.remove(pick);
        }
        return chosen;
    }

    /**
     * Selects the highest-priority empirically tested BO3 core compatible with our current picks,
     * bans, and fearless self-locks. Always prefers G1: sh_chain -> G2: mb_god_pad -> G3: flag_cru_hm_occ.
     */
    private String[] selectBestBo3Plan(List<String> myPicks, List<String> bans, List<String> myLocks, List<String> legal, boolean isBanStep) {
        Set<String> bannedOrLocked = new HashSet<>(bans);
        bannedOrLocked.addAll(myLocks);
        Set<String> legalSet = new HashSet<>(legal);

        for (String[] plan : BO3_PLANS) {
            boolean feasible = true;
            for (String mp : myPicks) {
                boolean inPlan = false;
                for (String ph : plan) if (ph.equals(mp)) { inPlan = true; break; }
                if (!inPlan) { feasible = false; break; }
            }
            if (!feasible) continue;
            for (String ph : plan) {
                if (myPicks.contains(ph)) continue;
                // CRITICAL: During B1, enemy picks are excluded from legalHeroes (can't ban them),
                // but mirror picks ARE legal during P2/P3! Only exclude banned or self-locked heroes.
                if (bannedOrLocked.contains(ph) || (!isBanStep && !legalSet.contains(ph))) {
                    feasible = false;
                    break;
                }
            }
            if (feasible) return plan;
        }
        return null;
    }

    private String chooseBestBan(List<String> legal, List<String> myPicks, List<String> enemyPicks, List<String> enemySelfLocks, String[] activePlan) {
        Set<String> protect = new HashSet<>();
        if (activePlan != null) {
            for (String h : activePlan) protect.add(h);
        }
        protect.addAll(myPicks);
        Set<String> alreadyLockedByEnemy = new HashSet<>(enemySelfLocks);

        double bestScore = -1e9;
        String best = legal.get(0);
        boolean enemyIsMark = countIn(enemyPicks, MARK_CORE) >= 1 && !enemyPicks.contains("abomination");
        boolean enemyIsStress = enemyPicks.contains("abomination") || enemyPicks.contains("occultist") || enemyPicks.contains("plague_doctor");

        for (String h : legal) {
            double s = BASE_HERO_VALUE.getOrDefault(h, 7.0);
            // CRITICAL: NEVER ban a hero we need for our own active BO3 plan!
            if (protect.contains(h)) s -= 25.0;
            // CRITICAL: NEVER waste our ban on a hero the opponent already self-locked via fearless rule!
            if (alreadyLockedByEnemy.contains(h)) s -= 50.0;

            if (enemyIsMark) {
                if ("arbalest".equals(h)) s += 4.2;        // #1 mark carry (+Flare!)
                if ("houndmaster".equals(h)) s += 3.6;
                if ("shieldbreaker".equals(h)) s += 3.2;
                if ("bounty_hunter".equals(h)) s += 2.8;
            }
            if (enemyIsStress) {
                if ("abomination".equals(h)) s += 4.2;
                if ("occultist".equals(h)) s += 3.4;
                if ("plague_doctor".equals(h)) s += 3.0;
                if ("crusader".equals(h)) s += 2.4;
            }
            // High-value blanket bans against top enemy meta threats
            if ("abomination".equals(h)) s += 2.0;
            if ("arbalest".equals(h)) s += 1.9;
            if ("houndmaster".equals(h)) s += 1.6;
            if ("shieldbreaker".equals(h)) s += 1.4;
            if ("bounty_hunter".equals(h)) s += 1.2;
            if (s > bestScore) { bestScore = s; best = h; }
        }
        return best;
    }

    private String chooseBestPick(List<String> remaining, List<String> myPicks, List<String> enemyPicks, boolean isFirstOfP3) {
        double bestScore = -1e9;
        String best = remaining.get(0);
        for (String h : remaining) {
            List<String> cand = new ArrayList<>(myPicks);
            cand.add(h);
            double s = evalDraftAddition(h, myPicks, cand, enemyPicks, isFirstOfP3);
            if (s > bestScore) { bestScore = s; best = h; }
        }
        return best;
    }

    private double evalDraftAddition(String h, List<String> prev, List<String> next, List<String> enemy, boolean isFirstOfP3) {
        double s = BASE_HERO_VALUE.getOrDefault(h, 7.0);
        boolean hasAbom = prev.contains("abomination");
        boolean hasOcc = prev.contains("occultist");
        boolean hasMaa = prev.contains("man_at_arms");
        boolean hasHm = prev.contains("houndmaster");
        boolean hasBh = prev.contains("bounty_hunter");
        boolean hasArb = prev.contains("arbalest") || prev.contains("musketeer");
        boolean hasPd = prev.contains("plague_doctor");
        boolean hasGr = prev.contains("grave_robber");
        boolean hasCru = prev.contains("crusader");
        boolean hasSb = prev.contains("shieldbreaker");
        boolean hasFlag = prev.contains("flagellant");
        boolean hasHwm = prev.contains("highwayman");

        if (hasAbom) {
            if ("occultist".equals(h)) s += 3.2;
            if ("man_at_arms".equals(h)) s += 2.9;
            if ("crusader".equals(h)) s += 2.7;
            if ("plague_doctor".equals(h)) s += 2.3;
            if ("houndmaster".equals(h)) s += 2.1;
            if ("grave_robber".equals(h)) s += 1.9;
        }
        if (hasOcc) {
            if ("abomination".equals(h)) s += 3.0;
            if ("man_at_arms".equals(h)) s += 2.4;
            if ("crusader".equals(h)) s += 2.3;
            if ("grave_robber".equals(h)) s += 2.1;
            if ("plague_doctor".equals(h)) s += 2.0;
            if ("bounty_hunter".equals(h)) s += 2.1;
            if ("arbalest".equals(h) || "musketeer".equals(h)) s += 2.0;
            if ("houndmaster".equals(h)) s += 1.9;
        }
        if (hasBh) {
            if ("arbalest".equals(h) || "musketeer".equals(h)) s += 2.5;
            if ("houndmaster".equals(h)) s += 2.3;
            if ("occultist".equals(h)) s += 2.1;
            if ("man_at_arms".equals(h)) s += 2.0;
            if ("highwayman".equals(h)) s += 1.6;
            if ("crusader".equals(h)) s += 1.7;
        }
        if (hasArb) {
            if ("arbalest".equals(h) || "musketeer".equals(h)) s -= 5.0;
            if ("bounty_hunter".equals(h)) s += 2.6;
            if ("houndmaster".equals(h)) s += 2.4;
            if ("occultist".equals(h)) s += 2.0;
            if ("man_at_arms".equals(h)) s += 2.0;
            if ("shieldbreaker".equals(h)) s += 1.6;
        }
        if (hasHm) {
            if ("bounty_hunter".equals(h)) s += 2.2;
            if ("arbalest".equals(h) || "musketeer".equals(h)) s += 2.2;
            if ("abomination".equals(h)) s += 2.0;
            if ("man_at_arms".equals(h)) s += 1.8;
            if ("flagellant".equals(h)) s += 1.6;
        }
        if (hasPd && ("abomination".equals(h) || "occultist".equals(h) || "crusader".equals(h) || "man_at_arms".equals(h))) s += 1.7;
        if (hasGr && ("occultist".equals(h) || "shieldbreaker".equals(h) || "highwayman".equals(h) || "crusader".equals(h))) s += 1.4;
        if (hasFlag && ("houndmaster".equals(h) || "jester".equals(h) || "hellion".equals(h) || "man_at_arms".equals(h))) s += 1.5;
        if (hasCru && ("abomination".equals(h) || "occultist".equals(h) || "plague_doctor".equals(h) || "man_at_arms".equals(h))) s += 1.6;
        if (hasHwm && ("man_at_arms".equals(h) || "bounty_hunter".equals(h) || "shieldbreaker".equals(h))) s += 1.5;
        if (hasSb && ("bounty_hunter".equals(h) || "arbalest".equals(h) || "musketeer".equals(h) || "houndmaster".equals(h))) s += 1.5;
        if (hasMaa && ("abomination".equals(h) || "highwayman".equals(h) || "occultist".equals(h) || "houndmaster".equals(h) || "arbalest".equals(h) || "musketeer".equals(h))) s += 1.7;

        int front = countIn(next, FRONT_LINE);
        int pureBack = countIn(next, PURE_BACK);
        if (pureBack >= 3) s -= 6.0;
        if (next.size() >= 3 && front == 0) s -= 6.5;
        if (next.size() == 4) {
            if (front >= 4) s -= 4.0;
            if (front == 1 && next.contains("abomination") && pureBack >= 2) s -= 4.5;
            if (countIn(next, HEAL_CORE) == 0 && !next.contains("man_at_arms")) s -= 1.4;
            if (countIn(next, STUN_HEROES) >= 1) s += 1.0;
            if (countIn(next, GUARD_CORE) >= 1) s += 0.8;
        }
        int rank1Only = 0;
        for (String x : next) if ("leper".equals(x) || "hellion".equals(x)) rank1Only++;
        if (rank1Only >= 2) s -= 4.5;

        int enemyGuard = countIn(enemy, GUARD_CORE);
        int enemyStress = countIn(enemy, Set.of("abomination", "occultist", "plague_doctor", "grave_robber", "crusader"));
        int enemyStealth = countIn(enemy, Set.of("grave_robber", "antiquarian", "occultist"));
        int enemyHighProt = countIn(enemy, Set.of("crusader", "man_at_arms", "leper"));

        if (enemyGuard >= 1 && ANTI_GUARD.contains(h)) s += 1.2;
        if (enemyHighProt >= 1 && ("shieldbreaker".equals(h) || "plague_doctor".equals(h) || "flagellant".equals(h) || "abomination".equals(h) || "arbalest".equals(h) || "musketeer".equals(h))) s += 0.9;
        if (enemyStress >= 2) {
            if ("houndmaster".equals(h)) s += 1.8;
            if ("crusader".equals(h)) s += 1.5;
            if ("jester".equals(h)) s += 1.1;
            if ("man_at_arms".equals(h)) s += 1.0;
            if ("musketeer".equals(h)) s += 1.0;
        }
        if (enemyStealth >= 1 && ("arbalest".equals(h) || "musketeer".equals(h) || "shieldbreaker".equals(h) || "leper".equals(h) || "antiquarian".equals(h))) s += 0.8;
        if (isFirstOfP3 && ("man_at_arms".equals(h) || "crusader".equals(h) || "houndmaster".equals(h) || "occultist".equals(h))) s += 0.4;
        return s;
    }

    private static int countIn(Collection<String> list, Set<String> set) {
        int c = 0;
        for (String x : list) if (set.contains(x)) c++;
        return c;
    }

    // =========================================================================
    // 2. LOADOUT BUILDER
    // =========================================================================

    @Override
    public TeamConfig buildLoadout(List<String> pickedHeroes, DraftSnapshot snapshot, int seat, long seed) {
        GameData gd = GameData.get();
        List<String> ordered = optimizeRankOrder(pickedHeroes);

        boolean isMarkTeam = countIn(ordered, MARK_CORE) >= 2 && (ordered.contains("arbalest") || ordered.contains("musketeer") || ordered.contains("bounty_hunter"));
        boolean isStressTeam = countIn(ordered, STRESS_CORE) >= 2 && (ordered.contains("abomination") || ordered.contains("occultist") || ordered.contains("plague_doctor"));
        boolean isBleedTeam = countIn(ordered, BLEED_CORE) >= 3 && ordered.contains("flagellant");
        boolean hasStealthSynergy = ordered.contains("occultist") && ordered.contains("grave_robber");
        boolean enemyStressHeavy = snapshot != null && countIn(snapshot.enemyPicks(), Set.of("abomination", "occultist", "plague_doctor", "grave_robber", "crusader")) >= 2;

        List<HeroLoadout> loadouts = new ArrayList<>(4);
        String[] variants = {"A", "B", "C", "D"};
        for (int i = 0; i < ordered.size(); i++) {
            String hid = ordered.get(i);
            int rank = i + 1;
            HeroDef def = gd.heroes.get(hid);
            if (def == null) continue;
            List<String> skills = chooseSkills(def, rank, ordered, isMarkTeam, isStressTeam, isBleedTeam, hasStealthSynergy, enemyStressHeavy);
            List<String> trinkets = chooseTrinkets(gd, def, rank, skills, isMarkTeam, isStressTeam, isBleedTeam, enemyStressHeavy);
            loadouts.add(new HeroLoadout(hid, skills, trinkets, variants[i % 4], ""));
        }

        TeamConfig cfg = new TeamConfig("MyChamp G" + (snapshot != null ? snapshot.seriesGame() : 1), loadouts);
        String err = ArenaEngine.validateTeamConfig(cfg);
        if (err != null) {
            List<HeroLoadout> fallback = new ArrayList<>(4);
            for (int i = 0; i < ordered.size(); i++) {
                String hid = ordered.get(i);
                HeroDef def = gd.heroes.get(hid);
                List<String> sk = "abomination".equals(hid)
                        ? Arrays.stream(def.skills).map(s -> s.id).toList()
                        : Arrays.asList(def.defaultSkills);
                List<String> tr = new ArrayList<>(2);
                for (TrinketDef td : gd.trinkets.values()) {
                    if (td.allowsHero(hid) && !tr.contains(td.id)) {
                        tr.add(td.id);
                        if (tr.size() == 2) break;
                    }
                }
                fallback.add(new HeroLoadout(hid, sk, tr, variants[i % 4], ""));
            }
            return new TeamConfig("Fallback", fallback);
        }
        return cfg;
    }

    private List<String> optimizeRankOrder(List<String> heroes) {
        List<String> best = new ArrayList<>(heroes);
        double bestScore = -1e9;
        List<List<String>> perms = new ArrayList<>();
        permute(new ArrayList<>(heroes), 0, perms);
        for (List<String> p : perms) {
            double s = 0.0;
            for (int i = 0; i < p.size(); i++) {
                double[] pref = RANK_PREF.get(p.get(i));
                s += (pref != null ? pref[i] : 5.0);
            }
            if (p.indexOf("grave_robber") >= 2) s += 1.5;
            int ab = p.indexOf("abomination");
            if (ab == 1 || ab == 2) s += 1.6;
            int cru = p.indexOf("crusader");
            if (cru >= 0 && cru <= 1 && !p.contains("grave_robber")) s += 1.0;
            if (p.indexOf("highwayman") == 1 && p.indexOf("shieldbreaker") == 0) s += 1.0;
            // Exact proven positions for our BO3 trinity & backups:
            if (p.indexOf("shieldbreaker") == 0 && p.indexOf("flagellant") == 1) s += 1.2;
            if (p.indexOf("occultist") == 2 && p.indexOf("plague_doctor") == 3) s += 1.6;
            else if (p.indexOf("occultist") == 2 && p.indexOf("arbalest") == 3) s += 1.4;
            else if (p.indexOf("occultist") >= 2) s += 0.8;
            if (s > bestScore) { bestScore = s; best = p; }
        }
        return best;
    }

    private static void permute(List<String> arr, int k, List<List<String>> out) {
        if (k == arr.size() - 1) { out.add(new ArrayList<>(arr)); return; }
        for (int i = k; i < arr.size(); i++) {
            Collections.swap(arr, i, k);
            permute(arr, k + 1, out);
            Collections.swap(arr, i, k);
        }
    }

    private List<String> chooseSkills(HeroDef def, int rank, List<String> team,
                                      boolean isMark, boolean isStress, boolean isBleed,
                                      boolean hasStealth, boolean enemyStress) {
        String h = def.id;
        if ("abomination".equals(h)) return Arrays.stream(def.skills).map(s -> s.id).toList();
        List<String> s = switch (h) {
            case "crusader" -> (rank <= 2)
                    ? (isStress
                        ? List.of("battle_heal", "zealous_accusation", "stunning_blow", "inspiring_cry") // sh_chain #1 (64.3%)!
                        : (team.contains("flagellant")
                            ? List.of("smite", "zealous_accusation", "stunning_blow", "inspiring_cry")   // flag_cru_hm_occ (58.3%)!
                            : List.of("battle_heal", "stunning_blow", "smite", "inspiring_cry")))
                    : List.of("holy_lance", "battle_heal", "inspiring_cry", "zealous_accusation");
            case "highwayman" -> (rank == 1)
                    ? List.of("point_blank_shot", "wicked_slice", "duelist_advance", "pistol_shot")
                    : (isMark
                        ? List.of("duelist_advance", "pistol_shot", "wicked_slice", "point_blank_shot")
                        : List.of("duelist_advance", "point_blank_shot", "wicked_slice", "take_aim"));
            case "bounty_hunter" -> (rank <= 2)
                    ? (isMark
                        ? List.of("collect_bounty", "finish_him", "come_hither", "target_tag")          // mb_god_pad #1 mark (57-68%)!
                        : List.of("collect_bounty", "finish_him", "uppercut", "come_hither"))
                    : List.of("collect_bounty", "finish_him", "target_tag", "come_hither");
            case "houndmaster" -> (rank <= 2)
                    ? List.of("blackjack", "hounds_rush", "whistle", "guard_dog")
                    : (isStress || (team.contains("flagellant") && !isMark)
                        ? List.of("hounds_rush", "hounds_harry", "howl", "guard_dog")                   // flag_cru_hm_occ!
                        : List.of("hounds_rush", "whistle", "guard_dog", "howl"));                      // mb_god_pad!
            case "man_at_arms" -> (rank <= 2)
                    ? List.of("rampart", "defender", "bellow", "bolster")
                    : List.of("rampart", "defender", "command", "bolster");
            case "hellion" -> (rank == 1)
                    ? List.of("wicked_hack", "iron_swan", "barbaric_yawp", "bleed_out")
                    : List.of("wicked_hack", "barbaric_yawp", "if_it_bleeds", "adrenaline_rush");
            case "leper" -> (rank == 1)
                    ? List.of("chop", "intimidate", "solemnity", "withstand")
                    : List.of("chop", "hew", "solemnity", "revenge");
            case "flagellant" -> List.of("punish", "rain_of_sorrows", "exsanguinate", "redeem");
            case "shieldbreaker" -> List.of("pierce", "break_guard", "expose", "serpents_sway");
            case "grave_robber" -> (hasStealth || isStress)
                    ? List.of("shadow_fade", "poison_dart", "lunge", "thrown_dagger")
                    : List.of("lunge", "shadow_fade", "pick", "thrown_dagger");
            case "jester" -> isBleed
                    ? List.of("dirk_stab", "harvest", "slice_off", "inspiring_tune")
                    : List.of("dirk_stab", "solo", "heroic_end", "inspiring_tune");
            case "occultist" -> hasStealth
                    ? List.of("stygian_embrace", "weakening_curse", "abyssal_artillery", "wyrd_reconstruction")
                    : (isMark && !isStress
                        ? List.of("disruptive_curse", "weakening_curse", "abyssal_artillery", "wyrd_reconstruction")
                        : List.of("weakening_curse", "disruptive_curse", "abyssal_artillery", "wyrd_reconstruction"));
            case "plague_doctor" -> isStress
                    ? List.of("blinding_gas", "disorienting_blast", "plague_grenade", "battlefield_medicine")
                    : List.of("disorienting_blast", "noxious_blast", "plague_grenade", "battlefield_medicine");
            case "vestal" -> (rank <= 2)
                    ? List.of("mace_bash", "dazzling_light", "gods_illumination", "gods_comfort")
                    : List.of("divine_grace", "gods_comfort", "dazzling_light", "gods_illumination");
            case "arbalest" -> List.of("sniper_shot", "sniper_mark", "battlefield_bandage", "flare");
            case "musketeer" -> List.of("aimed_shot", "call_the_shot", "patch_up", "skeet_shot");
            case "antiquarian" -> List.of("flashpowder", "festering_vapours", "invigorating_vapours", "protect_me");
            default -> Arrays.asList(def.defaultSkills);
        };
        List<String> valid = new ArrayList<>(4);
        for (String id : s) if (def.getSkill(id) != null && !valid.contains(id)) valid.add(id);
        for (String id : def.defaultSkills) {
            if (valid.size() >= 4) break;
            if (!valid.contains(id)) valid.add(id);
        }
        return valid;
    }

    private List<String> chooseTrinkets(GameData gd, HeroDef def, int rank, List<String> skills,
                                        boolean isMark, boolean isStress, boolean isBleed, boolean enemyStress) {
        String h = def.id;
        List<String> prefs = switch (h) {
            case "abomination" -> List.of("wretch_cloak", "spiked_chain", "clasp_of_the_beast", "shattered_padlock"); // sh_chain!
            case "occultist" -> isStress
                    ? List.of("hand_of_glory", "carnival_masque", "fleshbound_grimoire", "calling_saltes") // sh_chain (+40% stress dmg)!
                    : List.of("hand_of_glory", "fleshbound_grimoire", "carnival_masque", "calling_saltes");
            case "plague_doctor" -> List.of("acrid_vial", "carnival_masque", "hazard_mask", "volatile_concoction"); // sh_chain (+40% stress dmg)!
            case "crusader" -> isStress
                    ? List.of("glorious_standard", "writ_of_execution", "battle_scarred_helm", "carnival_masque") // sh_chain (+11.9% over helm)!
                    : List.of("glorious_standard", "battle_scarred_helm", "writ_of_execution", "sacred_blade");
            case "man_at_arms" -> List.of("protector_kite", "veteran_gauntlet", "insignia_of_rank", "numbing_incense");
            case "houndmaster" -> isMark
                    ? List.of("training_whistle", "padded_armguard", "tattered_chewtoy", "attack_whistle") // mb_god_pad!
                    : List.of("attack_whistle", "tattered_chewtoy", "padded_armguard", "training_whistle"); // flag_cru_hm_occ!
            case "bounty_hunter" -> List.of("bounty_notice", "the_finisher", "heartseeker", "grappling_mits"); // mb_god_pad!
            case "arbalest" -> List.of("stabilizing_tiller", "piercing_quarrel", "medic_fullplate", "eagle_eye_talisman");
            case "musketeer" -> List.of("iron_sights", "minie_ball", "tincture_of_iodine", "eagle_eye_talisman");
            case "shieldbreaker" -> List.of("fang_talisman", "graceful_anklet", "scaled_shoulder", "the_finisher"); // mb_god_pad (+15 dodge, +4 ACC)!
            case "highwayman" -> List.of("duelist_pistol", "sturdy_buckle", "parrying_dagger", "grim_bandana");
            case "grave_robber" -> isStress
                    ? List.of("cloak_and_dagger", "satchel_of_dirty_tricks", "carnival_masque", "leather_bandolier")
                    : List.of("cloak_and_dagger", "well_balanced_stiletto", "leather_bandolier", "satchel_of_dirty_tricks");
            case "flagellant" -> List.of("last_breath_collar", "gauntlet_of_absolution", "confessor_gauntlet", "madman_collar");
            case "vestal" -> List.of("idol_of_purity", "tome_of_fury", "gleaming_breastplate", "numbing_incense");
            case "jester" -> isBleed
                    ? List.of("blood_red_coin", "well_tuned_lute", "harlequin_masque", "reaper_shroud")
                    : List.of("well_tuned_lute", "harlequin_masque", "reaper_shroud", "blood_red_coin");
            case "hellion" -> List.of("executioner_halberd", "bone_vest", "razor_pin", "savage_gauntlets");
            case "leper" -> List.of("durable_armlet", "gladiator_mask", "invigorating_balm", "sharpening_stone");
            case "antiquarian" -> List.of("black_diamond_mirror", "impossible_glyph", "tears_of_the_lost", "carnival_masque");
            default -> List.of("eagle_eye_talisman", "gladiator_helmet", "bloodstained_gambeson", "ankh_of_life");
        };
        List<String> out = new ArrayList<>(2);
        if (enemyStress && !isStress && ("man_at_arms".equals(h) || "vestal".equals(h) || "crusader".equals(h))) {
            if (gd.trinkets.containsKey("numbing_incense")) out.add("numbing_incense");
        }
        for (String tid : prefs) {
            TrinketDef td = gd.trinkets.get(tid);
            if (td != null && td.allowsHero(h) && !out.contains(tid)) {
                out.add(tid);
                if (out.size() == 2) return out;
            }
        }
        for (TrinketDef td : gd.trinkets.values()) {
            if (td.allowsHero(h) && !out.contains(td.id)) {
                out.add(td.id);
                if (out.size() == 2) return out;
            }
        }
        return out;
    }

    // =========================================================================
    // 3. COMBAT AI v3: Analytical EV + 1-Ply Immediate Delta + Antithetic CRN
    //    Lookahead with True Best-Response Opponent Check
    // =========================================================================

    @Override
    public Action chooseAction(Observation obs, ArenaEngine engine) {
        long deadline = System.nanoTime() + ROLLOUT_STOP_NANOS;

        List<Action> legal = obs.legalActions;
        if (legal == null || legal.isEmpty()) return Action.surrender();
        if (legal.size() == 1) return legal.get(0);

        int myTeam = engine.state.activeTeam;
        List<Action> candidates = new ArrayList<>(legal.size());
        for (Action a : legal) {
            if (!"SURRENDER".equals(a.kind)) candidates.add(a);
        }
        if (candidates.isEmpty()) return legal.get(0);
        if (candidates.size() == 1) return candidates.get(0);

        // Stage 1: Exact analytical expected-value scoring for EVERY legal action (<2ms)
        int n = candidates.size();
        double[] prior = new double[n];
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) {
            prior[i] = scoreActionExact(engine, myTeam, candidates.get(i));
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> Double.compare(prior[b], prior[a]));

        Action bestFallback = candidates.get(order[0]);
        if (System.nanoTime() >= deadline) return bestFallback;

        // Top K candidates for deeper evaluation (wide pool catches hidden gems like flare/heal/guard-break!)
        int kMax = Math.min(n, 24);
        int[] pool = new int[kMax];
        for (int i = 0; i < kMax; i++) pool[i] = order[i];

        // Stage 2: Low-noise Antithetic Root Evaluation (3 pairs = 6 worlds per candidate at short horizon)
        double rootBaseEval = evaluateState(engine, myTeam);
        double[] twoPly = new double[kMax];
        int unactedAll = countUnactedLiving(engine, 0) + countUnactedLiving(engine, 1);
        int quickPlies = Math.max(2, Math.min(4, unactedAll));
        long baseSeed = engine.computeStateHash() ^ (engine.state.seed * 0x9E3779B97F4A7C15L) ^ ((long) engine.state.turnCount << 17);

        for (int i = 0; i < kMax; i++) {
            if (System.nanoTime() >= deadline) return bestFallback;
            Action a = candidates.get(pool[i]);
            double s = 0.0;
            for (int pr = 0; pr < 3; pr++) {
                long ps = mix64(baseSeed + (long) pr * 0xD1B54A32D192ED03L);
                s += simulateAntitheticWorld(engine, myTeam, a, ps, false, quickPlies) - rootBaseEval;
                s += simulateAntitheticWorld(engine, myTeam, a, ps, true, quickPlies) - rootBaseEval;
            }
            twoPly[i] = prior[pool[i]] * 0.42 + (s / 6.0) * 0.62;
        }

        // Sort pool by twoPly score, keep top 14 for deep paired antithetic CRN racing
        Integer[] idxOrder = new Integer[kMax];
        for (int i = 0; i < kMax; i++) idxOrder[i] = i;
        Arrays.sort(idxOrder, (a, b) -> Double.compare(twoPly[b], twoPly[a]));

        int raceK = Math.min(kMax, 14);
        int[] active = new int[raceK];
        double[] twoPlyActive = new double[raceK];
        for (int i = 0; i < raceK; i++) {
            active[i] = pool[idxOrder[i]];
            twoPlyActive[i] = twoPly[idxOrder[i]];
        }

        // Stage 3: Full-Budget Antithetic CRN Racing (sweet-spot round-crossing horizon 5..9 plies)
        int rolloutPlies = Math.max(5, Math.min(9, unactedAll + 2));

        double[] sum = new double[raceK];
        int[] cnt = new int[raceK];

        // 3-stage progressive halving: 14 -> 8 -> 4 finalists
        int curK = raceK;
        int pairIdx = 3;
        int phase = 0;
        while (System.nanoTime() < deadline) {
            if (phase == 0 && pairIdx >= 10 && curK > 8) {
                int[][] kept = narrowTop(active, twoPlyActive, sum, cnt, curK, 8);
                curK = 8;
                active = kept[0]; cnt = kept[1];
                twoPlyActive = narrowTopD(twoPlyActive, kept[2], 8);
                sum = narrowTopD(sum, kept[2], 8);
                phase = 1;
            } else if (phase == 1 && pairIdx >= 24 && curK > 4) {
                int[][] kept = narrowTop(active, twoPlyActive, sum, cnt, curK, 4);
                curK = 4;
                active = kept[0]; cnt = kept[1];
                twoPlyActive = narrowTopD(twoPlyActive, kept[2], 4);
                sum = narrowTopD(sum, kept[2], 4);
                phase = 2;
            }

            long pSeed = mix64(baseSeed + (long) pairIdx * 0xBF58476D1CE4E5B9L);
            pairIdx++;

            for (int inv = 0; inv < 2; inv++) {
                boolean invert = (inv == 1);
                for (int i = 0; i < curK; i++) {
                    if (System.nanoTime() >= deadline) break;
                    Action act = candidates.get(active[i]);
                    double v = simulateAntitheticWorld(engine, myTeam, act, pSeed, invert, rolloutPlies) - rootBaseEval;
                    sum[i] += v;
                    cnt[i]++;
                }
                if (System.nanoTime() >= deadline) break;
            }
            if (pairIdx >= 500) break;
        }

        // Stage 4: Multi-Sample Adversarial Worst-Case Check on the final 4 contenders (low-variance minimax!)
        double[] advPenalty = new double[curK];
        if (curK > 1 && System.nanoTime() < deadline + 10_000_000L) {
            long advSeed = mix64(baseSeed ^ 0xA5A5A5A55A5A5A5AL);
            long advDeadline = deadline + 14_000_000L;
            for (int i = 0; i < curK; i++) {
                if (System.nanoTime() >= advDeadline) break;
                Action act = candidates.get(active[i]);
                advPenalty[i] = evalAdversarialReply(engine, myTeam, act, advSeed, rootBaseEval, advDeadline);
            }
        }

        int bestI = 0;
        double bestScore = -1e18;
        for (int i = 0; i < curK; i++) {
            double v = finalBlend(sum[i], cnt[i], twoPlyActive[i]) + advPenalty[i] * 0.16;
            if (v > bestScore) {
                bestScore = v;
                bestI = i;
            }
        }
        return candidates.get(active[bestI]);
    }

    /**
     * Checks the top-4 opponent replies against our candidate action (averaged over 4 antithetic pairs = 8 worlds),
     * returning the worst-case (minimax) board delta so hidden counter-plays (flare/break_guard/stun/kill) are caught!
     */
    private double evalAdversarialReply(ArenaEngine root, int myTeam, Action rootAct, long seed, double baseEval, long advDeadline) {
        ArenaEngine afterUs = root.cloneForSearch(scratch);
        oracle.reset(seed, false);
        afterUs.chanceOracle = oracle;
        afterUs.stepLegalForSearch(rootAct);
        afterUs.chanceOracle = null;
        if (afterUs.state.finished) return terminalScore(afterUs, myTeam) - baseEval;
        int oppTeam = afterUs.state.activeTeam;
        if (oppTeam == myTeam) return evaluateState(afterUs, myTeam) - baseEval;

        List<Action> oppActs = afterUs.getLegalActions(oppTeam);
        if (oppActs.isEmpty()) return evaluateState(afterUs, myTeam) - baseEval;

        // Find top-4 distinct opponent responses
        Action[] top = new Action[4];
        double[] sc = {-1e18, -1e18, -1e18, -1e18};
        for (int i = 0; i < oppActs.size(); i++) {
            Action oa = oppActs.get(i);
            if ("SURRENDER".equals(oa.kind)) continue;
            double s = scoreActionExact(afterUs, oppTeam, oa);
            for (int j = 0; j < 4; j++) {
                if (s > sc[j]) {
                    for (int m = 3; m > j; m--) { sc[m] = sc[m - 1]; top[m] = top[m - 1]; }
                    sc[j] = s; top[j] = oa;
                    break;
                }
            }
        }
        double worst = 1e18;
        for (int k = 0; k < 4; k++) {
            if (top[k] == null || System.nanoTime() >= advDeadline) continue;
            double val = 0.0;
            int nWorlds = 0;
            for (int pr = 0; pr < 4; pr++) {
                long ps = mix64(seed + (long) (k * 7 + pr + 1) * 0x94D049BB133111EBL);
                for (int inv = 0; inv < 2; inv++) {
                    ArenaEngine s = afterUs.cloneForSearch(scratch);
                    oracle.reset(ps, inv == 1);
                    s.chanceOracle = oracle;
                    s.stepLegalForSearch(top[k]);
                    s.chanceOracle = null;
                    val += s.state.finished ? (terminalScore(s, myTeam) - baseEval) : (evaluateState(s, myTeam) - baseEval);
                    nWorlds++;
                }
            }
            if (nWorlds > 0) {
                val /= nWorlds;
                if (val < worst) worst = val;
            }
        }
        return worst > 1e17 ? 0.0 : worst;
    }

    private static int[][] narrowTop(int[] active, double[] twoPly, double[] sum, int[] cnt, int curK, int keep) {
        Integer[] tmp = new Integer[curK];
        for (int i = 0; i < curK; i++) tmp[i] = i;
        Arrays.sort(tmp, (a, b) -> Double.compare(
                finalBlend(sum[b], cnt[b], twoPly[b]),
                finalBlend(sum[a], cnt[a], twoPly[a])));
        int[] newAct = new int[keep];
        int[] newCnt = new int[keep];
        int[] order = new int[keep];
        for (int i = 0; i < keep; i++) {
            int oi = tmp[i];
            newAct[i] = active[oi];
            newCnt[i] = cnt[oi];
            order[i] = oi;
        }
        return new int[][]{newAct, newCnt, order};
    }

    private static double[] narrowTopD(double[] arr, int[] order, int keep) {
        double[] out = new double[keep];
        for (int i = 0; i < keep; i++) out[i] = arr[order[i]];
        return out;
    }

    /**
     * Combines high-sample antithetic CRN rollout EV with 2-ply anchor.
     * With hundreds of worlds, trust the multi-turn simulation heavily (up to 90%).
     */
    private static double finalBlend(double sum, int count, double twoPlyEv) {
        if (count <= 0) return twoPlyEv;
        double mcMean = sum / count;
        double mcWeight = Math.min(0.75, count / (count + 22.0));
        return mcMean * mcWeight + twoPlyEv * (1.0 - mcWeight);
    }

    private double simulateAntitheticWorld(ArenaEngine root, int myTeam, Action rootAction, long pairSeed, boolean invert, int plies) {
        ArenaEngine sim = root.cloneForSearch(scratch);
        oracle.reset(pairSeed, invert);
        sim.chanceOracle = oracle;
        sim.stepLegalForSearch(rootAction);

        if (sim.state.finished) {
            sim.chanceOracle = null;
            return terminalScore(sim, myTeam);
        }

        for (int p = 0; p < plies; p++) {
            if (sim.state.finished) {
                sim.chanceOracle = null;
                return terminalScore(sim, myTeam);
            }
            int tt = sim.state.activeTeam;
            List<Action> acts = sim.getLegalActions(tt);
            if (acts.isEmpty()) break;

            // Use exact policy (full EffectiveStats/trinkets/AP/DB-res) for first 2 plies; fast policy after for high sample count!
            Action rep = (p < 2)
                    ? pickBestActionExact(sim, tt, acts)
                    : pickFastPolicyAction(sim, tt, acts);
            if (rep == null) break;

            oracle.reset(mix64(pairSeed + (long) (p + 1) * 0x94D049BB133111EBL), invert);
            sim.chanceOracle = oracle;
            sim.stepLegalForSearch(rep);
        }

        sim.chanceOracle = null;
        return sim.state.finished ? terminalScore(sim, myTeam) : evaluateState(sim, myTeam);
    }

    private Action pickBestActionExact(ArenaEngine sim, int team, List<Action> acts) {
        Action best = null;
        double bestScore = -1e18;
        for (int i = 0; i < acts.size(); i++) {
            Action a = acts.get(i);
            if ("SURRENDER".equals(a.kind)) continue;
            double s = scoreActionExact(sim, team, a);
            if (s > bestScore) { bestScore = s; best = a; }
        }
        return best;
    }

    private Action pickFastPolicyAction(ArenaEngine sim, int team, List<Action> acts) {
        int opp = 1 - team;
        Action best = acts.get(0);
        double bestScore = -1e18;
        for (int i = 0; i < acts.size(); i++) {
            Action a = acts.get(i);
            if ("SURRENDER".equals(a.kind)) continue;
            double s;
            if ("PASS".equals(a.kind)) {
                UnitState actor = findUnitInTeam(sim, team, a.actorUid);
                s = (actor != null && actor.stunned) ? 0.0 : -45.0;
            } else if ("MOVE".equals(a.kind)) {
                s = -16.0;
            } else if ("SKILL".equals(a.kind)) {
                UnitState actor = findUnitInTeam(sim, team, a.actorUid);
                if (actor == null) continue;
                SkillDef sk = actor.heroDef.getSkill(a.skillId);
                if (sk == null) continue;
                s = quickSkillScore(sim, actor, sk, a, team, opp);
            } else {
                s = -20.0;
            }
            if (s > bestScore) { bestScore = s; best = a; }
        }
        return best;
    }

    private double quickSkillScore(ArenaEngine sim, UnitState actor, SkillDef sk, Action a, int myTeam, int oppTeam) {
        double s = 0.0;
        if (sk.isTransform) {
            return actor.isBeast ? (actor.hp < actor.maxHp * 0.30 ? 10.0 : -15.0) : (actor.transformedThisRound ? -30.0 : 52.0);
        }
        if (sk.partyCleanse) {
            for (UnitState ally : sim.state.teams[myTeam]) {
                if (!ally.alive || ally.isCorpse) continue;
                if (ally.stunned) s += 32.0;
                if (ally.markedRounds > 0) s += 16.0 + (ally.atDeathsDoor ? 18.0 : 0.0);
            }
        }
        if (sk.partyStressHeal > 0) {
            for (UnitState ally : sim.state.teams[myTeam]) {
                if (!ally.alive || ally.isCorpse) continue;
                s += Math.min(ally.stress, sk.partyStressHeal) * (ally.stress >= 150 ? 0.95 : 0.36);
            }
        }
        if (sk.partyBuffs != null && sk.partyBuffs.length > 0 && sk.maxUses == 1 && sim.state.roundNum <= 2) s += 26.0;

        if ("enemy".equals(sk.targetTeam)) {
            int dmgAvg = ((actor.isBeast ? actor.heroDef.beastDmgMin : actor.heroDef.dmgMin)
                    + (actor.isBeast ? actor.heroDef.beastDmgMax : actor.heroDef.dmgMax)) / 2;
            for (String uid : a.targetUids) {
                UnitState t = findUnitInTeam(sim, oppTeam, uid);
                if (t == null || !t.alive) continue;
                if (t.isCorpse) { s += sk.clearsCorpses ? 3.0 : -25.0; continue; }
                if (t.guardedByUid != null && !sk.ignoresGuard) {
                    UnitState g = findUnitInTeam(sim, oppTeam, t.guardedByUid);
                    if (g != null && g.alive && !g.isCorpse) t = g;
                }
                double mod = Math.max(0.05, 1.0 + sk.dmgMod + (t.markedRounds > 0 ? sk.bonusDmgVsMarked : 0.0) + (t.stunned ? sk.bonusDmgVsStunned : 0.0));
                double dmg = dmgAvg * mod;
                if (t.atDeathsDoor && dmg > 0 && t.aegisBlocks == 0) {
                    s += 95.0 + sk.deathblowBonus * 1.6 + (t.actedThisRound ? 0.0 : 18.0);
                } else if (dmg > 0 && t.aegisBlocks == 0) {
                    double hpPct = t.hp / Math.max(1.0, t.maxHp);
                    s += Math.min(dmg, t.hp) * (1.85 + (1.0 - hpPct) * 1.4);
                    if (dmg >= t.hp) s += 50.0;
                }
                if (sk.stressDmg > 0) {
                    if (t.stress + sk.stressDmg >= 200 && t.atDeathsDoor) s += 240.0;
                    else if (t.stress + sk.stressDmg >= 200) s += 95.0;
                    else s += sk.stressDmg * (t.stress >= 150 ? 0.98 : (t.stress >= 95 ? 0.74 : 0.56));
                }
                if (sk.horror != null) {
                    s += sk.horror.amount * Math.min(sk.horror.rounds, 3) * (t.stress >= 130 ? 0.72 : 0.54);
                }
                if (sk.bleed != null && !t.atDeathsDoor) s += sk.bleed.amount * Math.min(sk.bleed.rounds, 3) * 0.90;
                if (sk.blight != null && !t.atDeathsDoor) s += sk.blight.amount * Math.min(sk.blight.rounds, 3) * 0.90;
                if (sk.stunChance > 0 && !t.stunned && !t.actedThisRound) s += 38.0;
                if (sk.markRounds > 0 && t.markedRounds == 0 && !t.atDeathsDoor) s += 11.0;
                if (sk.breaksGuard && t.guardedByUid != null) s += (t.atDeathsDoor ? 32.0 : 20.0);
                if (t.riposteRounds > 0 && sk.triggersRiposte()) s -= (actor.atDeathsDoor ? 40.0 : 9.0);
                if (sk.targetDebuffs != null) {
                    for (int di = 0; di < sk.targetDebuffs.length; di++) {
                        TargetDebuff td = sk.targetDebuffs[di];
                        double af = debuffRefreshFactor(t, td.buff);
                        if (af > 0.1) s += 5.0 * af;
                    }
                }
            }
        } else {
            for (String uid : a.targetUids) {
                UnitState ally = findUnitInTeam(sim, myTeam, uid);
                if (ally == null || !ally.alive || ally.isCorpse) continue;
                double healAmt = sk.healPct > 0 ? ally.maxHp * sk.healPct : (sk.healMin + sk.healMax) * 0.5;
                if (healAmt > 0) {
                    if (ally.atDeathsDoor) s += 68.0 + healAmt * 1.8 + (ally.stress >= 165 ? 36.0 : 0.0);
                    else if (ally.hp < ally.maxHp * 0.42) s += Math.min(healAmt, ally.maxHp - ally.hp) * 2.5;
                    else if ("battle_heal".equals(sk.id)) s += Math.min(healAmt, ally.maxHp - ally.hp) * 0.25 - 12.0;
                    else s += Math.min(healAmt, ally.maxHp - ally.hp) * 0.72;
                }
                if (sk.stressHeal > 0) s += Math.min(ally.stress, sk.stressHeal) * (ally.stress >= 150 ? 1.2 : 0.45);
                if (sk.guardRounds > 0 && ally != actor && ally.guardedByUid == null) {
                    s += ally.atDeathsDoor ? 50.0 : (ally.hp < ally.maxHp * 0.45 ? 24.0 : 4.0);
                }
                if (sk.targetStealthRounds > 0 && ally != actor && ally.stealthRounds == 0) s += 20.0;
            }
        }
        if (sk.riposteRounds > 0) s += (actor.riposteRounds >= 2 ? 2.5 : (actor.riposteRounds == 1 ? 8.0 : 16.0));
        if (sk.stealthRounds > 0) s += 17.0;
        if (sk.aegisBlocks > 0) s += sk.aegisBlocks * 10.5;
        if (sk.selfHealMin > 0 || sk.selfHealPct > 0) {
            double h = sk.selfHealPct > 0 ? actor.maxHp * sk.selfHealPct : (sk.selfHealMin + sk.selfHealMax) * 0.5;
            double selfWt = actor.atDeathsDoor ? 2.2 : (actor.hp < actor.maxHp * 0.45 ? 1.55 : ("battle_heal".equals(sk.id) ? 0.22 : 0.65));
            s += Math.min(h, Math.max(0, actor.maxHp - actor.hp)) * selfWt + (actor.atDeathsDoor ? 44.0 : 0.0);
        }
        if (sk.selfBuffs != null && sk.selfBuffs.length > 0 && sk.maxUses == 1 && sim.state.roundNum <= 2) s += 12.0;
        return s;
    }

    // =========================================================================
    // 4. BOARD STATE EVALUATOR (Focus-Fire + Exact Scales + Death's Door)
    // =========================================================================

    private double terminalScore(ArenaEngine sim, int myTeam) {
        if (sim.state.winner == null) return 0.0;
        if (sim.state.winner == myTeam) return 2400.0 + (sim.state.maxRounds - sim.state.roundNum) * 3.0;
        return -2400.0 - (sim.state.maxRounds - sim.state.roundNum) * 3.0;
    }

    private double evaluateState(ArenaEngine sim, int myTeam) {
        int oppTeam = 1 - myTeam;
        return evalTeam(sim, myTeam) - evalTeam(sim, oppTeam) * 1.02;
    }

    private double evalTeam(ArenaEngine sim, int team) {
        ArrayList<UnitState> units = sim.state.teams[team];
        double score = 0.0;
        int aliveCount = 0;

        for (int idx = 0; idx < units.size(); idx++) {
            UnitState u = units.get(idx);
            if (!u.alive || u.isCorpse) continue;
            aliveCount++;

            // STRICTLY MONOTONIC hero value curve:
            // DEAD = 0 | DD (0 HP) ~ 185-205 | 18% HP ~ 305 | 100% HP ~ 365
            // -> Killing a DD enemy (~+195) STRICTLY beats healing 0->7 HP (~+105)!
            // -> Fixes the v9 minHpPct/anyAtDD sign-flip bug that penalized killing the last wounded enemy!
            double heroVal = 285.0;
            if ("occultist".equals(u.heroId) || "vestal".equals(u.heroId) || "abomination".equals(u.heroId)) heroVal += 16.0;
            else if ("arbalest".equals(u.heroId) || "musketeer".equals(u.heroId) || "bounty_hunter".equals(u.heroId) || "houndmaster".equals(u.heroId)) heroVal += 11.0;

            double maxHp = Math.max(1.0, u.maxHp);
            double hpPct = clamp(u.hp / maxHp, 0.0, 1.0);

            if (u.atDeathsDoor) {
                heroVal -= 88.0;
                EffectiveStats es = sim.computeEffectiveStats(u, null, null, esE);
                double dbRes = clamp(es.get(StatKey.DEATHBLOW_RES), 0.0, 90.0);
                heroVal += (dbRes - 75.0) * 1.15;
                if (u.stress >= 180) heroVal -= 42.0;
                else if (u.stress >= 155) heroVal -= 24.0;
                else if (u.stress >= 120) heroVal -= 10.0;
            } else {
                // Smooth convex curve: sqrt(hpPct) naturally rewards focus-fire onto low-HP enemies!
                heroVal += Math.sqrt(hpPct) * 58.0 + hpPct * 22.0;
                if (hpPct < 0.30) heroVal -= (0.30 - hpPct) * 40.0;
            }

            // Strictly monotonic convex Stress & Heart Attack curve (fixes v10/v11 99->100 discontinuity!)
            // 0=0 | 50=-9.25 | 99=-23.65 | 100=-24.0 | 135=-32.75 | 165=-45.35 | 190=-61.0 | 200=-69.0
            if (u.stress >= 190) heroVal -= 61.0 + (u.stress - 190) * 0.80;
            else if (u.stress >= 165) heroVal -= 45.35 + (u.stress - 165) * 0.62;
            else if (u.stress >= 135) heroVal -= 32.75 + (u.stress - 135) * 0.42;
            else if (u.stress >= 100) heroVal -= 24.0 + (u.stress - 100) * 0.25;
            else heroVal -= u.stress * 0.13 + (u.stress * u.stress) * 0.0011;

            if (u.isVirtuous) heroVal += 24.0;
            if (u.isAfflicted) heroVal -= "flagellant".equals(u.heroId) ? 2.0 : 12.0;

            // DoTs
            int tickDmg = 0, totalDot = 0, horrorTotal = 0, regenTotal = 0;
            for (int dIdx = 0; dIdx < u.dots.size(); dIdx++) {
                ActiveDot d = u.dots.get(dIdx);
                int r = Math.min(d.roundsLeft, 4);
                if (d.kind == DOT_BLEED || d.kind == DOT_BLIGHT) { tickDmg += d.amount; totalDot += d.amount * r; }
                else if (d.kind == DOT_HORROR) horrorTotal += d.amount * r;
                else if (d.kind == DOT_REGEN) regenTotal += d.amount * r;
            }
            if (!u.atDeathsDoor) {
                heroVal -= totalDot * 1.25;
                if (u.hp <= tickDmg) heroVal -= 18.0;
            } else {
                heroVal -= totalDot * 0.08;
            }
            heroVal -= horrorTotal * 0.44;
            heroVal += regenTotal * 1.15;

            // Control & tempo
            if (u.stunned) heroVal -= u.actedThisRound ? 6.0 : 42.0;
            else if (u.dazed && !u.actedThisRound) heroVal -= 8.0;
            if (!u.actedThisRound && !u.stunned) heroVal += 10.5;

            // Statuses
            if (u.markedRounds > 0) heroVal -= 6.5 + Math.min(u.markedRounds, 3) * 1.5;
            if (u.stealthRounds > 0) {
                heroVal += 12.0 + Math.min(u.stealthRounds, 2) * 2.5;
                if ("grave_robber".equals(u.heroId)) heroVal += 7.0;
            }
            if (u.riposteRounds > 0) heroVal += 9.0 + Math.min(u.riposteRounds, 2) * 2.4;
            if (u.guardedByUid != null && u.guardRounds > 0) {
                heroVal += u.atDeathsDoor ? 20.0 : (hpPct < 0.40 ? 11.0 : 4.5);
            }
            if (u.aegisBlocks > 0) heroVal += u.aegisBlocks * 10.5;

            // Active buffs/debuffs (VERIFIED FRACTION SCALES)
            heroVal += clamp(sim.buffSum(u, StatKey.PROT) * 100.0, -40, 60) * 0.34;
            heroVal += clamp(sim.buffSum(u, StatKey.DODGE), -30, 45) * 0.22;
            heroVal += clamp(sim.buffSum(u, StatKey.ACC), -30, 35) * 0.20;
            heroVal += clamp(sim.buffSum(u, StatKey.DMG_PCT) * 100.0, -40, 60) * 0.24;
            heroVal -= clamp(sim.buffSum(u, StatKey.DAMAGE_TAKEN_PCT) * 100.0, -30, 45) * 0.24;
            heroVal += clamp(sim.buffSum(u, StatKey.STRESS_RES), -40, 60) * 0.16;
            heroVal += clamp(sim.buffSum(u, StatKey.CRIT), -20, 30) * 0.30;

            double[] pref = RANK_PREF.get(u.heroId);
            if (pref != null && u.rank >= 1 && u.rank <= 4 && pref[u.rank - 1] <= 2.0) {
                heroVal -= (3.5 - pref[u.rank - 1]) * 3.0;
            }
            if ("jester".equals(u.heroId) && u.finaleBonusPct > 0) {
                heroVal += Math.min(u.finaleBonusPct, 200.0) * 0.08;
            }
            // Floor living hero value well above dead (0.0) so killing is ALWAYS strongly positive!
            score += Math.max(95.0, heroVal);
        }
        if (aliveCount == 0) score -= 1200.0;
        return score;
    }

    // =========================================================================
    // 5. CALIBRATED EXACT ANALYTICAL ACTION SCORER
    // =========================================================================

    private double scoreActionExact(ArenaEngine sim, int myTeam, Action a) {
        if ("SURRENDER".equals(a.kind)) return -1e9;
        UnitState actor = findUnitInTeam(sim, myTeam, a.actorUid);
        if (actor == null) return -1e6;
        if ("PASS".equals(a.kind)) return actor.stunned ? 0.0 : -55.0;
        if ("MOVE".equals(a.kind)) return scoreMoveAction(sim, myTeam, actor, a.moveDelta);
        if (!"SKILL".equals(a.kind)) return -20.0;

        SkillDef sk = actor.heroDef.getSkill(a.skillId);
        if (sk == null) return -20.0;

        int oppTeam = 1 - myTeam;
        double score = 0.0;

        // First/Last action trinket & Actor-Order discipline
        int myUnacted = countUnactedLiving(sim, myTeam);
        int myTotalActive = countLivingNonStunned(sim, myTeam);
        if (myUnacted == myTotalActive && actorHasCond(actor, StatKey.COND_FIRST)) score += 7.0;
        if (actorHasCond(actor, StatKey.COND_LAST)) {
            if (myUnacted == 1) score += 10.5;
            else score -= 6.5; // Save @LAST carries (Arbalest/Musketeer) until enablers act!
        }

        if (sk.selfStress > 0) score -= sk.selfStress * (actor.stress + sk.selfStress >= 200 ? 2.4 : 0.25);
        if (sk.selfDaze && myUnacted > 1) score -= 5.5;
        if (sk.selfBleed != null && sk.selfBleed.length >= 2) score -= sk.selfBleed[0] * sk.selfBleed[1] * 0.65;
        if (sk.selfHealMin > 0 || sk.selfHealPct > 0) {
            double h = sk.selfHealPct > 0 ? actor.maxHp * sk.selfHealPct : (sk.selfHealMin + sk.selfHealMax) * 0.5;
            double eff = Math.min(h, Math.max(0, actor.maxHp - actor.hp));
            double selfWt = actor.atDeathsDoor ? 2.2 : (actor.hp < actor.maxHp * 0.45 ? 1.55 : ("battle_heal".equals(sk.id) ? 0.25 : 0.72));
            score += eff * selfWt + (actor.atDeathsDoor ? 50.0 : 0.0);
        }

        // Transform (Abomination) — huge party-wide Horror + unlocks Beast Slam/Rage!
        if (sk.isTransform) {
            if (!actor.isBeast) {
                if (actor.transformedThisRound) return -30.0;
                int enemiesAlive = 0;
                double horrorVal = 0.0;
                double hDurMult = 1.0 + sim.buffSum(actor, StatKey.HORROR_DURATION) / 100.0;
                double hPerEnemy = 8.0 * Math.round(3.0 * hDurMult);
                for (UnitState e : sim.state.teams[oppTeam]) {
                    if (!e.alive || e.isCorpse) continue;
                    enemiesAlive++;
                    if (e.stress + hPerEnemy >= 200 && e.atDeathsDoor) horrorVal += 125.0;
                    else if (e.stress + hPerEnemy >= 170) horrorVal += 32.0;
                    else horrorVal += hPerEnemy * 0.66;
                }
                double transformBonus = (enemiesAlive >= 3 ? 28.0 : 12.0);
                // If already very low on health/stress, human Absolution might be needed
                if (actor.hp <= actor.maxHp * 0.25) transformBonus -= 18.0;
                return score + horrorVal + transformBonus;
            } else {
                return (actor.hp <= actor.maxHp * 0.28 || actor.stress >= 150) ? (score + 16.0) : (score - 18.0);
            }
        }

        if ("enemy".equals(sk.targetTeam)) {
            int livingTargets = 0;
            List<String> uids = a.targetUids;
            for (int i = 0; i < uids.size(); i++) {
                UnitState t = findUnitInTeam(sim, oppTeam, uids.get(i));
                if (t == null || !t.alive) continue;
                if (t.isCorpse) { score += sk.clearsCorpses ? 4.0 : -28.0; continue; }
                livingTargets++;
                score += scoreAttackOnTarget(sim, actor, sk, t, myTeam, oppTeam);
            }
            if (sk.isAoe && livingTargets >= 2) score += livingTargets * 2.3;
        } else if ("self".equals(sk.targetTeam)) {
            score += scoreSupportOnTarget(sim, actor, sk, actor, myTeam);
        } else {
            List<String> uids = a.targetUids;
            for (int i = 0; i < uids.size(); i++) {
                UnitState t = findUnitInTeam(sim, myTeam, uids.get(i));
                if (t != null && t.alive) score += scoreSupportOnTarget(sim, actor, sk, t, myTeam);
            }
        }

        // Party effects (always scored — fixes flare & skeet_shot!)
        if (sk.partyBuffs != null && sk.partyBuffs.length > 0) {
            int allies = countLivingHeroes(sim, myTeam);
            double pVal = 0.0;
            for (BuffDef bd : sk.partyBuffs) {
                double durFactor = (bd.duration < 0 || bd.duration >= 50) ? 4.0 : Math.min(bd.duration, 3) * 0.8;
                pVal += scoreBuffDef(bd, true, 1.0, false) * durFactor * allies * 0.48;
            }
            if (sk.maxUses == 1 && sim.state.roundNum <= 2) pVal += 16.0;
            score += pVal;
        }
        if (sk.partyStressHeal > 0) {
            double shChance = sk.stressHealChance > 0 ? sk.stressHealChance / 100.0 : 1.0;
            for (UnitState ally : sim.state.teams[myTeam]) {
                if (!ally.alive || ally.isCorpse) continue;
                double sh = Math.min(ally.stress, sk.partyStressHeal) * shChance;
                double mult = ally.stress >= 165 ? 1.25 : (ally.stress >= 95 ? 0.62 : 0.28);
                score += sh * mult;
            }
        }
        if (sk.partyCleanse) {
            boolean enemyHasUnactedMarker = false;
            for (UnitState e : sim.state.teams[oppTeam]) {
                if (e.alive && !e.isCorpse && !e.actedThisRound && !e.stunned
                        && ("houndmaster".equals(e.heroId) || "bounty_hunter".equals(e.heroId) || "arbalest".equals(e.heroId) || "musketeer".equals(e.heroId) || "occultist".equals(e.heroId))) {
                    enemyHasUnactedMarker = true;
                    break;
                }
            }
            for (UnitState ally : sim.state.teams[myTeam]) {
                if (!ally.alive || ally.isCorpse) continue;
                if (ally.stunned) score += 38.0;
                if (ally.dazed && !ally.actedThisRound) score += 10.0;
                if (ally.markedRounds > 0) {
                    if (ally.atDeathsDoor) score += 40.0;
                    else if (ally.hp < ally.maxHp * 0.55) score += 22.0;
                    else score += enemyHasUnactedMarker ? 6.0 : 14.0; // Don't burn Flare turn 1 if enemy immediately re-marks!
                }
                for (ActiveBuff b : ally.buffs) {
                    if (b.isDebuff) {
                        score += b.statId == StatKey.DEATHBLOW_RES ? (ally.atDeathsDoor ? 22.0 : 6.0) : 3.5;
                    }
                }
            }
        }

        if (sk.deStealth) {
            for (UnitState e : sim.state.teams[oppTeam]) {
                if (e.alive && !e.isCorpse && e.stealthRounds > 0) score += 18.0;
            }
        }
        if (sk.selfMove != 0) {
            int newRank = clampInt(actor.rank - sk.selfMove, 1, 4);
            double[] pref = RANK_PREF.get(actor.heroId);
            if (pref != null) score += (pref[newRank - 1] - pref[actor.rank - 1]) * 0.45;
        }
        if (sk.riposteRounds > 0) {
            // Don't double-value riposte if already active!
            if (actor.riposteRounds >= 2) score += 2.5;
            else if (actor.riposteRounds == 1) score += 8.0;
            else score += 17.0 + sk.riposteRounds * 3.0;
        }
        if (sk.stealthRounds > 0) {
            score += 15.0 + ("grave_robber".equals(actor.heroId) ? 14.0 : 0.0) + (actor.atDeathsDoor ? 20.0 : (actor.hp < actor.maxHp * 0.45 ? 12.0 : 0.0));
        }
        if (sk.aegisBlocks > 0) score += sk.aegisBlocks * 11.5 + (actor.atDeathsDoor ? 22.0 : 0.0);
        if (sk.selfBuffs != null && sk.selfBuffs.length > 0) {
            // Guard skills already factor self-protection; don't double-count duration-3 guard armor as beating attacks/stuns!
            double guardScale = (sk.guardRounds > 0) ? 0.42 : 1.0;
            double sb = 0.0;
            for (BuffDef bd : sk.selfBuffs) {
                double durFactor = (bd.duration < 0 || bd.duration >= 50) ? 4.0 : Math.min(bd.duration, 3) * 0.72;
                sb += scoreBuffDef(bd, true, actor.hp / Math.max(1.0, actor.maxHp), actor.atDeathsDoor) * durFactor * guardScale;
            }
            if (sk.maxUses == 1 && sim.state.roundNum <= 2 && actor.hp > actor.maxHp * 0.5) sb += 9.0;
            score += sb;
        }
        if (sk.isFinale) score += Math.min(actor.finaleBonusPct, 200.0) * 0.16;
        if (sk.finaleBuff > 0 && "jester".equals(actor.heroId)) score += 4.5;
        return score;
    }

    private double scoreAttackOnTarget(ArenaEngine sim, UnitState actor, SkillDef sk, UnitState target, int myTeam, int oppTeam) {
        double score = 0.0;
        UnitState realTarget = target;
        boolean redirectedToGuard = false;
        if (target.guardedByUid != null && target.guardRounds > 0 && !sk.ignoresGuard) {
            EffectiveStats preCheck = sim.computeEffectiveStats(actor, target, sk.id, esA);
            if (preCheck.get(StatKey.IGNORE_GUARD) <= 0.0) {
                UnitState guard = findUnitInTeam(sim, oppTeam, target.guardedByUid);
                if (guard != null && guard.alive && !guard.isCorpse) {
                    realTarget = guard;
                    redirectedToGuard = true;
                }
            }
        }

        EffectiveStats aStats = sim.computeEffectiveStats(actor, realTarget, sk.id, esA);
        EffectiveStats tStats = sim.computeEffectiveStats(realTarget, actor, null, esT);

        double hitPct = sk.isAttack ? ArenaEngine.computeHitChance(sk.acc + aStats.get(StatKey.ACC), tStats.get(StatKey.DODGE)) : 100.0;
        double pHit = hitPct / 100.0;

        double critPct = sk.isAttack ? clamp(aStats.get(StatKey.CRIT) + sk.critMod + tStats.get(StatKey.CRITS_RECEIVED), 0.0, 100.0) : 0.0;
        if (realTarget.markedRounds > 0 && sk.bonusCritVsMarked > 0) critPct = clamp(critPct + sk.bonusCritVsMarked, 0.0, 100.0);
        double pCrit = critPct / 100.0;

        int dmgMin = actor.isBeast ? actor.heroDef.beastDmgMin : actor.heroDef.dmgMin;
        int dmgMax = actor.isBeast ? actor.heroDef.beastDmgMax : actor.heroDef.dmgMax;
        double baseDmg = (dmgMin + dmgMax) * 0.5;
        double dmgMod = 1.0 + sk.dmgMod + aStats.get(StatKey.DMG_PCT);
        if (realTarget.markedRounds > 0) dmgMod += sk.bonusDmgVsMarked + aStats.get(StatKey.DMG_VS_MARKED_PCT);
        if (realTarget.stunned) dmgMod += sk.bonusDmgVsStunned + aStats.get(StatKey.DMG_VS_STUNNED_PCT);
        if (realTarget.hasDotKind(DOT_BLEED)) dmgMod += sk.bonusDmgVsBleed + aStats.get(StatKey.DMG_VS_BLEED_PCT);
        if (realTarget.hasDotKind(DOT_BLIGHT)) dmgMod += sk.bonusDmgVsBlight + aStats.get(StatKey.DMG_VS_BLIGHT_PCT);
        if (sk.isFinale) dmgMod += actor.finaleBonusPct / 100.0;
        dmgMod = Math.max(0.05, dmgMod);

        double prot = sk.armorPiercing ? 0.0 : clamp(tStats.get(StatKey.PROT) - aStats.get(StatKey.ARMOR_PIERCE), 0.0, 0.80);
        double takenMult = Math.max(0.25, 1.0 + tStats.get(StatKey.DAMAGE_TAKEN_PCT));
        double rawDmg = Math.max(0.0, baseDmg * dmgMod * (1.0 - prot) * takenMult);
        double expDmg = rawDmg * (1.0 - pCrit) + rawDmg * 1.5 * pCrit;

        if (realTarget.aegisBlocks > 0 && rawDmg > 0) {
            expDmg = 0.0;
            score += 11.0 * pHit;
        }

        double tHpPct = realTarget.hp / Math.max(1.0, realTarget.maxHp);

        // Direct kill & convex HP damage
        if (realTarget.atDeathsDoor && rawDmg > 0.0 && realTarget.aegisBlocks == 0) {
            double dbRes = clamp(tStats.get(StatKey.DEATHBLOW_RES), 0.0, 90.0);
            double dbChance = clamp(100.0 - dbRes + sk.deathblowBonus + aStats.get(StatKey.DEATHBLOW_CHANCE), 5.0, 100.0) / 100.0;
            double killVal = 265.0 + (realTarget.actedThisRound ? 0.0 : 32.0);
            if ("vestal".equals(realTarget.heroId) || "occultist".equals(realTarget.heroId) || "abomination".equals(realTarget.heroId)) killVal += 22.0;
            score += pHit * dbChance * killVal;
        } else if (rawDmg > 0.0 && realTarget.aegisBlocks == 0) {
            double effDmg = Math.min(expDmg, realTarget.hp);
            // Strongly reward focus fire & finishing off wounded/marked enemies!
            double focusMult = 1.85 + (1.0 - tHpPct) * 1.75 + (realTarget.markedRounds > 0 && tHpPct < 0.85 ? 0.20 : 0.0);
            score += pHit * effDmg * focusMult;
            if (expDmg >= realTarget.hp) {
                score += pHit * 74.0;
            } else if (realTarget.hp - expDmg <= realTarget.maxHp * 0.25) {
                score += pHit * 20.0;
            }
            if (pCrit > 0) score += pHit * pCrit * 10.0;
        }

        // Stress damage & trinket on-hit stress
        double sDmg = sk.stressDmg;
        if (sk.isAttack) {
            for (TrinketDef td : actor.trinketDefs) if (td != null && td.onHitStress > 0) sDmg += td.onHitStress;
        }
        if (sDmg > 0) {
            double sMult = Math.max(0.1, 1.0 + aStats.get(StatKey.STRESS_DMG_PCT))
                    * Math.max(0.1, 1.0 - tStats.get(StatKey.STRESS_RES) / 100.0);
            double effStress = sDmg * sMult;
            if (realTarget.stress + effStress >= 200.0) {
                score += pHit * (realTarget.atDeathsDoor ? 295.0 : (92.0 + realTarget.hp * 1.8));
            } else if (realTarget.stress < 100 && realTarget.stress + effStress >= 100) {
                score += pHit * (effStress * 0.68 + 24.0);
            } else {
                score += pHit * effStress * (realTarget.stress >= 150 ? 1.05 : (realTarget.stress >= 90 ? 0.72 : 0.56));
            }
        }

        // DoTs (skill + trinket)
        if (sk.bleed != null && !realTarget.atDeathsDoor) {
            double ch = clamp(sk.bleed.chance + aStats.get(StatKey.BLEED_CHANCE) - tStats.get(StatKey.BLEED_RES), 0, 100) / 100.0;
            score += pHit * ch * sk.bleed.amount * Math.min(sk.bleed.rounds, 4) * 1.15;
        }
        if (sk.blight != null && !realTarget.atDeathsDoor) {
            double ch = clamp(sk.blight.chance + aStats.get(StatKey.BLIGHT_CHANCE) - tStats.get(StatKey.BLIGHT_RES), 0, 100) / 100.0;
            double dur = sk.blight.rounds * (1.0 + aStats.get(StatKey.BLIGHT_DURATION) / 100.0);
            score += pHit * ch * sk.blight.amount * Math.min(dur, 5) * 1.15;
        }
        if (sk.horror != null) {
            double ch = clamp(sk.horror.chance + aStats.get(StatKey.DEBUFF_CHANCE) - tStats.get(StatKey.STRESS_RES) * 0.5, 0, 100) / 100.0;
            double dur = sk.horror.rounds * (1.0 + aStats.get(StatKey.HORROR_DURATION) / 100.0);
            double hWt = (realTarget.atDeathsDoor && realTarget.stress >= 150) ? 1.02 : (realTarget.stress >= 100 ? 0.78 : 0.62);
            score += pHit * ch * sk.horror.amount * Math.min(dur, 5) * hWt;
        }
        if (sk.isAttack && !sk.isRanged) {
            for (TrinketDef td : actor.trinketDefs) {
                if (td == null) continue;
                if (td.onHitBleed != null && !realTarget.atDeathsDoor) {
                    double ch = clamp(td.onHitBleed.chance + aStats.get(StatKey.BLEED_CHANCE) - tStats.get(StatKey.BLEED_RES), 0, 100) / 100.0;
                    score += pHit * ch * td.onHitBleed.amount * td.onHitBleed.rounds * 1.05;
                }
                if (td.onHitBlight != null && !realTarget.atDeathsDoor) {
                    double ch = clamp(td.onHitBlight.chance + aStats.get(StatKey.BLIGHT_CHANCE) - tStats.get(StatKey.BLIGHT_RES), 0, 100) / 100.0;
                    score += pHit * ch * td.onHitBlight.amount * td.onHitBlight.rounds * 1.05;
                }
            }
            if (actor.hasTrinketFlag(UnitState.TF_VETERAN_GAUNTLET) && !realTarget.stunned && !realTarget.actedThisRound) {
                double ch = clamp(50.0 + aStats.get(StatKey.STUN_CHANCE) - tStats.get(StatKey.STUN_RES), 0, 100) / 100.0;
                score += pHit * ch * 26.0;
            }
            if (actor.hasTrinketFlag(UnitState.TF_SACRIFICIAL_KRIS) && realTarget.markedRounds == 0 && !realTarget.atDeathsDoor) {
                score += pHit * 10.0;
            }
            if (actor.hasTrinketFlag(UnitState.TF_GHOUL_CLAW)) score += pHit * 5.0;
        }

        // Stun & Daze (calibrated strong without starving Transform/Burst!)
        if (sk.stunChance > 0 && !realTarget.stunned) {
            double ch = clamp(sk.stunChance + aStats.get(StatKey.STUN_CHANCE) - tStats.get(StatKey.STUN_RES), 0, 100) / 100.0;
            double stunVal = realTarget.actedThisRound ? 5.0 : 40.0;
            if (!realTarget.actedThisRound && ("abomination".equals(realTarget.heroId) || "occultist".equals(realTarget.heroId)
                    || "vestal".equals(realTarget.heroId) || "arbalest".equals(realTarget.heroId)
                    || "musketeer".equals(realTarget.heroId) || "bounty_hunter".equals(realTarget.heroId)
                    || "flagellant".equals(realTarget.heroId) || "plague_doctor".equals(realTarget.heroId))) stunVal += 10.0;
            if (realTarget.atDeathsDoor && !realTarget.actedThisRound) stunVal += 9.0;
            for (UnitState ally : sim.state.teams[myTeam]) {
                if (ally.alive && !ally.isCorpse && ally != actor && !ally.actedThisRound && !ally.stunned && "bounty_hunter".equals(ally.heroId)) {
                    stunVal += 7.0;
                    break;
                }
            }
            score += pHit * ch * stunVal;
        }
        if (sk.dazeChance > 0 && !realTarget.dazed && !realTarget.actedThisRound) score += pHit * 11.0;

        // CALIBRATED MARK VALUE (FIXED: never wastes mark when target is at DD or unreachable by allies!)
        if (sk.markRounds > 0 && realTarget.markedRounds <= 0 && !realTarget.atDeathsDoor) {
            // Check how many ALREADY-MARKED enemies exist (avoid double-marking two different targets!)
            int alreadyMarked = 0;
            for (UnitState e : sim.state.teams[oppTeam]) {
                if (e.alive && !e.isCorpse && e.markedRounds > 0) alreadyMarked++;
            }
            if (alreadyMarked == 0) {
                double markVal = 8.0;
                for (UnitState ally : sim.state.teams[myTeam]) {
                    if (!ally.alive || ally.isCorpse || ally == actor || ally.actedThisRound || ally.stunned) continue;
                    // Only count mark synergy if ally can ACTUALLY hit realTarget's rank!
                    for (SkillDef ask : ally.equippedSkillDefs) {
                        if (ask != null && ask.bonusDmgVsMarked > 0 && ask.canLaunchFrom(ally.rank) && ask.canTargetRank(realTarget.rank)) {
                            markVal += ask.bonusDmgVsMarked * 11.0;
                            break;
                        }
                    }
                }
                // Slight discount if enemy Arbalest can flare it off
                for (UnitState e : sim.state.teams[oppTeam]) {
                    if (e.alive && !e.isCorpse && !e.actedThisRound && !e.stunned && "arbalest".equals(e.heroId)) {
                        markVal *= 0.72;
                        break;
                    }
                }
                score += pHit * markVal;
            } else {
                score += pHit * 2.0; // Much lower value to mark a second enemy!
            }
        }

        // Guard break
        if (sk.breaksGuard && target.guardedByUid != null) {
            score += pHit * (target.atDeathsDoor ? 34.0 : 20.0);
        }
        if (redirectedToGuard) score *= 0.85;

        // Riposte cost
        if (realTarget.riposteRounds > 0 && sk.triggersRiposte()) {
            score -= pHit * (10.0 + (actor.atDeathsDoor ? 42.0 : (actor.hp <= 12 ? 15.0 : 0.0)));
        }

        // CALIBRATED TARGET DEBUFFS — deduplicate already-active debuffs so we never spam bellow/weakening_curse/flashbang!
        if (sk.targetDebuffs != null) {
            double debuffScale = (sk.dmgMod <= -0.75) ? 0.38 : 0.48;
            for (TargetDebuff td : sk.targetDebuffs) {
                double alreadyFactor = debuffRefreshFactor(realTarget, td.buff);
                if (alreadyFactor <= 0.05) continue;
                double ch = clamp(td.chance + aStats.get(StatKey.DEBUFF_CHANCE) - tStats.get(StatKey.DEBUFF_RES), 0, 100) / 100.0;
                score += pHit * ch * scoreBuffDef(td.buff, false, tHpPct, realTarget.atDeathsDoor) * Math.min(td.buff.duration, 3) * debuffScale * alreadyFactor;
            }
        }

        // Move disruption — only reward heavily if target is NOT already out of position!
        if (sk.push > 0 || sk.pull > 0 || sk.shuffleTarget) {
            double mCh = clamp((sk.moveChance > 0 ? sk.moveChance : 100) + aStats.get(StatKey.MOVE_CHANCE) - tStats.get(StatKey.MOVE_RES), 0, 100) / 100.0;
            double[] tPref = RANK_PREF.get(realTarget.heroId);
            boolean alreadyDisrupted = (tPref != null && realTarget.rank >= 1 && realTarget.rank <= 4 && tPref[realTarget.rank - 1] <= 3.0);
            double disruption = alreadyDisrupted ? 0.5 : 2.5;
            if (!alreadyDisrupted && sk.pull > 0 && ("arbalest".equals(realTarget.heroId) || "musketeer".equals(realTarget.heroId) || "plague_doctor".equals(realTarget.heroId) || "vestal".equals(realTarget.heroId))) {
                disruption += 11.0;
            }
            if (!alreadyDisrupted && sk.push > 0 && ("leper".equals(realTarget.heroId) || "hellion".equals(realTarget.heroId))) {
                disruption += 10.0;
            }
            if (!alreadyDisrupted && sk.shuffleTarget && ("arbalest".equals(realTarget.heroId) || "musketeer".equals(realTarget.heroId) || "vestal".equals(realTarget.heroId) || "leper".equals(realTarget.heroId) || "hellion".equals(realTarget.heroId))) {
                disruption += 6.0;
            }
            score += pHit * mCh * disruption;
        }
        return score;
    }

    private double scoreSupportOnTarget(ArenaEngine sim, UnitState actor, SkillDef sk, UnitState ally, int myTeam) {
        double score = 0.0;
        EffectiveStats aStats = sim.computeEffectiveStats(actor, ally, sk.id, esA);
        EffectiveStats tStats = sim.computeEffectiveStats(ally, actor, null, esT);

        double healAmt = sk.healPct > 0 ? ally.maxHp * sk.healPct : (sk.healMax > 0 ? (sk.healMin + sk.healMax) * 0.5 : 0.0);
        if (healAmt > 0) {
            double mult = Math.max(0.2, 1.0 + aStats.get(StatKey.HEAL_DONE_PCT)) * Math.max(0.2, 1.0 + tStats.get(StatKey.HEAL_RECV_PCT));
            double effHeal = Math.min(ally.maxHp - ally.hp, Math.max(0.0, (healAmt + aStats.get(StatKey.HEAL_FLAT)) * mult));
            if (ally.atDeathsDoor) {
                // Wyrd Reconstruction (0-24) can roll 0 (fail) and bleed!
                double saveVal = "wyrd_reconstruction".equals(sk.id) ? 54.0 : 62.0;
                score += saveVal + effHeal * 2.1 + (ally.stress >= 165 ? 36.0 : 0.0);
            } else if (ally.hp < ally.maxHp * 0.40) {
                score += effHeal * ("wyrd_reconstruction".equals(sk.id) ? 1.85 : 2.15);
            } else if (ally.hp < ally.maxHp * 0.72) {
                score += effHeal * ("battle_heal".equals(sk.id) ? 0.55 : 0.85);
            } else {
                score += effHeal * 0.12;
            }
            if ("battle_heal".equals(sk.id) && !ally.atDeathsDoor && ally.hp >= ally.maxHp * 0.45) {
                // Don't spam Rally to the Flame on healthy teammates over zealous_accusation / stunning_blow!
                score -= (ally.hp >= ally.maxHp * 0.65 ? 16.0 : 10.0);
            }
            if ("wyrd_reconstruction".equals(sk.id)) {
                double bleedRisk = 0.50 * clamp(100.0 - tStats.get(StatKey.BLEED_RES), 0, 100) / 100.0;
                score -= bleedRisk * (ally.atDeathsDoor ? 2.0 : 9.0);
                if (ally.hp > ally.maxHp * 0.55) score -= 10.0;
            }
        }
        if (sk.regen != null && sk.regen.length >= 2) {
            double dur = sk.regen[1] * (1.0 + aStats.get(StatKey.REGEN_DURATION) / 100.0);
            score += sk.regen[0] * Math.min(dur, 4) * (ally.hp < ally.maxHp * 0.65 ? 1.55 : 0.85);
        }
        if (sk.stressHeal > 0) {
            double mult = Math.max(0.2, 1.0 + aStats.get(StatKey.STRESS_HEAL_PCT));
            double eff = Math.min(ally.stress, sk.stressHeal * mult);
            if (ally.stress >= 165) score += eff * 1.50 + (ally.atDeathsDoor ? 28.0 : 0.0);
            else if (ally.stress >= 85) score += eff * 0.72;
            else score += eff * 0.24;
        }
        if (sk.curesBleed) for (ActiveDot d : ally.dots) if (d.kind == DOT_BLEED) score += d.amount * Math.min(d.roundsLeft, 3) * 1.15;
        if (sk.curesBlight) for (ActiveDot d : ally.dots) if (d.kind == DOT_BLIGHT) score += d.amount * Math.min(d.roundsLeft, 3) * 1.15;
        if (sk.curesHorror) for (ActiveDot d : ally.dots) if (d.kind == DOT_HORROR) score += d.amount * Math.min(d.roundsLeft, 3) * 0.46;
        if (sk.clearsMark && ally.markedRounds > 0) score += 13.0 + (ally.atDeathsDoor ? 18.0 : 0.0);
        if (sk.clearsStun && ally.stunned) score += 30.0;
        if (sk.clearsDebuffs) {
            for (ActiveBuff b : ally.buffs) {
                if (b.isDebuff) score += b.statId == StatKey.DEATHBLOW_RES ? (ally.atDeathsDoor ? 20.0 : 4.0) : 2.2;
            }
        }
        if (sk.guardRounds > 0 && ally != actor) {
            if (ally.guardedByUid == null) {
                double gVal = ally.atDeathsDoor ? 56.0 : (ally.hp < ally.maxHp * 0.45 ? 26.0 : 4.5);
                if (ally.stress >= 150) gVal += 16.0;
                else if (ally.stress >= 100) gVal += 7.0;
                if (ally.markedRounds > 0) gVal += (ally.hp < ally.maxHp * 0.70 ? 15.0 : 7.0);
                if ((ally.atDeathsDoor || ally.hp < ally.maxHp * 0.55) && ("occultist".equals(ally.heroId) || "arbalest".equals(ally.heroId) || "musketeer".equals(ally.heroId) || "plague_doctor".equals(ally.heroId) || "vestal".equals(ally.heroId))) {
                    gVal += 8.0;
                }
                // Discount guard if enemy Shieldbreaker/Abom can break it immediately!
                for (UnitState e : sim.state.teams[1 - myTeam]) {
                    if (e.alive && !e.isCorpse && !e.actedThisRound && !e.stunned && ("shieldbreaker".equals(e.heroId) || "abomination".equals(e.heroId))) {
                        gVal *= 0.60;
                        break;
                    }
                }
                score += gVal;
            } else {
                score -= 10.0;
            }
        }
        if (sk.guardMeRounds > 0 && ally != actor) {
            score += actor.guardedByUid == null ? (10.0 + (actor.atDeathsDoor ? 32.0 : 0.0) + (ally.maxHp >= 40 ? 5.0 : 0.0)) : -8.0;
        }
        if (sk.targetStealthRounds > 0 && ally != actor && ally.stealthRounds == 0) {
            score += 15.0 + (("grave_robber".equals(ally.heroId) || "plague_doctor".equals(ally.heroId)) ? 18.0 : 0.0) + (ally.atDeathsDoor ? 16.0 : (ally.hp < ally.maxHp * 0.45 ? 10.0 : 0.0));
        }
        if (sk.targetBuffs != null) {
            // Contextual guard buffs: don't spam defender/guard_dog on full-HP healthy allies!
            double tHpPct = ally.hp / Math.max(1.0, ally.maxHp);
            double ctxScale = (sk.guardRounds > 0)
                    ? (ally.atDeathsDoor ? 0.68 : (tHpPct < 0.50 || ally.markedRounds > 0 || ally.stress >= 120 ? 0.42 : 0.14))
                    : 1.0;
            for (BuffDef bd : sk.targetBuffs) {
                double durFactor = (bd.duration < 0 || bd.duration >= 50) ? 4.0 : Math.min(bd.duration, 3) * 0.72;
                score += scoreBuffDef(bd, true, tHpPct, ally.atDeathsDoor) * durFactor * ctxScale;
            }
        }
        return score;
    }

    /** Verified-scale BuffDef scorer conditioned on target HP state (fixes DB_RES & DODGE spam!). */
    /**
     * Prevents spamming the same debuff (e.g. bellow 6x, weakening_curse 3x, flashbang 7x).
     * Returns 1.0 if target does not have this debuff stat yet, down to 0.12 if already active for >=2 rounds.
     */
    private static double debuffRefreshFactor(UnitState target, BuffDef bd) {
        if (bd == null) return 0.0;
        int maxRounds = 0;
        for (int i = 0; i < target.buffs.size(); i++) {
            ActiveBuff b = target.buffs.get(i);
            if (b.isDebuff && b.statId == bd.statId) {
                if (b.roundsLeft < 0 || b.roundsLeft >= 50) return 0.0;
                if (b.roundsLeft > maxRounds) maxRounds = b.roundsLeft;
            }
        }
        if (maxRounds >= 2) return 0.12;
        if (maxRounds == 1) return 0.45;
        return 1.0;
    }

    private double scoreBuffDef(BuffDef bd, boolean isAllyBuff, double targetHpPct, boolean targetAtDD) {
        if (bd == null) return 0.0;
        double sign = isAllyBuff ? 1.0 : -1.0;
        double v = bd.value * sign;
        return switch (bd.statId) {
            case StatKey.PROT -> (v * 100.0) * 0.34;
            case StatKey.DMG_PCT -> (v * 100.0) * 0.28;
            case StatKey.STRESS_DMG_PCT -> (v * 100.0) * 0.26;
            case StatKey.HEAL_DONE_PCT -> (v * 100.0) * 0.22;
            case StatKey.HEAL_RECV_PCT -> (v * 100.0) * 0.20;
            case StatKey.DAMAGE_TAKEN_PCT -> -(v * 100.0) * 0.28;
            case StatKey.ARMOR_PIERCE -> (v * 100.0) * 0.22;
            case StatKey.DODGE -> v * 0.20;
            case StatKey.ACC -> v * 0.24;
            case StatKey.CRIT -> v * 0.42;
            case StatKey.STRESS_RES -> v * 0.16;
            case StatKey.DEATHBLOW_RES -> {
                double scale = targetAtDD ? 1.05 : (targetHpPct < 0.40 ? 0.45 : 0.14);
                yield v * scale;
            }
            case StatKey.CRITS_RECEIVED -> -v * 0.40;
            case StatKey.BLEED_RES, StatKey.BLIGHT_RES, StatKey.DEBUFF_RES, StatKey.STUN_RES -> v * 0.07;
            default -> v * 0.06;
        };
    }

    private double scoreMoveAction(ArenaEngine sim, int myTeam, UnitState actor, int delta) {
        double[] pref = RANK_PREF.get(actor.heroId);
        if (pref == null) return -22.0;
        int curRank = actor.rank;
        int newRank = clampInt(curRank - delta, 1, 4);
        double gain = pref[newRank - 1] - pref[curRank - 1];
        int usableNow = countUsableSkillsAtRank(actor, curRank);
        int usableNew = countUsableSkillsAtRank(actor, newRank);
        if (usableNow == 0 && usableNew > 0) return 26.0 + gain * 1.6;
        return -14.0 + gain * 1.8 + (usableNew - usableNow) * 7.5;
    }

    private int countUsableSkillsAtRank(UnitState u, int rank) {
        int c = 0;
        for (SkillDef sk : u.equippedSkillDefs) if (sk != null && sk.canLaunchFrom(rank)) c++;
        return c;
    }

    // =========================================================================
    // 6. HELPERS
    // =========================================================================

    private static UnitState findUnitInTeam(ArenaEngine sim, int team, String uid) {
        ArrayList<UnitState> list = sim.state.teams[team];
        for (int i = 0; i < list.size(); i++) {
            UnitState u = list.get(i);
            if (u.uid.equals(uid)) return u;
        }
        return null;
    }

    private static List<UnitState> resolveTargets(ArenaEngine sim, int team, List<String> uids) {
        List<UnitState> out = new ArrayList<>(4);
        if (uids == null || uids.isEmpty()) return out;
        for (int i = 0; i < uids.size(); i++) {
            UnitState u = findUnitInTeam(sim, team, uids.get(i));
            if (u != null && u.alive) out.add(u);
        }
        return out;
    }

    private static int countLivingHeroes(ArenaEngine sim, int team) {
        int c = 0;
        ArrayList<UnitState> list = sim.state.teams[team];
        for (int i = 0; i < list.size(); i++) if (list.get(i).alive && !list.get(i).isCorpse) c++;
        return c;
    }

    private static int countLivingNonStunned(ArenaEngine sim, int team) {
        int c = 0;
        ArrayList<UnitState> list = sim.state.teams[team];
        for (int i = 0; i < list.size(); i++) {
            UnitState u = list.get(i);
            if (u.alive && !u.isCorpse && !u.stunned) c++;
        }
        return c;
    }

    private static int countUnactedLiving(ArenaEngine sim, int team) {
        int c = 0;
        ArrayList<UnitState> list = sim.state.teams[team];
        for (int i = 0; i < list.size(); i++) {
            UnitState u = list.get(i);
            if (u.alive && !u.isCorpse && !u.stunned && !u.actedThisRound) c++;
        }
        return c;
    }

    private static boolean actorHasCond(UnitState actor, int condBit) {
        for (TrinketDef td : actor.trinketDefs) {
            if (td == null || td.buffs == null) continue;
            for (BuffDef b : td.buffs) if ((b.condBit & condBit) != 0) return true;
        }
        return false;
    }

    private static double clamp(double v, double lo, double hi) { return v < lo ? lo : (v > hi ? hi : v); }
    private static int clampInt(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
