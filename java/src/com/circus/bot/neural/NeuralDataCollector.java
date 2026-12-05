package com.circus.bot.neural;

import com.circus.bot.*;
import com.circus.engine.ArenaEngine;
import com.circus.engine.GameData;
import com.circus.engine.Models.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Multi-teacher parallel game data collector for the pure-Java CPU neural training lab.
 *
 * Supported teacher modes:
 * - {@code astra}    : Astra_bot vs Astra_bot (S-tier stratified rollout teacher)
 * - {@code adaptive} : AdaptiveStochasticBot vs AdaptiveStochasticBot (S-tier 3-ply exact + deep teacher)
 * - {@code mixed_s}  : Astra_bot vs AdaptiveStochasticBot cross-play (combines both S-tier teachers)
 * - {@code search}   : CircusSearchBot vs CircusSearchBot (classical A-tier teacher baseline)
 * - {@code selfplay} : NeuralRichBot vs (50% self / 25% Astra / 25% Adaptive) using --model
 *
 * Each game shard ({@code <id>.rdat}) stores chronologically ordered records of
 * {@code [outcome, teacherProb, flatFeatures(626)]} in big-endian IEEE-754 float32,
 * enabling resumable collection and offline experimentation with outcome/teacher blending & TD(lambda).
 */
public final class NeuralDataCollector {
    public static final int RECORD_FLOATS = 2 + RichPositionEncoder.FLAT_SIZE;
    public static final int RECORD_BYTES = RECORD_FLOATS * Float.BYTES;

    private static final List<TeamConfigStore.TeamEntry> TEAMS = TeamConfigStore.list();
    private static final List<String> PROFILES = new ArrayList<>(new TreeSet<>(CircusSearchBot.PROFILES.keySet()));
    private static final String[] VARIANTS = {"A", "B", "C", "D"};

    record PlayerSpec(TeamConfig team, BotContext ctx, String botType) {}
    record Sample(float[] flat, float teacherProb) {}

    public static TeamConfig randomLineup(Random rng) {
        GameData gd = GameData.get();
        List<String> pool = new ArrayList<>(gd.heroOrder);
        Collections.shuffle(pool, rng);
        List<HeroLoadout> members = new ArrayList<>(4);
        for (int slot = 0; slot < 4; slot++) {
            String heroId = pool.get(slot);
            HeroDef hd = gd.heroes.get(heroId);
            List<String> skills = new ArrayList<>();
            if ("abomination".equals(heroId)) {
                for (SkillDef s : hd.skills) skills.add(s.id);
            } else {
                List<String> all = new ArrayList<>(hd.skills.length);
                for (SkillDef s : hd.skills) all.add(s.id);
                Collections.shuffle(all, rng);
                for (int i = 0; i < Math.min(4, all.size()); i++) skills.add(all.get(i));
            }
            List<String> legalTrinkets = new ArrayList<>();
            for (TrinketDef td : gd.trinkets.values()) {
                if (td.allowsHero(heroId)) legalTrinkets.add(td.id);
            }
            Collections.shuffle(legalTrinkets, rng);
            List<String> pickedTrinkets = new ArrayList<>(2);
            for (int i = 0; i < Math.min(2, legalTrinkets.size()); i++) pickedTrinkets.add(legalTrinkets.get(i));
            members.add(new HeroLoadout(heroId, skills, pickedTrinkets, VARIANTS[rng.nextInt(VARIANTS.length)]));
        }
        return new TeamConfig("Random-" + rng.nextInt(100_000), members);
    }

    private static TeamConfig mutateTeam(TeamConfig base, Random rng) {
        GameData gd = GameData.get();
        List<HeroLoadout> members = new ArrayList<>(base.heroes);
        int slot = rng.nextInt(members.size());
        HeroLoadout m = members.get(slot);
        HeroDef hd = gd.heroes.get(m.heroId);
        List<String> skills = new ArrayList<>(m.skills);
        List<String> trinkets = new ArrayList<>(m.trinkets);

        if (rng.nextBoolean() && !"abomination".equals(m.heroId) && !skills.isEmpty()) {
            List<String> alt = new ArrayList<>();
            for (SkillDef s : hd.skills) if (!skills.contains(s.id)) alt.add(s.id);
            if (!alt.isEmpty()) skills.set(rng.nextInt(skills.size()), alt.get(rng.nextInt(alt.size())));
        } else {
            List<String> altT = new ArrayList<>();
            for (TrinketDef td : gd.trinkets.values()) {
                if (td.allowsHero(m.heroId) && !trinkets.contains(td.id)) altT.add(td.id);
            }
            if (!altT.isEmpty() && !trinkets.isEmpty()) {
                trinkets.set(rng.nextInt(trinkets.size()), altT.get(rng.nextInt(altT.size())));
            }
        }
        members.set(slot, new HeroLoadout(m.heroId, skills, trinkets, m.variant));
        return new TeamConfig(base.name + "*", members);
    }

    private static String pickBotType(String teacherMode, int side, int gameId, Random rng) {
        return switch (teacherMode.toLowerCase(Locale.ROOT)) {
            case "astra" -> "Astra_bot";
            case "adaptive" -> "adaptive_stochastic";
            case "search" -> "search";
            case "mixed_s" -> ((gameId + side) % 2 == 0) ? "Astra_bot" : "adaptive_stochastic";
            case "selfplay" -> {
                if (side == 0) yield "neural_rich";
                int r = rng.nextInt(4);
                if (r < 2) yield "neural_rich";
                yield r == 2 ? "Astra_bot" : "adaptive_stochastic";
            }
            default -> throw new IllegalArgumentException("Unknown teacher mode: " + teacherMode);
        };
    }

    private static PlayerSpec buildPlayer(
            Random rng, int teamIdx, boolean randomTeam, boolean mutate,
            String botType, double timeBudget, int stepBudget, Path modelPath
    ) {
        TeamConfigStore.TeamEntry entry = TEAMS.get(teamIdx);
        TeamConfig team = entry.team().copy();
        Map<String, Object> opts = new LinkedHashMap<>(entry.botOptions());
        if (randomTeam) {
            team = randomLineup(rng);
            opts.clear();
            opts.put("profile", PROFILES.get(rng.nextInt(PROFILES.size())));
        } else if (mutate) {
            team = mutateTeam(team, rng);
        }
        if (stepBudget > 0) {
            opts.put("step_budget", stepBudget);
        } else {
            opts.put("step_budget", 0);
        }
        if (modelPath != null && "neural_rich".equals(botType)) {
            opts.put("model_path", modelPath.toString());
        }
        BotContext ctx = new BotContext(entry.id(), botType + ":" + entry.id(), null, team, opts, rng.nextLong(), timeBudget);
        return new PlayerSpec(team, ctx, botType);
    }

    private static Bot instantiate(PlayerSpec spec, int stepBudget) {
        Bot b = BotRegistry.instantiateBotClass(spec.botType, spec.ctx);
        b.setStepBudget(stepBudget);
        return b;
    }

    private static double extractTeacherProbTeam0(Bot bot, int side) {
        double score = Double.NaN;
        if (bot instanceof AstraBot) {
            Map<String, Object> st = bot.getLastSearchStats();
            if (st != null && st.get("best_score") instanceof Number num) {
                double s = num.doubleValue();
                if (Double.isFinite(s) && s > -1e9) {
                    // Astra utility is in [-5500, +5500], scaled around 5100 * tanh(0.5 * logOdds)
                    double norm = Math.max(-0.98, Math.min(0.98, s / 5100.0));
                    double pSide = 0.5 * (1.0 + norm);
                    return side == 0 ? pSide : (1.0 - pSide);
                }
            }
            return Double.NaN;
        }
        if (bot instanceof AdaptiveStochasticBot asb) {
            score = asb.lastHybridHeuristicScore();
        } else {
            Map<String, Object> st = bot.getLastSearchStats();
            if (st != null && st.get("best_score") instanceof Number num) score = num.doubleValue();
        }
        if (!Double.isFinite(score) || score <= -1e9 || score >= 1e9) return Double.NaN;
        double scaled = Math.max(-20.0, Math.min(20.0, score / 2000.0));
        double pSide = 1.0 / (1.0 + Math.exp(-scaled));
        return side == 0 ? pSide : (1.0 - pSide);
    }

    private static int playGame(
            Path file, int gameId, long seed, String teacherMode, boolean validation,
            double timeBudget, int stepBudget, int stride, Path modelPath
    ) throws IOException {
        Random rng = new Random(seed);
        boolean randomTeam = !validation && (gameId % 10 >= 7);
        int idx0 = validation ? (gameId % TEAMS.size()) : rng.nextInt(TEAMS.size());
        int idx1 = validation ? ((gameId * 7 + 3) % TEAMS.size()) : rng.nextInt(TEAMS.size());
        boolean mirror = !randomTeam && !validation && (gameId % 4 == 0);
        boolean mut0 = !validation && !randomTeam && (gameId % 10 == 5);
        boolean mut1 = !validation && !randomTeam && (gameId % 10 == 6);

        String bot0Type = pickBotType(teacherMode, 0, gameId, rng);
        String bot1Type = pickBotType(teacherMode, 1, gameId, rng);

        PlayerSpec p0 = buildPlayer(rng, idx0, randomTeam, mut0, bot0Type, timeBudget, stepBudget, modelPath);
        PlayerSpec p1 = mirror
                ? buildPlayer(rng, idx0, false, false, bot1Type, timeBudget, stepBudget, modelPath)
                : buildPlayer(rng, idx1, randomTeam, mut1, bot1Type, timeBudget, stepBudget, modelPath);

        ArenaEngine engine = new ArenaEngine(p0.team, p1.team, seed).cloneForSearch();
        Bot[] bots = {instantiate(p0, stepBudget), instantiate(p1, stepBudget)};
        RichPositionEncoder encoder = new RichPositionEncoder();
        List<Sample> samples = new ArrayList<>(32);
        int offset = rng.nextInt(Math.max(1, stride));

        try (Bot b0 = bots[0]; Bot b1 = bots[1]) {
            b0.onMatchStart(0, seed);
            b1.onMatchStart(1, seed);
            while (!engine.state.finished) {
                int side = engine.state.activeTeam;
                Bot bot = bots[side];
                Action action = bot.chooseAction(engine.getActionObservation(side), engine);
                if (engine.state.turnCount % stride == offset) {
                    encoder.encode(engine);
                    float[] flat = new float[RichPositionEncoder.FLAT_SIZE];
                    encoder.writeFlat(flat, 0);
                    double tp = extractTeacherProbTeam0(bot, side);
                    samples.add(new Sample(flat, Double.isFinite(tp) ? (float) tp : Float.NaN));
                }
                engine.step(action);
            }
        }

        float outcome = engine.state.winner == null ? 0.5f : (engine.state.winner == 0 ? 1.0f : 0.0f);
        Path temp = Files.createTempFile(file.getParent(), "rdat-", ".tmp");
        try {
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)))) {
                for (Sample s : samples) {
                    out.writeFloat(outcome);
                    out.writeFloat(Float.isFinite(s.teacherProb) ? s.teacherProb : outcome);
                    for (float v : s.flat) out.writeFloat(v);
                }
            }
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
        return samples.size();
    }

    public static void main(String[] args) throws Exception {
        Path outDir = null;
        String teacher = "astra";
        int count = 200;
        int workers = Math.max(1, Math.min(24, Runtime.getRuntime().availableProcessors() - 2));
        boolean validation = false;
        double timeBudget = 0.08;
        int stepBudget = 1200;
        int stride = 3;
        long baseSeed = 20261205L;
        Path modelPath = null;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--out" -> outDir = Path.of(args[++i]);
                case "--teacher" -> teacher = args[++i];
                case "--games" -> count = Integer.parseInt(args[++i]);
                case "--workers" -> workers = Integer.parseInt(args[++i]);
                case "--split" -> validation = "valid".equalsIgnoreCase(args[++i]);
                case "--budget" -> timeBudget = Double.parseDouble(args[++i]);
                case "--steps" -> stepBudget = Integer.parseInt(args[++i]);
                case "--stride" -> stride = Math.max(1, Integer.parseInt(args[++i]));
                case "--seed" -> baseSeed = Long.parseLong(args[++i]);
                case "--model" -> modelPath = Path.of(args[++i]);
                default -> throw new IllegalArgumentException("Unknown arg: " + args[i]);
            }
        }
        if (outDir == null) throw new IllegalArgumentException("--out is required");
        Files.createDirectories(outDir);

        final Path finalOut = outDir;
        final String finalTeacher = teacher;
        final boolean finalVal = validation;
        final double finalBudget = timeBudget;
        final int finalSteps = stepBudget;
        final int finalStride = stride;
        final Path finalModel = modelPath;

        long splitSalt = validation ? 999_983L : (baseSeed ^ (teacher.hashCode() * 31_337L));
        SplittableRandom seedGen = new SplittableRandom(splitSalt);
        long[] gameSeeds = new long[count];
        for (int i = 0; i < count; i++) gameSeeds[i] = seedGen.nextLong();

        System.out.printf(Locale.ROOT,
                "[Collector] teacher=%s split=%s games=%d workers=%d steps=%d budget=%.3fs stride=%d out=%s%n",
                teacher, validation ? "valid" : "train", count, workers, stepBudget, timeBudget, stride, outDir);

        long t0 = System.nanoTime();
        long totalPositions = 0;
        int skipped = 0;
        try (ExecutorService pool = Executors.newFixedThreadPool(workers)) {
            CompletionService<Integer> cs = new ExecutorCompletionService<>(pool);
            for (int i = 0; i < count; i++) {
                final int id = i;
                final long gSeed = gameSeeds[i];
                cs.submit(() -> {
                    Path shard = finalOut.resolve(id + ".rdat");
                    if (Files.exists(shard)) {
                        long sz = Files.size(shard);
                        if (sz > 0 && sz % RECORD_BYTES == 0) {
                            return -(int) (sz / RECORD_BYTES); // negative indicates resumed shard
                        }
                        Files.deleteIfExists(shard);
                    }
                    return playGame(shard, id, gSeed, finalTeacher, finalVal, finalBudget, finalSteps, finalStride, finalModel);
                });
            }
            for (int done = 1; done <= count; done++) {
                int res = cs.take().get();
                if (res < 0) {
                    skipped++;
                    totalPositions += -res;
                } else {
                    totalPositions += res;
                }
                if (done % Math.max(1, Math.min(50, count / 4)) == 0 || done == count) {
                    double sec = (System.nanoTime() - t0) * 1e-9;
                    System.out.printf(Locale.ROOT,
                            "[Collector] progress=%d/%d (resumed=%d) positions=%d elapsed=%.1fs (%.2f games/s)%n",
                            done, count, skipped, totalPositions, sec, (done - skipped) / Math.max(0.01, sec));
                }
            }
        }
    }
}
