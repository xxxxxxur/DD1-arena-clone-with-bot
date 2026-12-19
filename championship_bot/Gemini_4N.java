package championship_bot;

import com.circus.bot.AbstractBot;
import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBot;
import com.circus.championship.DraftState.DraftSnapshot;
import com.circus.engine.ArenaEngine;
import com.circus.engine.ChanceOracle;
import com.circus.engine.EffectiveStats;
import com.circus.engine.GameData;
import com.circus.engine.Models;
import com.circus.engine.Models.*;
import com.circus.engine.StatKey;

import java.util.*;

/**
 * Championship Bot — v4 Combat Search Engine
 * 1) Exact 16-Sample Deduplicated Root Expectimax (zero root clairvoyance, 6.25% prob resolution)
 * 2) 4-World Ply-Invariant Orthogonal Latin-Square Alpha-Beta Continuation (zero ply-sniping, zero 50% cliff, full TT reuse)
 * 3) Rich Capped-Stat Butcher's Circus Evaluation (lethal threat, focus fire, rank fitness, charge economy, stalemate awareness)
 */
public class Gemini_4N extends AbstractBot implements ChampionshipBot {
    private static final long SOFT_BUDGET_NANOS = 185_000_000L; // 185ms soft deadline (65ms safety margin for 250ms hard cap)
    private static final int MAX_DEPTH = 8;
    private static final int ROOT_SAMPLES = 16;
    private static final int CONT_WORLDS = 4;

    // Transposition Table (fixed size, zero GC per move)
    private static final int TT_SIZE = 1 << 16; // 65536 entries
    private static final int TT_MASK = TT_SIZE - 1;
    private static final byte TT_EXACT = 1;
    private static final byte TT_LOWER = 2;
    private static final byte TT_UPPER = 3;

    private final long[] ttKey = new long[TT_SIZE];
    private final double[] ttVal = new double[TT_SIZE];
    private final int[] ttBestMove = new int[TT_SIZE];
    private final byte[] ttDepth = new byte[TT_SIZE];
    private final byte[] ttFlag = new byte[TT_SIZE];
    private final int[] ttGen = new int[TT_SIZE];
    private int searchGen = 0;

    private final ArenaEngine.SearchScratch[] scratches = new ArenaEngine.SearchScratch[MAX_DEPTH + 4];
    private final EffectiveStats evalEff = new EffectiveStats();
    private final StratifiedSampleOracle sampleOracle = new StratifiedSampleOracle();
    private final LatinContinuationOracle contOracle = new LatinContinuationOracle();

    // Run worlds in exact antithetic pairs: (0, 3) first, then (1, 2)!
    // Pair (0, 3) is already 100% antithetically balanced (mean 0.500 on every EventKind), so committing >=2 worlds is zero-bias!
    private static final int[] WORLD_ORDER = {0, 3, 1, 2};
    private static final long[] WORLD_SALTS = {
            0x9E3779B97F4A7C15L,
            0xBF58476D1CE4E5B9L,
            0x94D049BB133111EBL,
            0x517CC1B727220A95L
    };

    private long deadlineNanos;
    private boolean timeUp;
    private int nodeCount;

    private static final Map<String, Double> HERO_VALUE_MULT = Map.ofEntries(
            Map.entry("antiquarian", 1.10),
            Map.entry("vestal", 1.10),
            Map.entry("flagellant", 1.09),
            Map.entry("man_at_arms", 1.07),
            Map.entry("houndmaster", 1.06),
            Map.entry("crusader", 1.05),
            Map.entry("grave_robber", 1.06),
            Map.entry("highwayman", 1.05),
            Map.entry("shieldbreaker", 1.04),
            Map.entry("bounty_hunter", 1.04),
            Map.entry("arbalest", 1.04),
            Map.entry("musketeer", 1.04),
            Map.entry("occultist", 1.03),
            Map.entry("plague_doctor", 1.03),
            Map.entry("abomination", 1.03),
            Map.entry("hellion", 1.02),
            Map.entry("jester", 1.02),
            Map.entry("leper", 1.00)
    );

    public Gemini_4N(BotContext ctx) {
        super(ctx);
        initScratches();
    }

    public Gemini_4N() {
        super("Gemini_4N", (String) null);
        initScratches();
    }

    private void initScratches() {
        for (int i = 0; i < scratches.length; i++) {
            scratches[i] = new ArenaEngine.SearchScratch();
        }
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

    // ==================== BO3 FEARLESS DRAFT & DYNAMIC LOADOUT ====================

    private static final class CompTemplate {
        final String name;
        final String[] heroes;      // 4 heroes
        final String p1;            // Preferred P1 (protected from B1 ban)
        final String p2;            // Preferred P2 (self-locked next game; P3 stays unlocked!)
        final double baseScore;     // Empirically calibrated strength
        final boolean isDodgeStall;
        final boolean isAntiDodge;
        final boolean isAntiStress;
        final boolean isBurst;

        CompTemplate(String name, String[] heroes, String p1, String p2, double baseScore,
                     boolean isDodgeStall, boolean isAntiDodge, boolean isAntiStress, boolean isBurst) {
            this.name = name;
            this.heroes = heroes;
            this.p1 = p1;
            this.p2 = p2;
            this.baseScore = baseScore;
            this.isDodgeStall = isDodgeStall;
            this.isAntiDodge = isAntiDodge;
            this.isAntiStress = isAntiStress;
            this.isBurst = isBurst;
        }

        boolean contains(String h) {
            for (String x : heroes) if (x.equals(h)) return true;
            return false;
        }

        boolean allIn(Set<String> available) {
            for (String x : heroes) if (!available.contains(x)) return false;
            return true;
        }
    }

    // Empirically proven BO3 archetype library (calibrated specifically for Gemini_4N!)
    private static final List<CompTemplate> COMP_LIBRARY = List.of(
            // === GAME 1 S+ CORE (P1 = man_at_arms: 100% BAN-PROOF!) ===
            // S+ Tier #1 (85.7% WR vs meta, 68.75% WR vs @strong mirror; P3 = flagellant + houndmaster stay UNLOCKED!)
            new CompTemplate("ImmortalDodgeGuard",
                    new String[]{"man_at_arms", "flagellant", "houndmaster", "antiquarian"},
                    "man_at_arms", "antiquarian", 100.0, true, false, true, false),
            // S- Tier Ban-Pivot if flagellant is banned (76.7% WR in Tourney 1!)
            new CompTemplate("CrusaderDodgeWall",
                    new String[]{"crusader", "man_at_arms", "houndmaster", "antiquarian"},
                    "man_at_arms", "antiquarian", 93.0, true, false, true, false),
            // A+ Tier Ban-Pivot if antiquarian is banned (SB+GR+Vestal burst backed by Bolster+Defender!)
            new CompTemplate("MaaSbGrVestal",
                    new String[]{"man_at_arms", "shieldbreaker", "grave_robber", "vestal"},
                    "man_at_arms", "vestal", 90.5, false, true, true, true),
            // A+ Tier Ban-Pivot if antiquarian & sb/gr unavailable
            new CompTemplate("MaaFlagHmVestal",
                    new String[]{"man_at_arms", "flagellant", "houndmaster", "vestal"},
                    "man_at_arms", "vestal", 89.0, true, false, true, false),
            // A Tier Ban-Pivot if houndmaster is banned
            new CompTemplate("MaaCruFlagAntiq",
                    new String[]{"man_at_arms", "crusader", "flagellant", "antiquarian"},
                    "man_at_arms", "antiquarian", 88.0, true, false, true, false),

            // === GAME 2 S CORE (P1 = vestal: ZERO overlap with [man_at_arms, antiquarian], keeps abomination UNLOCKED for G3!) ===
            // S Tier #1 G2 (65.0% WR #1 with Gemini_4N! Keeps shieldbreaker, highwayman, abomination unlocked for G3!)
            new CompTemplate("RiposteDanceBurst",
                    new String[]{"shieldbreaker", "highwayman", "grave_robber", "vestal"},
                    "vestal", "grave_robber", 95.0, false, true, false, true),
            // S Tier #2 G2 (65.0% WR tied #1 with Gemini_4N! #1 counter to Dodge/Guard, keeps abomination unlocked for G3!)
            new CompTemplate("AntiDodgeMark",
                    new String[]{"shieldbreaker", "bounty_hunter", "arbalest", "vestal"},
                    "vestal", "shieldbreaker", 94.5, false, true, false, true),
            // S- Tier #3 G2 (60.0% WR with Gemini_4N! Instant pivot if shieldbreaker is banned!)
            new CompTemplate("AbomBhArbVestal",
                    new String[]{"abomination", "bounty_hunter", "arbalest", "vestal"},
                    "vestal", "abomination", 92.5, false, true, true, true),
            // A+ Tier Pivot if shieldbreaker & abomination unavailable (64.3% WR!)
            new CompTemplate("CruHwmGrVestal",
                    new String[]{"crusader", "highwayman", "grave_robber", "vestal"},
                    "vestal", "crusader", 88.5, false, true, true, true),
            // A Tier Pivot if highwayman banned from RiposteDance
            new CompTemplate("CruSbGrVestal",
                    new String[]{"crusader", "shieldbreaker", "grave_robber", "vestal"},
                    "vestal", "crusader", 86.0, false, true, true, true),

            // === GAME 3 A+ SPECIALISTS (ZERO overlap with [man_at_arms, antiquarian, vestal, grave_robber/shieldbreaker]!) ===
            // A+ Tier G3 #1 (60.7% WR! Unlocked whenever G2 uses RiposteDanceBurst or AntiDodgeMark!)
            new CompTemplate("AbomMarkGuard",
                    new String[]{"abomination", "bounty_hunter", "houndmaster", "arbalest"},
                    "abomination", "bounty_hunter", 89.5, false, true, true, true),
            // A+ Tier G3 #2 (Available whenever shieldbreaker wasn't locked in G2!)
            new CompTemplate("SbBhHmArb",
                    new String[]{"shieldbreaker", "bounty_hunter", "houndmaster", "arbalest"},
                    "shieldbreaker", "bounty_hunter", 87.5, false, true, true, true),
            // A Tier G3 Backup (Musketeer twin if arbalest banned!)
            new CompTemplate("AbomBhHmMusk",
                    new String[]{"abomination", "bounty_hunter", "houndmaster", "musketeer"},
                    "abomination", "musketeer", 86.0, false, true, true, true),
            // A Tier G3 Backup (if abomination & shieldbreaker unavailable)
            new CompTemplate("CruFlagOccGuard",
                    new String[]{"crusader", "flagellant", "houndmaster", "occultist"},
                    "crusader", "occultist", 84.5, false, false, true, false),
            // A Tier Backup (if man_at_arms locked & antiquarian still available)
            new CompTemplate("CruFlagAntiqHm",
                    new String[]{"crusader", "flagellant", "houndmaster", "antiquarian"},
                    "antiquarian", "crusader", 82.0, true, false, true, false),
            // A- Tier Backup (Game 3 backup if houndmaster banned)
            new CompTemplate("OccultHorrorControl",
                    new String[]{"crusader", "abomination", "occultist", "plague_doctor"},
                    "crusader", "plague_doctor", 81.0, false, false, true, false),
            // A- Tier Backup (Double Sniper Mark)
            new CompTemplate("CruBhMuskArb",
                    new String[]{"crusader", "bounty_hunter", "musketeer", "arbalest"},
                    "crusader", "musketeer", 80.0, false, true, true, true),
            // B+ Tier Backup (Flagellant + Mark)
            new CompTemplate("FlagBhHmArb",
                    new String[]{"flagellant", "bounty_hunter", "houndmaster", "arbalest"},
                    "bounty_hunter", "arbalest", 79.0, false, true, true, true)
    );

    private static final Map<String, Double> HERO_DRAFT_POWER = Map.ofEntries(
            Map.entry("antiquarian", 96.0),
            Map.entry("man_at_arms", 94.0),
            Map.entry("vestal", 92.0),
            Map.entry("flagellant", 90.0),
            Map.entry("houndmaster", 89.0),
            Map.entry("shieldbreaker", 87.0),
            Map.entry("grave_robber", 86.0),
            Map.entry("bounty_hunter", 85.0),
            Map.entry("arbalest", 84.0),
            Map.entry("crusader", 83.0),
            Map.entry("highwayman", 82.0),
            Map.entry("abomination", 81.0),
            Map.entry("occultist", 78.0),
            Map.entry("musketeer", 77.0),
            Map.entry("plague_doctor", 75.0),
            Map.entry("hellion", 73.0),
            Map.entry("jester", 68.0),
            Map.entry("leper", 65.0)
    );

    private static final Map<String, int[]> HERO_RANK_PREF = Map.ofEntries(
            // Scores for [Rank1, Rank2, Rank3, Rank4]
            Map.entry("man_at_arms",   new int[]{12, 10,  2, -14}),
            Map.entry("crusader",      new int[]{12, 10, -2, -12}),
            Map.entry("leper",         new int[]{14, 10, -25, -30}),
            Map.entry("hellion",       new int[]{14,  8, -12, -25}),
            Map.entry("flagellant",    new int[]{10, 13, -18, -25}),
            Map.entry("shieldbreaker", new int[]{12, 10,  5, -14}),
            Map.entry("abomination",   new int[]{10, 12,  6, -14}),
            Map.entry("bounty_hunter", new int[]{ 8, 12,  7, -14}),
            Map.entry("highwayman",    new int[]{ 7, 12,  9,  -4}),
            Map.entry("grave_robber",  new int[]{-8,  3, 12,  10}),
            Map.entry("houndmaster",   new int[]{-8,  4, 12,   9}),
            Map.entry("jester",        new int[]{-6,  5, 11,   9}),
            Map.entry("occultist",     new int[]{-10, 2, 10,  12}),
            Map.entry("plague_doctor", new int[]{-18, -4, 10, 13}),
            Map.entry("vestal",        new int[]{-20, -6, 10, 13}),
            Map.entry("arbalest",      new int[]{-22, -12, 10, 13}),
            Map.entry("musketeer",     new int[]{-22, -12, 10, 13}),
            Map.entry("antiquarian",   new int[]{-16, -4,  7, 13})
    );

    @Override
    public List<String> chooseDraftAction(DraftSnapshot snapshot, int seat, long seed) {
        List<String> legal = snapshot.legalHeroes();
        int need = snapshot.step().requiredCount;
        if (legal == null || legal.isEmpty() || need <= 0) {
            return List.of();
        }
        if (legal.size() <= need) {
            return new ArrayList<>(legal);
        }
        try {
            return chooseDraftActionSafe(snapshot, legal, need);
        } catch (Throwable t) {
            return new ArrayList<>(legal.subList(0, Math.min(need, legal.size())));
        }
    }

    private List<String> chooseDraftActionSafe(DraftSnapshot snapshot, List<String> legal, int need) {

        Set<String> legalSet = new HashSet<>(legal);
        List<String> myPicks = snapshot.myPicks();
        List<String> enemyPicks = snapshot.enemyPicks();
        Set<String> enemyLocks = new HashSet<>(snapshot.enemySelfLocks());
        Set<String> myLocks = new HashSet<>(snapshot.mySelfLocks());

        if (snapshot.step().isBan) {
            // B1: Ban 1 hero maximizing enemy disruption minus our own loss!
            String bestBan = chooseBestBan(legal, legalSet, myPicks, enemyPicks, myLocks, enemyLocks);
            return List.of(bestBan);
        }

        if (myPicks.isEmpty() && need == 1) {
            // P1: Pick 1 core hero
            String p1 = chooseP1(legal, legalSet, enemyLocks, myLocks, snapshot.seriesGame());
            return List.of(p1);
        }

        if (myPicks.size() == 1 && need == 1) {
            // P2: Pick 2nd core hero after seeing enemyP1 & B1 bans
            String p2 = chooseP2(legal, legalSet, myPicks.get(0), enemyPicks, enemyLocks);
            return List.of(p2);
        }

        // P3 (need == 2) or general fallback: pick best pair completing our 4-man comp + countering enemyP1 & enemyP2!
        if (need == 2) {
            return chooseP3Pair(legal, myPicks, enemyPicks);
        }

        // Generic fallback for any unexpected step size
        List<String> sorted = new ArrayList<>(legal);
        sorted.sort((a, b) -> Double.compare(
                HERO_DRAFT_POWER.getOrDefault(b, 70.0),
                HERO_DRAFT_POWER.getOrDefault(a, 70.0)));
        return new ArrayList<>(sorted.subList(0, need));
    }

    private double scoreCompAgainstEnemy(CompTemplate comp, List<String> enemyPicks, Set<String> enemyLocks) {
        double s = comp.baseScore;
        boolean enemyDodge = enemyPicks.contains("antiquarian") || enemyPicks.contains("man_at_arms") || enemyPicks.contains("houndmaster");
        boolean enemyStress = enemyPicks.contains("abomination") || enemyPicks.contains("plague_doctor")
                || enemyPicks.contains("occultist") || enemyPicks.contains("houndmaster");
        boolean enemyBurst = enemyPicks.contains("grave_robber") || enemyPicks.contains("highwayman")
                || enemyPicks.contains("bounty_hunter") || enemyPicks.contains("hellion");

        if (enemyDodge && comp.isAntiDodge) s += 8.5;
        if (enemyDodge && comp.isDodgeStall) s += 3.0; // ImmortalDodgeGuard wins the dodge mirror too!
        if (enemyStress && comp.isAntiStress) s += 6.5;
        if (enemyBurst && comp.isDodgeStall) s += 7.5; // Dodge stall crushes burst!

        // If enemy hasn't locked antiquarian yet in G2+, slight extra value for anti-dodge
        if (!enemyLocks.contains("antiquarian") && comp.isAntiDodge) {
            s += 2.0;
        }
        return s;
    }

    private String chooseP1(List<String> legal, Set<String> legalSet,
                            Set<String> enemyLocks, Set<String> myLocks, int seriesGame) {
        double bestScore = Double.NEGATIVE_INFINITY;
        String bestHero = null;

        for (CompTemplate comp : COMP_LIBRARY) {
            if (!comp.allIn(legalSet)) continue;
            double s = scoreCompAgainstEnemy(comp, Collections.emptyList(), enemyLocks);
            // In Game 1/2, slightly reward templates whose P1+P2 leave strong disjoint G2/G3 comps unlocked!
            if (seriesGame <= 2) {
                Set<String> futureAvail = new HashSet<>(legalSet);
                futureAvail.remove(comp.p1);
                futureAvail.remove(comp.p2);
                double bestFollowup = 0.0;
                for (CompTemplate next : COMP_LIBRARY) {
                    if (next.allIn(futureAvail) && next.baseScore > bestFollowup) {
                        bestFollowup = next.baseScore;
                    }
                }
                s += bestFollowup * 0.12;
            }
            if (s > bestScore && legalSet.contains(comp.p1)) {
                bestScore = s;
                bestHero = comp.p1;
            }
        }

        if (bestHero != null) return bestHero;

        // Fallback: highest power legal hero
        return legal.stream()
                .max(Comparator.comparingDouble(h -> HERO_DRAFT_POWER.getOrDefault(h, 70.0)))
                .orElse(legal.get(0));
    }

    private String chooseBestBan(List<String> legal, Set<String> legalSet,
                                 List<String> myPicks, List<String> enemyPicks,
                                 Set<String> myLocks, Set<String> enemyLocks) {
        String myP1 = myPicks.isEmpty() ? null : myPicks.get(0);
        String enemyP1 = enemyPicks.isEmpty() ? null : enemyPicks.get(0);

        // Compute our best ACTUALLY-FEASIBLE comp right now (excluding our self-locks!) so we NEVER ban our own core!
        Set<String> availWithMine = new HashSet<>(legalSet);
        availWithMine.removeAll(myLocks);
        availWithMine.addAll(myPicks);
        CompTemplate myTopComp = null;
        double myBaseBest = 55.0;
        for (CompTemplate comp : COMP_LIBRARY) {
            if (myP1 != null && !comp.contains(myP1)) continue;
            if (!comp.allIn(availWithMine)) continue;
            double s = scoreCompAgainstEnemy(comp, enemyPicks, enemyLocks);
            if (s > myBaseBest) {
                myBaseBest = s;
                myTopComp = comp;
            }
        }

        double bestBanScore = Double.NEGATIVE_INFINITY;
        String bestBan = legal.get(0);

        for (String h : legal) {
            double enemyHurt = 0.0;
            if (!enemyLocks.contains(h)) {
                enemyHurt += HERO_DRAFT_POWER.getOrDefault(h, 70.0) * 0.45;
                if (enemyP1 != null) {
                    for (CompTemplate comp : COMP_LIBRARY) {
                        if (comp.contains(enemyP1) && comp.contains(h)) {
                            boolean enemyCanBuild = true;
                            for (String m : comp.heroes) {
                                if (enemyLocks.contains(m)) { enemyCanBuild = false; break; }
                            }
                            if (enemyCanBuild) {
                                enemyHurt = Math.max(enemyHurt, comp.baseScore * 0.95);
                            }
                        }
                    }
                }
                if ("antiquarian".equals(myP1) || "man_at_arms".equals(myP1)) {
                    if ("shieldbreaker".equals(h)) enemyHurt += 22.0;
                    if ("arbalest".equals(h) || "bounty_hunter".equals(h)) enemyHurt += 10.0;
                } else if ("vestal".equals(myP1)) {
                    if ("antiquarian".equals(h)) enemyHurt += 28.0;
                    if ("man_at_arms".equals(h)) enemyHurt += 18.0;
                }
            }

            Set<String> withoutH = new HashSet<>(availWithMine);
            withoutH.remove(h);
            double myAfterBest = bestCompScoreFor(myP1, withoutH, enemyPicks, enemyLocks);
            double myLoss = Math.max(0.0, myBaseBest - myAfterBest);
            double selfCorePenalty = (myTopComp != null && myTopComp.contains(h)) ? 65.0 : 0.0;

            double net = enemyHurt - myLoss * 2.5 - selfCorePenalty;
            if (net > bestBanScore) {
                bestBanScore = net;
                bestBan = h;
            }
        }
        return bestBan;
    }

    private double bestCompScoreFor(String requiredHero, Set<String> avail,
                                    List<String> enemyPicks, Set<String> enemyLocks) {
        double best = 55.0;
        for (CompTemplate comp : COMP_LIBRARY) {
            if (requiredHero != null && !comp.contains(requiredHero)) continue;
            if (!comp.allIn(avail)) continue;
            double s = scoreCompAgainstEnemy(comp, enemyPicks, enemyLocks);
            if (s > best) best = s;
        }
        return best;
    }

    private String chooseP2(List<String> legal, Set<String> legalSet, String myP1,
                            List<String> enemyPicks, Set<String> enemyLocks) {
        Set<String> availWithMine = new HashSet<>(legalSet);
        availWithMine.add(myP1);

        double bestScore = Double.NEGATIVE_INFINITY;
        String bestP2 = null;

        for (CompTemplate comp : COMP_LIBRARY) {
            if (!comp.contains(myP1) || !comp.allIn(availWithMine)) continue;
            double s = scoreCompAgainstEnemy(comp, enemyPicks, enemyLocks);
            String candidateP2 = !comp.p2.equals(myP1) && legalSet.contains(comp.p2) ? comp.p2
                    : (!comp.p1.equals(myP1) && legalSet.contains(comp.p1) ? comp.p1 : null);
            if (candidateP2 == null) {
                for (String h : comp.heroes) {
                    if (!h.equals(myP1) && legalSet.contains(h)) { candidateP2 = h; break; }
                }
            }
            if (candidateP2 != null && s > bestScore) {
                bestScore = s;
                bestP2 = candidateP2;
            }
        }

        if (bestP2 != null) return bestP2;

        // Fallback: evaluate best legal P2 using general team synergy with myP1
        double bestFallback = Double.NEGATIVE_INFINITY;
        String fbHero = legal.get(0);
        for (String h : legal) {
            double sc = HERO_DRAFT_POWER.getOrDefault(h, 70.0);
            // Encourage complementary rank coverage
            int[] p1r = HERO_RANK_PREF.getOrDefault(myP1, new int[]{0, 0, 0, 0});
            int[] hr = HERO_RANK_PREF.getOrDefault(h, new int[]{0, 0, 0, 0});
            boolean p1Front = (p1r[0] + p1r[1]) > (p1r[2] + p1r[3]);
            boolean hFront = (hr[0] + hr[1]) > (hr[2] + hr[3]);
            if (p1Front != hFront) sc += 10.0;
            if (sc > bestFallback) {
                bestFallback = sc;
                fbHero = h;
            }
        }
        return fbHero;
    }

    private List<String> chooseP3Pair(List<String> legal, List<String> myPicks, List<String> enemyPicks) {
        double bestScore = Double.NEGATIVE_INFINITY;
        String bestA = legal.get(0);
        String bestB = legal.get(1);

        int m = legal.size();
        for (int i = 0; i < m; i++) {
            String h1 = legal.get(i);
            for (int j = i + 1; j < m; j++) {
                String h2 = legal.get(j);
                List<String> quad = List.of(myPicks.get(0), myPicks.get(1), h1, h2);
                double sc = evaluateFullDraftQuad(quad, enemyPicks);
                if (sc > bestScore) {
                    bestScore = sc;
                    bestA = h1;
                    bestB = h2;
                }
            }
        }
        return List.of(bestA, bestB);
    }

    private double evaluateFullDraftQuad(List<String> quad, List<String> enemyPicks) {
        Set<String> set = new HashSet<>(quad);

        // 1. Exact match bonus against empirically proven S/A-tier templates
        double templateBonus = 0.0;
        for (CompTemplate comp : COMP_LIBRARY) {
            int overlap = 0;
            for (String h : comp.heroes) if (set.contains(h)) overlap++;
            if (overlap == 4) {
                double cs = scoreCompAgainstEnemy(comp, enemyPicks, Collections.emptySet());
                templateBonus = Math.max(templateBonus, cs * 2.2);
            } else if (overlap == 3) {
                double cs = scoreCompAgainstEnemy(comp, enemyPicks, Collections.emptySet());
                templateBonus = Math.max(templateBonus, cs * 0.75);
            }
        }

        // 2. General structural team quality (individual power + rank fit + role coverage + counter matchups)
        double score = templateBonus;
        for (String h : quad) {
            score += HERO_DRAFT_POWER.getOrDefault(h, 70.0) * 0.65;
        }

        // Optimal rank assignment score across all 24 permutations
        score += bestRankAssignmentScore(quad) * 1.4;

        // Role coverage checks
        boolean hasHealer = set.contains("vestal") || set.contains("flagellant") || set.contains("antiquarian")
                || set.contains("occultist") || set.contains("arbalest") || set.contains("musketeer");
        boolean hasGuard = set.contains("man_at_arms") || set.contains("houndmaster") || set.contains("antiquarian");
        boolean hasStressHeal = set.contains("houndmaster") || set.contains("crusader") || set.contains("jester") || set.contains("flagellant");
        boolean hasAntiGuard = set.contains("shieldbreaker") || set.contains("abomination") || set.contains("grave_robber")
                || set.contains("arbalest") || set.contains("musketeer");
        boolean hasDeStealth = set.contains("arbalest") || set.contains("musketeer") || set.contains("shieldbreaker")
                || set.contains("vestal") || set.contains("highwayman") || set.contains("leper") || set.contains("antiquarian");

        if (hasHealer) score += 20.0;
        if (hasGuard) score += 12.0;
        if (hasStressHeal) score += 9.0;

        // Specific synergies
        if (set.contains("antiquarian") && set.contains("man_at_arms")) score += 26.0;
        if (set.contains("antiquarian") && set.contains("houndmaster")) score += 18.0;
        if (set.contains("antiquarian") && set.contains("flagellant")) score += 18.0;
        if (set.contains("bounty_hunter") && (set.contains("arbalest") || set.contains("musketeer"))) score += 18.0;
        if (set.contains("grave_robber") && set.contains("highwayman")) score += 12.0;
        if (set.contains("shieldbreaker") && set.contains("vestal")) score += 12.0;

        // Counter-matchups vs revealed enemy P1 & P2!
        boolean enemyDodgeGuard = enemyPicks.contains("antiquarian") || enemyPicks.contains("man_at_arms") || enemyPicks.contains("houndmaster");
        boolean enemyStealth = enemyPicks.contains("grave_robber") || enemyPicks.contains("antiquarian") || enemyPicks.contains("occultist");
        boolean enemyStress = enemyPicks.contains("abomination") || enemyPicks.contains("plague_doctor") || enemyPicks.contains("occultist");

        if (enemyDodgeGuard && hasAntiGuard) score += 16.0;
        if (enemyStealth && hasDeStealth) score += 8.0;
        if (enemyStress && hasStressHeal) score += 10.0;

        return score;
    }

    // ==================== DYNAMIC LOADOUT & OPTIMAL RANK PERMUTATION ====================

    @Override
    public TeamConfig buildLoadout(List<String> pickedHeroes, DraftSnapshot snapshot, int seat, long seed) {
        GameData gd = GameData.get();
        List<String> orderedHeroes = findBestRankOrder(pickedHeroes);
        Set<String> mySet = new HashSet<>(orderedHeroes);
        Set<String> enemySet = new HashSet<>(snapshot.enemyPicks());

        List<HeroLoadout> loadouts = new ArrayList<>(orderedHeroes.size());
        String[] variants = {"A", "B", "C", "D"};

        for (int idx = 0; idx < orderedHeroes.size(); idx++) {
            int rank = idx + 1; // 1 = front, 4 = back
            String hid = orderedHeroes.get(idx);
            HeroDef def = gd.heroes.get(hid);
            if (def == null) continue;

            List<String> skills = chooseOptimalSkills(hid, rank, mySet, enemySet, def);
            List<String> trinkets = chooseOptimalTrinkets(hid, rank, mySet, enemySet, gd);
            loadouts.add(new HeroLoadout(hid, skills, trinkets, variants[idx % 4], ""));
        }

        TeamConfig cfg = new TeamConfig(getName() + " G" + snapshot.seriesGame(), loadouts);
        String err = ArenaEngine.validateTeamConfig(cfg);
        if (err != null) {
            // Ultra-safe fallback using guaranteed legal defaults
            List<HeroLoadout> safeList = new ArrayList<>();
            for (int i = 0; i < pickedHeroes.size(); i++) {
                String hid = pickedHeroes.get(i);
                HeroDef def = gd.heroes.get(hid);
                List<String> sk = "abomination".equals(hid)
                        ? Arrays.stream(def.skills).map(s -> s.id).toList()
                        : Arrays.asList(def.defaultSkills);
                safeList.add(new HeroLoadout(hid, sk, List.of(), variants[i % 4], ""));
            }
            cfg = new TeamConfig(getName() + " G" + snapshot.seriesGame(), safeList);
        }
        return cfg;
    }

    private List<String> findBestRankOrder(List<String> heroes) {
        if (heroes.size() != 4) return new ArrayList<>(heroes);
        int[][] perms = {
                {0,1,2,3},{0,1,3,2},{0,2,1,3},{0,2,3,1},{0,3,1,2},{0,3,2,1},
                {1,0,2,3},{1,0,3,2},{1,2,0,3},{1,2,3,0},{1,3,0,2},{1,3,2,0},
                {2,0,1,3},{2,0,3,1},{2,1,0,3},{2,1,3,0},{2,3,0,1},{2,3,1,0},
                {3,0,1,2},{3,0,2,1},{3,1,0,2},{3,1,2,0},{3,2,0,1},{3,2,1,0}
        };
        double best = Double.NEGATIVE_INFINITY;
        int[] bestP = perms[0];
        for (int[] p : perms) {
            double sc = scoreRankPermutation(heroes, p);
            if (sc > best) {
                best = sc;
                bestP = p;
            }
        }
        return List.of(heroes.get(bestP[0]), heroes.get(bestP[1]), heroes.get(bestP[2]), heroes.get(bestP[3]));
    }

    private double bestRankAssignmentScore(List<String> heroes) {
        if (heroes.size() != 4) return 0.0;
        int[][] perms = {
                {0,1,2,3},{0,1,3,2},{0,2,1,3},{0,2,3,1},{0,3,1,2},{0,3,2,1},
                {1,0,2,3},{1,0,3,2},{1,2,0,3},{1,2,3,0},{1,3,0,2},{1,3,2,0},
                {2,0,1,3},{2,0,3,1},{2,1,0,3},{2,1,3,0},{2,3,0,1},{2,3,1,0},
                {3,0,1,2},{3,0,2,1},{3,1,0,2},{3,1,2,0},{3,2,0,1},{3,2,1,0}
        };
        double best = Double.NEGATIVE_INFINITY;
        for (int[] p : perms) {
            double sc = scoreRankPermutation(heroes, p);
            if (sc > best) best = sc;
        }
        return best;
    }

    private double scoreRankPermutation(List<String> heroes, int[] p) {
        double sc = 0.0;
        for (int pos = 0; pos < 4; pos++) {
            String hid = heroes.get(p[pos]);
            int[] pref = HERO_RANK_PREF.getOrDefault(hid, new int[]{0, 0, 0, 0});
            sc += pref[pos];
        }
        // Specific fine-grained dance & formation alignment bonuses:
        String r1 = heroes.get(p[0]), r2 = heroes.get(p[1]), r3 = heroes.get(p[2]), r4 = heroes.get(p[3]);
        if ("man_at_arms".equals(r1) && "flagellant".equals(r2)) sc += 5.0;
        if ("shieldbreaker".equals(r1) && "highwayman".equals(r2) && "grave_robber".equals(r3)) sc += 6.0;
        if ("crusader".equals(r1) && "flagellant".equals(r2)) sc += 4.0;
        if ("shieldbreaker".equals(r1) && "bounty_hunter".equals(r2)) sc += 5.0;
        if ("antiquarian".equals(r4)) sc += 4.0;
        if ("vestal".equals(r4)) sc += 3.0;
        if ("arbalest".equals(r4) || "musketeer".equals(r4)) sc += 2.0;
        return sc;
    }

    private List<String> chooseOptimalSkills(String hid, int rank, Set<String> mySet, Set<String> enemySet, HeroDef def) {
        if ("abomination".equals(hid)) {
            return Arrays.stream(def.skills).map(s -> s.id).toList();
        }
        boolean enemyDodgeOrStealth = enemySet.contains("antiquarian") || enemySet.contains("man_at_arms")
                || enemySet.contains("grave_robber") || enemySet.contains("houndmaster") || enemySet.contains("occultist");
        boolean myMarkSynergy = mySet.contains("arbalest") || mySet.contains("musketeer") || mySet.contains("bounty_hunter");
        boolean myDodgeStall = mySet.contains("antiquarian") && mySet.contains("man_at_arms");

        List<String> chosen = switch (hid) {
            case "man_at_arms" -> List.of("bolster", "bellow", "defender", "retribution");
            case "flagellant" -> List.of("punish", "rain_of_sorrows", "redeem", "exsanguinate");
            case "houndmaster" -> (myDodgeStall || !myMarkSynergy)
                    ? List.of("hounds_harry", "guard_dog", "howl", "lick_wounds")
                    : List.of("hounds_harry", "guard_dog", "howl", "hounds_rush");
            case "antiquarian" -> List.of("invigorating_vapours", "fortifying_vapours", "festering_vapours", "protect_me");
            case "vestal" -> enemyDodgeOrStealth
                    ? List.of("divine_grace", "gods_comfort", "dazzling_light", "gods_illumination")
                    : List.of("divine_grace", "gods_comfort", "dazzling_light", "judgement");
            case "shieldbreaker" -> List.of("pierce", "break_guard", "expose", "serpents_sway");
            case "highwayman" -> List.of("duelist_advance", "point_blank_shot", "wicked_slice", "pistol_shot");
            case "grave_robber" -> List.of("lunge", "shadow_fade", "pick", "thrown_dagger");
            case "bounty_hunter" -> List.of("target_tag", "finish_him", "collect_bounty", "uppercut");
            case "arbalest" -> List.of("sniper_shot", "sniper_mark", "battlefield_bandage", "flare");
            case "musketeer" -> List.of("aimed_shot", "call_the_shot", "patch_up", "skeet_shot");
            case "crusader" -> (rank >= 3)
                    ? List.of("bulwark_of_faith", "holy_lance", "battle_heal", "inspiring_cry")
                    : (mySet.contains("antiquarian") || mySet.contains("occultist") || mySet.contains("plague_doctor"))
                        ? List.of("bulwark_of_faith", "stunning_blow", "zealous_accusation", "inspiring_cry")
                        : List.of("bulwark_of_faith", "stunning_blow", "smite", "inspiring_cry");
            case "occultist" -> List.of("abyssal_artillery", "weakening_curse", "daemons_pull", "wyrd_reconstruction");
            case "plague_doctor" -> List.of("blinding_gas", "plague_grenade", "disorienting_blast", "battlefield_medicine");
            case "hellion" -> List.of("wicked_hack", "iron_swan", "bleed_out", "adrenaline_rush");
            case "leper" -> List.of("chop", "intimidate", "withstand", "solemnity");
            case "jester" -> List.of("solo", "heroic_end", "battle_ballad", "inspiring_tune");
            default -> Arrays.asList(def.defaultSkills);
        };

        // Verify all 4 skills exist on HeroDef
        Set<String> valid = new HashSet<>();
        for (SkillDef s : def.skills) valid.add(s.id);
        List<String> result = new ArrayList<>(4);
        for (String s : chosen) {
            if (valid.contains(s) && !result.contains(s)) result.add(s);
        }
        for (String s : def.defaultSkills) {
            if (result.size() >= 4) break;
            if (valid.contains(s) && !result.contains(s)) result.add(s);
        }
        return result;
    }

    private List<String> chooseOptimalTrinkets(String hid, int rank, Set<String> mySet, Set<String> enemySet, GameData gd) {
        boolean enemyDodge = enemySet.contains("antiquarian") || enemySet.contains("man_at_arms") || enemySet.contains("houndmaster");
        boolean myMark = mySet.contains("arbalest") || mySet.contains("musketeer") || mySet.contains("bounty_hunter");

        List<String> preferred = switch (hid) {
            case "man_at_arms" -> List.of("survivor_eyepatch", "pitfighter_helm");
            case "flagellant" -> List.of("last_breath_collar", "gauntlet_of_absolution");
            case "houndmaster" -> List.of("padded_armguard", "crimson_hook");
            case "antiquarian" -> List.of("black_diamond_mirror", "tears_of_the_lost");
            case "vestal" -> enemyDodge
                    ? List.of("idol_of_purity", "tome_of_fury")
                    : List.of("idol_of_purity", "gleaming_breastplate");
            case "shieldbreaker" -> (enemyDodge || myMark)
                    ? List.of("fang_talisman", "eagle_eye_talisman")
                    : List.of("fang_talisman", "scaled_shoulder");
            case "highwayman" -> List.of("parrying_dagger", "duelist_pistol");
            case "grave_robber" -> List.of("cloak_and_dagger", "the_finisher");
            case "bounty_hunter" -> List.of("bounty_notice", "the_finisher");
            case "arbalest" -> List.of("stabilizing_tiller", "piercing_quarrel");
            case "musketeer" -> List.of("iron_sights", "minie_ball");
            case "crusader" -> (mySet.contains("antiquarian") || mySet.contains("flagellant"))
                    ? List.of("battle_scarred_helm", "glorious_standard")
                    : List.of("sacred_blade", "glorious_standard");
            case "abomination" -> List.of("wretch_cloak", "clasp_of_the_beast");
            case "occultist" -> List.of("fleshbound_grimoire", "bleeding_skull");
            case "plague_doctor" -> List.of("acrid_vial", "volatile_concoction");
            case "hellion" -> List.of("executioner_halberd", "eagle_eye_talisman");
            case "leper" -> List.of("durable_armlet", "gladiator_mask");
            case "jester" -> List.of("well_tuned_lute", "reaper_shroud");
            default -> List.of("eagle_eye_talisman", "gladiator_helmet");
        };

        List<String> valid = new ArrayList<>(2);
        for (String tid : preferred) {
            TrinketDef td = gd.trinkets.get(tid);
            if (td != null && td.allowsHero(hid) && !valid.contains(tid)) {
                valid.add(tid);
            }
        }
        return valid;
    }

    // ==================== DEDUPLICATED OUTCOME BRANCH ====================

    private static final class OutcomeBranch {
        final ArenaEngine state;
        final long hash;
        int count;
        double prob;
        double immediateEval;

        OutcomeBranch(ArenaEngine state, long hash, double immediateEval) {
            this.state = state;
            this.hash = hash;
            this.count = 1;
            this.immediateEval = immediateEval;
        }
    }

    private List<OutcomeBranch> sampleRootOutcomes(ArenaEngine base, Action act, int myTeam, long salt) {
        List<OutcomeBranch> branches = new ArrayList<>(4);
        ArenaEngine.SearchScratch tempScratch = scratches[MAX_DEPTH + 2];

        for (int s = 0; s < ROOT_SAMPLES; s++) {
            if ((s & 3) == 0 && checkTimeout()) break;
            sampleOracle.configure(s, ROOT_SAMPLES, salt);
            ArenaEngine sim = base.cloneForSearch(tempScratch);
            sim.chanceOracle = sampleOracle;
            sim.stepLegalForSearch(act);
            long h = sim.computeStateHash();

            boolean found = false;
            for (int i = 0; i < branches.size(); i++) {
                OutcomeBranch ob = branches.get(i);
                if (ob.hash == h) {
                    ob.count++;
                    found = true;
                    break;
                }
            }
            if (!found) {
                ArenaEngine kept = sim.cloneForSearch();
                double ev = evaluateState(kept, myTeam);
                branches.add(new OutcomeBranch(kept, h, ev));
            }
        }

        int total = 0;
        for (int i = 0; i < branches.size(); i++) total += branches.get(i).count;
        if (total > 0) {
            double inv = 1.0 / total;
            for (int i = 0; i < branches.size(); i++) {
                branches.get(i).prob = branches.get(i).count * inv;
            }
        }
        return branches;
    }

    // ==================== COMBAT SEARCH AI ====================

    @Override
    public Action chooseAction(Observation obs, ArenaEngine engine) {
        long startNanos = System.nanoTime();
        this.deadlineNanos = startNanos + SOFT_BUDGET_NANOS;
        this.timeUp = false;
        this.nodeCount = 0;
        this.searchGen++;

        List<Action> rawLegal = obs.legalActions;
        if (rawLegal == null || rawLegal.isEmpty()) {
            return Action.surrender();
        }
        if (rawLegal.size() == 1) {
            return rawLegal.get(0);
        }

        int myTeam = obs.viewerTeam;
        List<Action> candidates = filterLegalActions(rawLegal);
        if (candidates.size() == 1) {
            return candidates.get(0);
        }

        int n = candidates.size();
        double[] priors = new double[n];
        for (int i = 0; i < n; i++) {
            priors[i] = scoreActionHeuristic(engine, candidates.get(i), myTeam);
        }
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Double.compare(priors[b], priors[a]));

        List<Action> ordered = new ArrayList<>(n);
        double[] ordPriors = new double[n];
        for (int i = 0; i < n; i++) {
            ordered.add(candidates.get(order[i]));
            ordPriors[i] = priors[order[i]];
        }

        Action bestAction = ordered.get(0);

        try {
        // Stage 1: Exact 16-sample Deduplicated Root Expectimax for ALL legal candidates!
        long rootSalt = mix64(engine.seed ^ ((long) engine.state.turnCount << 32) ^ ((long) engine.state.roundNum << 16) ^ (myTeam * 0x517CC1B727220A95L));
        @SuppressWarnings("unchecked")
        List<OutcomeBranch>[] rootBranches = new List[n];
        double[] ev1 = new double[n];

        for (int i = 0; i < n; i++) {
            if (checkTimeout()) break;
            List<OutcomeBranch> obsList = sampleRootOutcomes(engine, ordered.get(i), myTeam, rootSalt);
            rootBranches[i] = obsList;
            double expVal = 0.0;
            for (int b = 0; b < obsList.size(); b++) {
                expVal += obsList.get(b).prob * obsList.get(b).immediateEval;
            }
            ev1[i] = expVal + 0.008 * ordPriors[i];
        }

        if (timeUp) {
            double best = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < n; i++) {
                if (rootBranches[i] != null && ev1[i] > best) {
                    best = ev1[i];
                    bestAction = ordered.get(i);
                }
            }
            return bestAction;
        }

        // Order root actions by exact 1-ply expected value
        Integer[] ord1 = new Integer[n];
        for (int i = 0; i < n; i++) ord1[i] = i;
        Arrays.sort(ord1, (a, b) -> Double.compare(ev1[b], ev1[a]));

        List<Action> sortedActs = new ArrayList<>(n);
        @SuppressWarnings("unchecked")
        List<OutcomeBranch>[] sortedBranches = new List[n];
        double[] lastScores = new double[n];
        for (int i = 0; i < n; i++) {
            int idx = ord1[i];
            sortedActs.add(ordered.get(idx));
            sortedBranches[i] = rootBranches[idx];
            lastScores[i] = ev1[idx];
        }
        bestAction = sortedActs.get(0);

        // Stage 2: Iterative Deepening (Depth 2 -> 3 -> 4 -> 5 -> 6 -> 7)
        int[] maxWidths = {0, n, Math.min(n, 24), Math.min(n, 15), Math.min(n, 11), Math.min(n, 8), Math.min(n, 6), Math.min(n, 5)};
        double[] pruneMargins = {0, 1e9, 145.0, 95.0, 70.0, 54.0, 44.0, 36.0};

        for (int depth = 2; depth <= 7; depth++) {
            if (checkTimeout()) break;

            int evalWidth = Math.min(maxWidths[depth], n);
            double topPrev = lastScores[0];
            double margin = pruneMargins[depth];
            int compWidth = Math.min(evalWidth, 4);
            for (int i = compWidth; i < evalWidth; i++) {
                if (lastScores[i] >= topPrev - margin) {
                    compWidth = i + 1;
                } else {
                    break;
                }
            }
            evalWidth = compWidth;

            double[] sumScores = new double[evalWidth];
            double[] pair2Scores = null;
            int completedWorlds = 0;

            for (int wi = 0; wi < CONT_WORLDS; wi++) {
                if (checkTimeout()) break;
                int w = WORLD_ORDER[wi];
                contOracle.configure(w);
                long wSalt = WORLD_SALTS[w];

                double[] worldScores = new double[evalWidth];
                boolean worldDone = true;

                for (int i = 0; i < evalWidth; i++) {
                    if (checkTimeout()) {
                        worldDone = false;
                        break;
                    }
                    List<OutcomeBranch> branches = sortedBranches[i];
                    double expVal = 0.0;
                    for (int b = 0; b < branches.size(); b++) {
                        OutcomeBranch ob = branches.get(b);
                        double bVal;
                        if (ob.state.state.finished) {
                            bVal = ob.immediateEval;
                        } else {
                            // Extend 1 ply if root action was a free action (e.g. Abomination transform)
                            int remDepth = (ob.state.state.lockedActorUid != null) ? depth : (depth - 1);
                            bVal = alphaBeta(ob.state, remDepth, 1, -1e9, 1e9, myTeam, wSalt);
                        }
                        if (timeUp) {
                            worldDone = false;
                            break;
                        }
                        expVal += ob.prob * bVal;
                    }
                    if (!worldDone) break;
                    worldScores[i] = expVal;
                }

                if (worldDone) {
                    for (int i = 0; i < evalWidth; i++) sumScores[i] += worldScores[i];
                    completedWorlds++;
                    if (completedWorlds == 2) {
                        pair2Scores = Arrays.copyOf(sumScores, evalWidth);
                    }
                } else {
                    break;
                }
            }

            // Commit if all 4 worlds finished, OR cleanly fall back to exact antithetic pair (worlds 0 & 3)!
            double[] commitSums = (completedWorlds == CONT_WORLDS) ? sumScores
                    : (pair2Scores != null ? pair2Scores : null);
            int commitDenom = (completedWorlds == CONT_WORLDS) ? CONT_WORLDS : 2;

            if (commitSums != null) {
                double bestV = Double.NEGATIVE_INFINITY;
                int bestIdx = 0;
                double[] curAvg = new double[evalWidth];
                for (int i = 0; i < evalWidth; i++) {
                    curAvg[i] = commitSums[i] / commitDenom;
                    if (curAvg[i] > bestV) {
                        bestV = curAvg[i];
                        bestIdx = i;
                    }
                }
                bestAction = sortedActs.get(bestIdx);

                Integer[] pOrd = new Integer[evalWidth];
                for (int i = 0; i < evalWidth; i++) pOrd[i] = i;
                Arrays.sort(pOrd, (a, b) -> Double.compare(curAvg[b], curAvg[a]));

                List<Action> nextActs = new ArrayList<>(n);
                @SuppressWarnings("unchecked")
                List<OutcomeBranch>[] nextBranches = new List[n];
                double[] nextScores = new double[n];
                for (int i = 0; i < evalWidth; i++) {
                    int idx = pOrd[i];
                    nextActs.add(sortedActs.get(idx));
                    nextBranches[i] = sortedBranches[idx];
                    nextScores[i] = curAvg[idx];
                }
                for (int i = evalWidth; i < n; i++) {
                    nextActs.add(sortedActs.get(i));
                    nextBranches[i] = sortedBranches[i];
                    nextScores[i] = -1e9;
                }
                sortedActs = nextActs;
                sortedBranches = nextBranches;
                lastScores = nextScores;
            }
            if (completedWorlds < CONT_WORLDS) {
                break;
            }
        }
        } catch (Throwable ignored) {
            // Guaranteed fallback to bestAction from obs.legalActions
        }

        return bestAction;
    }

    private double alphaBeta(ArenaEngine sim, int depthLeft, int ply, double alpha, double beta,
                             int myTeam, long worldSalt) {
        if ((++nodeCount & 15) == 0 && System.nanoTime() >= deadlineNanos) {
            timeUp = true;
            return 0.0;
        }
        if (sim.state.finished || depthLeft <= 0) {
            return evaluateState(sim, myTeam);
        }

        int activeTeam = sim.state.activeTeam;
        boolean maximizing = (activeTeam == myTeam);

        // Ply-invariant TT key per continuation world -> huge TT hit rate across branches & depths!
        long key = sim.computeStateHash() ^ worldSalt ^ ((long) activeTeam * 0xD6E8FEB86659FD93L);
        int slot = (int) (key & TT_MASK);
        int ttMoveHash = 0;
        if (ttGen[slot] == searchGen && ttKey[slot] == key) {
            ttMoveHash = ttBestMove[slot];
            if (ttDepth[slot] >= depthLeft) {
                byte flag = ttFlag[slot];
                double val = ttVal[slot];
                if (flag == TT_EXACT) return val;
                if (flag == TT_LOWER) alpha = Math.max(alpha, val);
                else if (flag == TT_UPPER) beta = Math.min(beta, val);
                if (alpha >= beta) return val;
            }
        }

        List<Action> rawLegal = sim.getLegalActions(activeTeam);
        if (rawLegal.isEmpty()) {
            return evaluateState(sim, myTeam);
        }
        List<Action> acts = filterLegalActions(rawLegal);

        int limit;
        if (ply == 1) limit = 11;
        else if (ply == 2) limit = 8;
        else if (ply == 3) limit = 6;
        else if (ply == 4) limit = 5;
        else limit = 4;

        int m = acts.size();
        double[] scores = new double[m];
        for (int i = 0; i < m; i++) {
            Action a = acts.get(i);
            if (ttMoveHash != 0 && actionHash(a) == ttMoveHash) {
                scores[i] = 1e6;
            } else {
                scores[i] = scoreActionHeuristic(sim, a, activeTeam);
            }
        }
        Action[] topActs = selectTopK(acts, scores, Math.min(m, limit));

        double origAlpha = alpha;
        double origBeta = beta;
        double best = maximizing ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        int bestHash = 0;
        ArenaEngine.SearchScratch sc = scratches[Math.min(ply, scratches.length - 1)];

        for (Action act : topActs) {
            if (timeUp) return 0.0;
            ArenaEngine child = sim.cloneForSearch(sc);
            child.chanceOracle = contOracle;
            contOracle.resetStep();
            child.stepLegalForSearch(act);

            double val = alphaBeta(child,
                    (child.state.lockedActorUid != null && ply < MAX_DEPTH) ? depthLeft : (depthLeft - 1),
                    ply + 1, alpha, beta, myTeam, worldSalt);
            if (timeUp) return 0.0;

            if (maximizing) {
                if (val > best) {
                    best = val;
                    bestHash = actionHash(act);
                }
                if (best > alpha) alpha = best;
            } else {
                if (val < best) {
                    best = val;
                    bestHash = actionHash(act);
                }
                if (best < beta) beta = best;
            }
            if (alpha >= beta) {
                break;
            }
        }

        if (!timeUp) {
            byte flag;
            if (best <= origAlpha) flag = TT_UPPER;
            else if (best >= origBeta) flag = TT_LOWER;
            else flag = TT_EXACT;
            ttKey[slot] = key;
            ttVal[slot] = best;
            ttBestMove[slot] = bestHash;
            ttDepth[slot] = (byte) depthLeft;
            ttFlag[slot] = flag;
            ttGen[slot] = searchGen;
        }
        return best;
    }

    private static int actionHash(Action a) {
        int h = a.kind.hashCode();
        if (a.actorUid != null) h = h * 31 + a.actorUid.hashCode();
        if (a.skillId != null) h = h * 31 + a.skillId.hashCode();
        h = h * 31 + a.moveDelta;
        if (a.targetUids != null && !a.targetUids.isEmpty()) {
            h = h * 31 + a.targetUids.get(0).hashCode();
        }
        return h == 0 ? 1 : h;
    }

    private static Action[] selectTopK(List<Action> acts, double[] scores, int k) {
        int m = acts.size();
        int take = Math.min(m, k);
        int[] idx = new int[m];
        for (int i = 0; i < m; i++) idx[i] = i;
        Action[] res = new Action[take];
        for (int i = 0; i < take; i++) {
            int bestJ = i;
            double bestS = scores[idx[i]];
            for (int j = i + 1; j < m; j++) {
                if (scores[idx[j]] > bestS) {
                    bestS = scores[idx[j]];
                    bestJ = j;
                }
            }
            int tmp = idx[i];
            idx[i] = idx[bestJ];
            idx[bestJ] = tmp;
            res[i] = acts.get(idx[i]);
        }
        return res;
    }

    private List<Action> filterLegalActions(List<Action> raw) {
        List<Action> nonPass = new ArrayList<>(raw.size());
        List<Action> passes = null;
        for (Action a : raw) {
            if ("SURRENDER".equals(a.kind)) continue;
            if ("PASS".equals(a.kind)) {
                if (passes == null) passes = new ArrayList<>(2);
                passes.add(a);
            } else {
                nonPass.add(a);
            }
        }
        if (!nonPass.isEmpty()) return nonPass;
        if (passes != null && !passes.isEmpty()) return passes;
        return raw;
    }

    // ==================== FAST TACTICAL MOVE ORDERING ====================

    private double scoreActionHeuristic(ArenaEngine sim, Action act, int actingTeam) {
        if ("PASS".equals(act.kind)) return -200.0;
        if ("MOVE".equals(act.kind)) {
            UnitState actor = findUnitFast(sim, actingTeam, act.actorUid);
            if (actor == null) return -50.0;
            int usableNow = countUsableSkills(actor, actor.rank);
            int targetRank = Math.max(1, Math.min(4, actor.rank - act.moveDelta));
            int usableAfter = countUsableSkills(actor, targetRank);
            if (usableNow == 0 && usableAfter > 0) return 30.0;
            // Specifically encourage displaced backliners/frontliners to step back into optimal ranks!
            int[] pref = HERO_RANK_PREF.get(actor.heroId);
            if (pref != null && pref[targetRank - 1] - pref[actor.rank - 1] >= 12) return 24.0;
            if (usableAfter > usableNow + 1) return 10.0;
            return -35.0;
        }
        if (!"SKILL".equals(act.kind)) return -100.0;

        UnitState actor = findUnitFast(sim, actingTeam, act.actorUid);
        if (actor == null) return 0.0;
        SkillDef sk = actor.heroDef.getSkill(act.skillId);
        if (sk == null) return 0.0;

        int enemyTeam = 1 - actingTeam;
        double score = 5.0;

        if (sk.partyBuffs != null && sk.partyBuffs.length > 0) {
            boolean hasPerm = false;
            for (BuffDef b : sk.partyBuffs) {
                if (b.duration < 0) hasPerm = true;
            }
            if (hasPerm) {
                score += 36.0 + countLivingFast(sim, actingTeam) * 8.0;
            } else {
                score += 18.0;
            }
        }

        if (sk.regen != null && sk.regen.length >= 2 && "ally".equals(sk.targetTeam) && sk.isAoe) {
            int injured = 0, dd = 0, noRegen = 0;
            @SuppressWarnings("unchecked")
            ArrayList<UnitState> allies = sim.state.teams[actingTeam];
            for (UnitState u : allies) {
                if (!u.alive || u.isCorpse) continue;
                if (u.atDeathsDoor) dd++;
                else if (u.hp < u.maxHp * 0.85) injured++;
                if (!u.hasDotKind(Models.DOT_REGEN)) noRegen++;
            }
            score += 10.0 + dd * 42.0 + injured * 10.0 + noRegen * 2.5;
        }

        if (sk.partyStressHeal > 0) {
            double stressSum = 0;
            @SuppressWarnings("unchecked")
            ArrayList<UnitState> allies = sim.state.teams[actingTeam];
            for (UnitState u : allies) {
                if (!u.alive || u.isCorpse) continue;
                if (u.stress >= 145) stressSum += 30.0;
                else if (u.stress >= 80) stressSum += 16.0;
                else if (u.stress >= 55) stressSum += 6.0;
            }
            score += stressSum;
        }

        if (sk.guardRounds > 0 && act.targetUids != null && !act.targetUids.isEmpty()) {
            UnitState tgt = findUnitFast(sim, actingTeam, act.targetUids.get(0));
            if (tgt != null) {
                boolean alreadyGuarded = (tgt.guardedByUid != null);
                score += alreadyGuarded ? 6.0 : 16.0;
                if (tgt.atDeathsDoor) score += 38.0;
                else if (tgt.hp < tgt.maxHp * 0.50) score += 22.0;
                if (tgt.stress >= 110) score += 16.0;
                if (!alreadyGuarded && ("antiquarian".equals(tgt.heroId) || "vestal".equals(tgt.heroId))) score += 12.0;
            }
        }
        if (sk.guardMeRounds > 0 && act.targetUids != null && !act.targetUids.isEmpty()) {
            UnitState tgt = findUnitFast(sim, actingTeam, act.targetUids.get(0));
            if (tgt != null) {
                score += (actor.guardedByUid != null ? 4.0 : 14.0);
                if (tgt.riposteRounds > 0) score += 18.0;
                if (actor.hp < actor.maxHp * 0.65) score += 18.0;
            }
        }

        if (sk.healMax > 0 || sk.healPct > 0) {
            if (sk.isAoe && "ally".equals(sk.targetTeam)) {
                int dd = 0;
                double missing = 0;
                @SuppressWarnings("unchecked")
                ArrayList<UnitState> allies = sim.state.teams[actingTeam];
                for (UnitState u : allies) {
                    if (!u.alive || u.isCorpse) continue;
                    if (u.atDeathsDoor) dd++;
                    missing += Math.max(0, u.maxHp - u.hp);
                }
                score += dd * 54.0 + Math.min(38.0, missing * 0.78);
            } else if (act.targetUids != null && !act.targetUids.isEmpty()) {
                UnitState tgt = findUnitFast(sim, actingTeam, act.targetUids.get(0));
                if (tgt != null) {
                    double missing = tgt.maxHp - tgt.hp;
                    if (tgt.atDeathsDoor) score += 72.0;
                    else if (tgt.hp <= 10) score += 42.0;
                    else if (tgt.hp < tgt.maxHp * 0.45 && sk.healMax >= 12) score += 32.0;
                    else if (missing >= 10 && sk.healMax >= 12) score += 16.0;
                    else score -= 10.0;
                }
            }
        }

        if (sk.stressHeal > 0 && !sk.isAoe && act.targetUids != null && !act.targetUids.isEmpty()) {
            UnitState tgt = findUnitFast(sim, actingTeam, act.targetUids.get(0));
            if (tgt != null) {
                if (tgt.stress >= 145) score += 46.0;
                else if (tgt.stress >= 75) score += 26.0;
                else if (tgt.stress >= 35) score += 12.0;
                else score -= 12.0;
            }
        }

        if (sk.stealthRounds > 0) {
            score += "grave_robber".equals(actor.heroId) ? 36.0 : 12.0;
        }
        if (sk.aegisBlocks > 0) {
            score += (actor.aegisBlocks > 0 ? 3.0 : (actor.hp < actor.maxHp * 0.65 ? 24.0 : 14.0));
        }
        if (sk.riposteRounds > 0 && actor.riposteRounds <= 0) {
            score += 28.0;
        }
        if (sk.isTransform && !actor.isBeast) {
            score += 34.0;
        }
        if (sk.selfHealPct > 0 && actor.hp < actor.maxHp * 0.42) {
            score += 54.0;
        }

        if ("enemy".equals(sk.targetTeam) && act.targetUids != null && !act.targetUids.isEmpty()) {
            for (String tid : act.targetUids) {
                UnitState tgt = findUnitFast(sim, enemyTeam, tid);
                if (tgt == null || !tgt.alive) continue;
                if (tgt.isCorpse) {
                    score += sk.clearsCorpses ? 4.0 : -18.0;
                    continue;
                }

                if (tgt.atDeathsDoor && sk.isAttack && sk.dmgMod > -0.99) {
                    double dbPower = 58.0 + sk.deathblowBonus * 90.0 + tgt.deathblowResPenalty * 0.65;
                    score += dbPower;
                } else if (sk.isAttack && sk.dmgMod > -0.99) {
                    double dMin = actor.isBeast ? actor.heroDef.beastDmgMin : actor.heroDef.dmgMin;
                    double dMax = actor.isBeast ? actor.heroDef.beastDmgMax : actor.heroDef.dmgMax;
                    double avgDmg = (dMin + dMax) * 0.5 * (1.0 + sk.dmgMod);
                    if (tgt.markedRounds > 0 && sk.bonusDmgVsMarked > 0) avgDmg *= (1.0 + sk.bonusDmgVsMarked);
                    if (tgt.stunned && sk.bonusDmgVsStunned > 0) avgDmg *= (1.0 + sk.bonusDmgVsStunned);
                    if (actor.stealthRounds > 0 && "grave_robber".equals(actor.heroId)) avgDmg *= 1.95;
                    double hpFocus = 1.0 + (1.0 - (double) tgt.hp / Math.max(1, tgt.maxHp)) * 0.95;
                    score += avgDmg * 1.65 * hpFocus;
                    if (avgDmg >= tgt.hp) score += 28.0;
                    if (sk.armorPiercing) score += 5.0;
                    if (sk.ignoresGuard && tgt.guardedByUid != null) score += 10.0;
                }

                if (sk.stressDmg > 0) {
                    double stressMult = 0.72;
                    if (tgt.atDeathsDoor && tgt.stress + sk.stressDmg >= 190) stressMult = 3.6;
                    else if (tgt.stress >= 145) stressMult = 1.75;
                    else if (tgt.stress >= 65 && tgt.stress < 100) stressMult = 1.25;
                    score += sk.stressDmg * stressMult;
                }

                if (sk.bleed != null && !tgt.atDeathsDoor) score += sk.bleed.amount * Math.min(sk.bleed.rounds, 3) * 0.80;
                if (sk.blight != null && !tgt.atDeathsDoor) score += sk.blight.amount * Math.min(sk.blight.rounds, 3) * 0.80;
                if (sk.horror != null) score += sk.horror.amount * Math.min(sk.horror.rounds, 3) * 0.55;
                if (sk.targetDebuffs != null && sk.targetDebuffs.length > 0) score += 5.5;

                if (sk.stunChance > 0 && !tgt.stunned) {
                    score += (!tgt.actedThisRound ? 27.0 : 10.0);
                }
                if (sk.dazeChance > 0 && !tgt.dazed && !tgt.actedThisRound) {
                    score += 11.0;
                }

                if (sk.breaksGuard && tgt.guardedByUid != null) score += 28.0;
                if (sk.deStealth && tgt.stealthRounds > 0) score += 22.0;
                if (sk.markRounds > 0 && tgt.markedRounds <= 0) score += 20.0;
                if ("target_tag".equals(sk.id)) score += (tgt.atDeathsDoor || tgt.hp < tgt.maxHp * 0.50) ? 26.0 : 12.0;
                if ("sniper_mark".equals(sk.id) || "call_the_shot".equals(sk.id)) score += 10.0;

                if (tgt.riposteRounds > 0 && sk.triggersRiposte()) {
                    score -= 13.0;
                }
            }
        }

        return score;
    }

    // ==================== STATE EVALUATION FUNCTION ====================

    private double evaluateState(ArenaEngine sim, int myTeam) {
        if (sim.state.finished) {
            if (sim.state.winner == null) return 0.0;
            if (sim.state.winner == myTeam) return 100_000.0 - sim.state.turnCount * 3.0;
            return -100_000.0 + sim.state.turnCount * 3.0;
        }

        int enemyTeam = 1 - myTeam;
        int roundsLeft = Math.max(1, sim.state.maxRounds - sim.state.roundNum);
        double lateFactor = roundsLeft <= 12 ? (13 - roundsLeft) / 12.0 : 0.0;

        double myScore = evaluateTeam(sim, myTeam, enemyTeam, lateFactor);
        double enemyScore = evaluateTeam(sim, enemyTeam, myTeam, lateFactor);
        return myScore - enemyScore;
    }

    private double evaluateTeam(ArenaEngine sim, int teamIdx, int oppTeamIdx, double lateFactor) {
        @SuppressWarnings("unchecked")
        ArrayList<UnitState> units = sim.state.teams[teamIdx];
        @SuppressWarnings("unchecked")
        ArrayList<UnitState> oppUnits = sim.state.teams[oppTeamIdx];

        boolean oppHasMarkPayoff = false;
        boolean oppHasAntiGuard = false;
        int oppLiving = 0;
        int oppUnactedActive = 0;
        for (int i = 0; i < oppUnits.size(); i++) {
            UnitState o = oppUnits.get(i);
            if (!o.alive || o.isCorpse) continue;
            oppLiving++;
            if (!o.actedThisRound && !o.stunned) oppUnactedActive++;
            String oh = o.heroId;
            if ("arbalest".equals(oh) || "musketeer".equals(oh) || "bounty_hunter".equals(oh)
                    || "houndmaster".equals(oh) || "highwayman".equals(oh)) {
                oppHasMarkPayoff = true;
            }
            if ("shieldbreaker".equals(oh) || "abomination".equals(oh)) {
                oppHasAntiGuard = true;
            }
        }

        double total = 0.0;
        int livingCount = 0;
        double minHpRatio = 1.0;
        int maxStress = 0;
        int ddCount = 0;
        double sumHpRatio = 0.0;
        double sumStress = 0.0;

        double permBuffScale = Math.max(0.20, 1.0 - sim.state.roundNum / 28.0);

        for (int i = 0; i < units.size(); i++) {
            UnitState u = units.get(i);
            if (!u.alive) continue;
            if (u.isCorpse) {
                total += 1.0;
                continue;
            }

            livingCount++;
            double roleMult = HERO_VALUE_MULT.getOrDefault(u.heroId, 1.02);
            double uScore = (162.0 + lateFactor * 60.0) * roleMult;

            sim.computeEffectiveStats(u, null, null, evalEff);

            // 1. HP, Focus-Fire Danger Zone & Death's Door Threat
            double maxHp = Math.max(1.0, u.maxHp);
            double hpRatio = Math.max(0.0, Math.min(1.0, u.hp / maxHp));
            sumHpRatio += hpRatio;
            if (hpRatio < minHpRatio) minHpRatio = hpRatio;

            if (u.atDeathsDoor || u.hp <= 0) {
                ddCount++;
                double dbRes = Math.max(0.0, Math.min(90.0, evalEff.get(StatKey.DEATHBLOW_RES) - u.deathblowResPenalty));
                double ddPen = 54.0 + (90.0 - dbRes) * 0.65;
                ddPen += Math.min(3, oppUnactedActive) * 4.2;
                if (u.stress >= 130) {
                    ddPen += (u.stress - 125) * 0.95;
                }
                if (u.hasDotKind(Models.DOT_REGEN)) {
                    ddPen -= 14.0;
                }
                uScore -= ddPen;
            } else {
                // Sweet-spot HP curve: strong opening burst value while avoiding wasteful 88%-HP overhealing!
                uScore += (80.0 + lateFactor * 38.0) * Math.pow(hpRatio, 0.64);
                if (u.hp <= 11 && !"flagellant".equals(u.heroId)) {
                    uScore -= (11.0 - u.hp) * 1.25;
                }
                if (u.deathblowResPenalty > 0) {
                    uScore -= u.deathblowResPenalty * (1.0 - hpRatio) * 0.28;
                }
                if ("flagellant".equals(u.heroId) && hpRatio <= 0.40 && hpRatio > 0.0) {
                    uScore += 8.0;
                }
            }

            // 2. Stress S-Curve: gentle below 55 (no wasted howl spam!), steep approaching 100 (Affliction) & 200 (Heart Attack)!
            int st = Math.max(0, Math.min(200, u.stress));
            sumStress += st;
            if (st > maxStress) maxStress = st;

            double stressScale = 1.0 + lateFactor * 0.65;
            if (st <= 55) {
                uScore -= stressScale * (0.10 * st);
            } else if (st <= 100) {
                double d = st - 55.0;
                uScore -= stressScale * (5.5 + 0.44 * d + 0.0042 * d * d);
            } else {
                double over = st - 100.0;
                uScore -= stressScale * (33.8 + 0.58 * over + 0.0032 * over * over);
            }

            if (u.isVirtuous) {
                uScore += 28.0;
            } else if (u.isAfflicted) {
                uScore -= ("flagellant".equals(u.heroId) ? 5.0 : 22.0);
            }

            // 3. Active DoTs & HoTs (calibrated: DoTs tick slowly and cannot Deathblow!)
            if (u.dots != null && !u.dots.isEmpty()) {
                int futureDmg = 0;
                int futureHorror = 0;
                int futureRegen = 0;
                for (int dIdx = 0; dIdx < u.dots.size(); dIdx++) {
                    ActiveDot d = (ActiveDot) u.dots.get(dIdx);
                    double w = d.roundsLeft <= 1 ? 1.0 : d.roundsLeft == 2 ? 1.55 : d.roundsLeft == 3 ? 1.95 : 2.25;
                    int effAmt = (int) Math.round(d.amount * w);
                    if (d.kind == Models.DOT_BLEED || d.kind == Models.DOT_BLIGHT) {
                        futureDmg += effAmt;
                    } else if (d.kind == Models.DOT_HORROR) {
                        futureHorror += effAmt;
                    } else if (d.kind == Models.DOT_REGEN) {
                        futureRegen += effAmt;
                    }
                }
                if (futureDmg > 0) {
                    if (u.atDeathsDoor) {
                        uScore -= Math.min(3.0, futureDmg * 0.12);
                    } else {
                        double capped = Math.min(u.hp, futureDmg);
                        uScore -= (capped / maxHp) * 38.0;
                        if (futureDmg >= u.hp) uScore -= 10.0;
                    }
                }
                if (futureHorror > 0) {
                    double hMult = (st + futureHorror >= 200) ? 1.0 : (st + futureHorror >= 100 && !u.isAfflicted && !u.isVirtuous) ? 0.68 : 0.45;
                    uScore -= futureHorror * hMult;
                }
                if (futureRegen > 0) {
                    double missing = maxHp - u.hp;
                    double usefulHeal = Math.min(missing + (u.atDeathsDoor ? 8.0 : 3.5), futureRegen);
                    uScore += (usefulHeal / maxHp) * 48.0 + (u.atDeathsDoor ? 8.0 : 0.0);
                }
            }

            // 4. Action Economy (~26 pts for stunning an unacted hero!)
            if (!u.actedThisRound) {
                if (u.stunned) {
                    uScore -= 13.5;
                } else if (u.dazed) {
                    uScore += 8.0;
                } else {
                    uScore += 12.5;
                }
            } else if (u.stunned) {
                uScore -= 9.0;
            }

            // 5. Tactical Statuses
            if (u.guardedByUid != null) {
                double gVal = oppHasAntiGuard ? 4.0 : 6.5;
                if (u.atDeathsDoor || hpRatio < 0.45) gVal += 9.0;
                if (st >= 120) gVal += 5.0;
                uScore += gVal;
            }
            if (u.riposteRounds > 0) {
                double rVal = (u.riposteRounds == 1 ? 10.5 : 15.5);
                if (u.guardingUid != null) rVal += 6.5; // Guard + Riposte double-trigger synergy!
                uScore += rVal;
            }
            if (u.aegisBlocks > 0) {
                double aegisVal = (u.aegisBlocks == 1) ? 8.5 : (u.aegisBlocks == 2 ? 14.0 : 16.5);
                uScore += aegisVal;
            }
            if (u.stealthRounds > 0) {
                uScore += ("grave_robber".equals(u.heroId) ? 22.0 : 7.5);
            }
            if (u.markedRounds > 0) {
                uScore -= (oppHasMarkPayoff ? 8.5 : 3.0);
            }
            if (u.isBeast) {
                uScore += 5.0;
            }
            if (u.finaleBonusPct > 0.05) {
                uScore += Math.min(22.0, u.finaleBonusPct * 18.0);
            }

            // 6. CAPPED EFFECTIVE STATS
            double effProt = Math.max(-0.50, Math.min(0.80, evalEff.get(StatKey.PROT)));
            uScore += effProt * 26.0;

            double effDodge = Math.max(-20.0, Math.min(100.0, evalEff.get(StatKey.DODGE)));
            double dodgeVal;
            if (effDodge <= 45.0) {
                dodgeVal = effDodge * 0.28;
            } else if (effDodge <= 75.0) {
                dodgeVal = 45.0 * 0.28 + (effDodge - 45.0) * 0.16;
            } else {
                dodgeVal = 45.0 * 0.28 + 30.0 * 0.16 + (effDodge - 75.0) * 0.05;
            }
            uScore += dodgeVal;

            double effStressRes = Math.max(-40.0, Math.min(80.0, evalEff.get(StatKey.STRESS_RES)));
            uScore += effStressRes * 0.12;

            double effDmgPct = Math.max(-0.60, Math.min(0.65, evalEff.get(StatKey.DMG_PCT)));
            uScore += effDmgPct * 15.0;

            double effAcc = Math.max(-35.0, Math.min(35.0, evalEff.get(StatKey.ACC)));
            uScore += effAcc * 0.20;

            double effCrit = Math.max(-20.0, Math.min(35.0, evalEff.get(StatKey.CRIT)));
            uScore += effCrit * 0.26;

            double effDmgTaken = Math.max(-0.50, Math.min(0.80, evalEff.get(StatKey.DAMAGE_TAKEN_PCT)));
            uScore -= effDmgTaken * 22.0;

            double effCritsRecv = Math.max(-20.0, Math.min(40.0, evalEff.get(StatKey.CRITS_RECEIVED)));
            uScore -= effCritsRecv * 0.25;

            // Permanent match-wide buffs (bolster / bulwark / battle_ballad — avoid over-rewarding self-buff stacking!)
            if (u.buffs != null && !u.buffs.isEmpty()) {
                boolean hasPartyPerm = false;
                boolean hasSelfPerm = false;
                for (int bIdx = 0; bIdx < u.buffs.size(); bIdx++) {
                    ActiveBuff b = (ActiveBuff) u.buffs.get(bIdx);
                    if (b.roundsLeft < 0 && !b.isDebuff) {
                        if ("bolster".equals(b.source) || "bulwark_of_faith".equals(b.source) || "battle_ballad".equals(b.source)) {
                            hasPartyPerm = true;
                        } else {
                            hasSelfPerm = true;
                        }
                    }
                }
                if (hasPartyPerm) uScore += 7.5 * permBuffScale;
                if (hasSelfPerm) uScore += 3.5 * permBuffScale;
            }

            // 7. Positional & Key-Role Rank Fitness (crucial so pushed Arbalest/Vestal/Flagellant reposition!)
            int usable = countUsableSkills(u, u.rank);
            if (usable == 0) {
                uScore -= 30.0;
            } else if (usable == 1 && u.equippedSkillDefs != null && u.equippedSkillDefs.length >= 4) {
                uScore -= 14.0;
            }
            if (("arbalest".equals(u.heroId) || "musketeer".equals(u.heroId) || "plague_doctor".equals(u.heroId)) && u.rank <= 2) {
                uScore -= (u.rank == 1 ? 26.0 : 20.0);
            } else if ("vestal".equals(u.heroId) && u.rank <= 2) {
                uScore -= (u.rank == 1 ? 24.0 : 12.0);
            } else if (("flagellant".equals(u.heroId) || "leper".equals(u.heroId) || "hellion".equals(u.heroId)) && u.rank >= 3) {
                uScore -= (u.rank == 4 ? 26.0 : 20.0);
            } else if ("bounty_hunter".equals(u.heroId) && u.rank == 4) {
                uScore -= 20.0;
            } else if ("abomination".equals(u.heroId) && u.rank == 4) {
                uScore -= 22.0;
            }

            // 8. Remaining Key Limited-Use Charges (prevents wasteful burning of Redeem/Solemnity/Sway)
            if (u.skillUses != null) {
                if ("flagellant".equals(u.heroId)) {
                    int rUsed = ((Number) u.skillUses.getOrDefault("redeem", 0)).intValue();
                    int eUsed = ((Number) u.skillUses.getOrDefault("exsanguinate", 0)).intValue();
                    uScore += Math.max(0, 2 - rUsed) * 5.0 + Math.max(0, 3 - eUsed) * 3.0;
                } else if ("leper".equals(u.heroId)) {
                    int sUsed = ((Number) u.skillUses.getOrDefault("solemnity", 0)).intValue();
                    uScore += Math.max(0, 2 - sUsed) * 5.0;
                }
            }

            total += uScore;
        }

        if (livingCount > oppLiving) {
            total += (livingCount - oppLiving) * (24.0 + lateFactor * 30.0);
        }
        if (livingCount > 0) {
            total -= (1.0 - minHpRatio) * 22.0;
            if (maxStress > 65) {
                total -= (maxStress - 65) * 0.14;
            }
            if (ddCount >= 2) {
                total -= (ddCount - 1) * 14.0;
            }
            if (lateFactor > 0.0) {
                total += lateFactor * (sumHpRatio * 20.0 - sumStress * 0.10);
            }
        }

        return total;
    }

    private int countUsableSkills(UnitState u, int rank) {
        if (u.equippedSkillDefs == null) return 1;
        int c = 0;
        for (SkillDef s : u.equippedSkillDefs) {
            if (s == null) continue;
            if (u.isBeast && "human".equals(s.abomForm)) continue;
            if (!u.isBeast && "beast".equals(s.abomForm)) continue;
            if (s.isTransform) continue;
            if (s.canLaunchFrom(rank)) c++;
        }
        return c;
    }

    private UnitState findUnitFast(ArenaEngine sim, int teamIdx, String uid) {
        if (uid == null) return null;
        @SuppressWarnings("unchecked")
        ArrayList<UnitState> list = sim.state.teams[teamIdx];
        for (int i = 0; i < list.size(); i++) {
            UnitState u = list.get(i);
            if (uid.equals(u.uid)) return u;
        }
        return null;
    }

    private int countLivingFast(ArenaEngine sim, int teamIdx) {
        @SuppressWarnings("unchecked")
        ArrayList<UnitState> list = sim.state.teams[teamIdx];
        int c = 0;
        for (int i = 0; i < list.size(); i++) {
            UnitState u = list.get(i);
            if (u.alive && !u.isCorpse) c++;
        }
        return c;
    }

    private boolean checkTimeout() {
        if (timeUp) return true;
        if (System.nanoTime() >= deadlineNanos) {
            timeUp = true;
            return true;
        }
        return false;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    // ==================== STRATIFIED SAMPLE ORACLE (ROOT EXPECTIMAX) ====================

    private static final class StratifiedSampleOracle implements ChanceOracle {
        private static final int NUM_KINDS = EventKind.values().length;
        private static final int[] COPRIME_16 = {1, 3, 5, 7, 9, 11, 13, 15};

        private int sampleIdx;
        private int numSamples;
        private long baseSalt;
        private final int[] kindSeq = new int[NUM_KINDS];
        private int dmgSeq;

        void configure(int sampleIdx, int numSamples, long baseSalt) {
            this.sampleIdx = sampleIdx;
            this.numSamples = numSamples;
            this.baseSalt = baseSalt;
            Arrays.fill(kindSeq, 0);
            this.dmgSeq = 0;
        }

        private double stratifiedU(int kindOrd, int seq) {
            long h = mix64(baseSalt ^ ((long) kindOrd << 16) ^ (seq * 0x9E3779B97F4A7C15L));
            int mult = (numSamples == 16) ? COPRIME_16[(int) ((h >>> 48) & 7)] : 1;
            int shift = (int) (((h >>> 32) & 0x7FFFFFFFL) % numSamples);
            int permSlot = (sampleIdx * mult + shift) % numSamples;
            return (permSlot + 0.5) / (double) numSamples;
        }

        @Override
        public boolean bernoulliPct(double pct, EventKind kind) {
            if (pct <= 0.0) return false;
            if (pct >= 100.0) return true;
            int k = kind.ordinal();
            int seq = kindSeq[k]++;
            double u = stratifiedU(k, seq);
            return (u * 100.0) < pct;
        }

        @Override
        public int uniformInt(int bound, EventKind kind) {
            if (bound <= 1) return 0;
            int k = kind.ordinal();
            int seq = kindSeq[k]++;
            double u = stratifiedU(k, seq);
            return Math.min(bound - 1, (int) (u * bound));
        }

        @Override
        public int uniformIntInclusive(int lo, int hi, EventKind kind) {
            if (hi <= lo) return lo;
            if (kind == EventKind.HEAL_ROLL && (hi - lo) <= 6) {
                return (lo + hi + 1) / 2;
            }
            int k = kind.ordinal();
            int seq = kindSeq[k]++;
            double u = stratifiedU(k, seq);
            return lo + Math.min(hi - lo, (int) (u * (hi - lo + 1)));
        }

        @Override
        public int damageRoll(int minDmg, int maxDmg, double mult, int targetHp) {
            int seq = dmgSeq++;
            int minOut = Math.max(1, ArenaEngine.pyRound(minDmg * mult));
            int maxOut = Math.max(1, ArenaEngine.pyRound(maxDmg * mult));
            if (targetHp > 0 && minOut < targetHp && maxOut >= targetHp) {
                double u = stratifiedU(EventKind.DAMAGE_ROLL.ordinal(), seq);
                double raw = minDmg + u * (maxDmg - minDmg);
                return Math.max(1, ArenaEngine.pyRound(raw * mult));
            }
            double mean = (minDmg + maxDmg) * 0.5;
            return Math.max(1, ArenaEngine.pyRound(mean * mult));
        }
    }

    // ==================== 4-WORLD PLY-INVARIANT LATIN-SQUARE CONTINUATION ORACLE ====================

    private static final class LatinContinuationOracle implements ChanceOracle {
        private static final int NUM_KINDS = EventKind.values().length;
        // 4 balanced quantiles: 12.5%, 37.5%, 62.5%, 87.5%
        private static final double[] Q4 = {0.125, 0.375, 0.625, 0.875};
        // Orthogonal Latin-Square row permutations so EVERY world has balanced lucky/unlucky event kinds!
        private static final int[][] LATIN = {
                {0, 1, 2, 3},
                {1, 3, 0, 2},
                {2, 0, 3, 1},
                {3, 2, 1, 0}
        };

        private int worldIdx;
        private final int[] kindSeq = new int[NUM_KINDS];

        void configure(int worldIdx) {
            this.worldIdx = worldIdx & 3;
            resetStep();
        }

        void resetStep() {
            Arrays.fill(kindSeq, 0);
        }

        private double quantile(EventKind kind) {
            int k = kind.ordinal();
            int seq = kindSeq[k]++;
            // Ply-invariant! Only rotates across AOE targets (seq) so AOE hits are realistically mixed
            int col = (k + seq) & 3;
            return Q4[LATIN[worldIdx][col]];
        }

        @Override
        public boolean bernoulliPct(double pct, EventKind kind) {
            if (pct <= 0.0) return false;
            if (pct >= 100.0) return true;
            return (quantile(kind) * 100.0) < pct;
        }

        @Override
        public int uniformInt(int bound, EventKind kind) {
            if (bound <= 1) return 0;
            return Math.min(bound - 1, (int) (quantile(kind) * bound));
        }

        @Override
        public int uniformIntInclusive(int lo, int hi, EventKind kind) {
            if (hi <= lo) return lo;
            if (kind == EventKind.HEAL_ROLL && (hi - lo) <= 6) {
                return (lo + hi + 1) / 2;
            }
            return lo + Math.min(hi - lo, (int) (quantile(kind) * (hi - lo + 1)));
        }

        @Override
        public int damageRoll(int minDmg, int maxDmg, double mult, int targetHp) {
            double mean = (minDmg + maxDmg) * 0.5;
            return Math.max(1, ArenaEngine.pyRound(mean * mult));
        }
    }
}
