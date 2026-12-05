package com.circus.bot.neural;

import com.circus.bot.*;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Parallel S-tier policy distillation collector.
 *
 * Plays high-budget S-tier games ({@code astra}, {@code adaptive}, or {@code mixed_s})
 * and records every sampled multi-action decision as:
 * {@code [int numActions, int chosenIdx, float[numActions * 40]]} in {@code <id>.pdat}.
 *
 * Optionally also writes value shards ({@code <id>.rdat}) from the same games if {@code --val-out} is set!
 */
public final class PolicyDataCollector {
    private static final List<TeamConfigStore.TeamEntry> TEAMS = TeamConfigStore.list();
    private static final List<String> PROFILES = new ArrayList<>(new TreeSet<>(CircusSearchBot.PROFILES.keySet()));

    record DecisionSample(int numActions, int chosenIdx, float[] feats) {}

    private static String pickBotType(String teacher, int side, int gameId) {
        return switch (teacher.toLowerCase(Locale.ROOT)) {
            case "astra" -> "Astra_bot";
            case "adaptive" -> "adaptive_stochastic";
            case "mixed_s" -> ((gameId + side) % 2 == 0) ? "Astra_bot" : "adaptive_stochastic";
            default -> throw new IllegalArgumentException("Unknown teacher: " + teacher);
        };
    }

    private static Bot makeTeacher(Random rng, TeamConfigStore.TeamEntry entry, TeamConfig team, boolean randomTeam, String botType, int stepBudget) {
        Map<String, Object> opts = new LinkedHashMap<>(entry.botOptions());
        if (randomTeam) {
            opts.clear();
            opts.put("profile", PROFILES.get(rng.nextInt(PROFILES.size())));
        }
        opts.put("step_budget", stepBudget);
        BotContext ctx = new BotContext(entry.id(), botType + ":" + entry.id(), null, team, opts, rng.nextLong(), 0.15);
        Bot b = BotRegistry.instantiateBotClass(botType, ctx);
        b.setStepBudget(stepBudget);
        return b;
    }

    private static int playAndRecord(
            Path pdatFile, Path rdatFile, int gameId, long seed,
            String teacher, boolean validation, int stepBudget, int stride
    ) throws IOException {
        Random rng = new Random(seed);
        boolean randomTeam = !validation && (gameId % 10 >= 7);
        int idx0 = validation ? (gameId % TEAMS.size()) : rng.nextInt(TEAMS.size());
        int idx1 = validation ? ((gameId * 7 + 5) % TEAMS.size()) : rng.nextInt(TEAMS.size());
        boolean mirror = !randomTeam && !validation && (gameId % 4 == 0);

        TeamConfigStore.TeamEntry e0 = TEAMS.get(idx0);
        TeamConfigStore.TeamEntry e1 = mirror ? e0 : TEAMS.get(idx1);
        TeamConfig t0 = randomTeam ? NeuralDataCollector.randomLineup(rng) : e0.team().copy();
        TeamConfig t1 = randomTeam ? NeuralDataCollector.randomLineup(rng) : (mirror ? t0.copy() : e1.team().copy());

        Bot[] bots = {
                makeTeacher(rng, e0, t0, randomTeam, pickBotType(teacher, 0, gameId), stepBudget),
                makeTeacher(rng, e1, t1, randomTeam, pickBotType(teacher, 1, gameId), stepBudget)
        };

        ArenaEngine engine = new ArenaEngine(t0, t1, seed).cloneForSearch();
        ActionPriorHelper priorHelper = new ActionPriorHelper();
        ActionFeatureEncoder actEnc = new ActionFeatureEncoder();
        RichPositionEncoder posEnc = rdatFile != null ? new RichPositionEncoder() : null;

        List<DecisionSample> pSamples = new ArrayList<>(32);
        List<float[]> vFlats = rdatFile != null ? new ArrayList<>(32) : null;
        List<Float> vProbs = rdatFile != null ? new ArrayList<>(32) : null;
        int offset = rng.nextInt(Math.max(1, stride));
        float[] rowScratch = new float[ActionFeatureEncoder.D];

        try (Bot b0 = bots[0]; Bot b1 = bots[1]; ActionPriorHelper ph = priorHelper) {
            b0.onMatchStart(0, seed);
            b1.onMatchStart(1, seed);
            while (!engine.state.finished) {
                int side = engine.state.activeTeam;
                Observation obs = engine.getActionObservation(side);
                Action chosen = bots[side].chooseAction(obs, engine);

                if (engine.state.turnCount % stride == offset && obs.legalActions.size() > 1 && chosen != null && !"SURRENDER".equals(chosen.kind)) {
                    List<ActionPriorHelper.PriorAction> cands = ph.scoreAll(engine, side, obs.legalActions);
                    if (cands.size() > 1) {
                        int chosenIdx = -1;
                        for (int i = 0; i < cands.size(); i++) {
                            if (cands.get(i).action().equals(chosen)) { chosenIdx = i; break; }
                        }
                        if (chosenIdx >= 0) {
                            actEnc.beginState(engine, side);
                            float[] feats = new float[cands.size() * ActionFeatureEncoder.D];
                            for (int i = 0; i < cands.size(); i++) {
                                var pa = cands.get(i);
                                actEnc.encode(engine, pa.action(), side, pa.prior(), rowScratch);
                                System.arraycopy(rowScratch, 0, feats, i * ActionFeatureEncoder.D, ActionFeatureEncoder.D);
                            }
                            pSamples.add(new DecisionSample(cands.size(), chosenIdx, feats));
                        }
                    }
                    if (posEnc != null) {
                        posEnc.encode(engine);
                        float[] flat = new float[RichPositionEncoder.FLAT_SIZE];
                        posEnc.writeFlat(flat, 0);
                        vFlats.add(flat);
                        vProbs.add(extractProbTeam0(bots[side], side));
                    }
                }
                engine.step(chosen);
            }
        }

        // Write .pdat atomically
        Path pTmp = Files.createTempFile(pdatFile.getParent(), "pdat-", ".tmp");
        try {
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(pTmp)))) {
                out.writeInt(pSamples.size());
                for (DecisionSample ds : pSamples) {
                    out.writeInt(ds.numActions);
                    out.writeInt(ds.chosenIdx);
                    for (float f : ds.feats) out.writeFloat(f);
                }
            }
            Files.move(pTmp, pdatFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(pTmp);
        }

        // Optionally write .rdat atomically
        if (rdatFile != null && vFlats != null) {
            float outcome = engine.state.winner == null ? 0.5f : (engine.state.winner == 0 ? 1.0f : 0.0f);
            Path rTmp = Files.createTempFile(rdatFile.getParent(), "rdat-", ".tmp");
            try {
                try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(rTmp)))) {
                    for (int i = 0; i < vFlats.size(); i++) {
                        out.writeFloat(outcome);
                        float tp = vProbs.get(i);
                        out.writeFloat(Float.isFinite(tp) ? tp : outcome);
                        for (float f : vFlats.get(i)) out.writeFloat(f);
                    }
                }
                Files.move(rTmp, rdatFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(rTmp);
            }
        }
        return pSamples.size();
    }

    private static float extractProbTeam0(Bot bot, int side) {
        if (bot instanceof AstraBot) {
            Map<String, Object> st = bot.getLastSearchStats();
            if (st != null && st.get("best_score") instanceof Number num) {
                double s = num.doubleValue();
                if (Double.isFinite(s) && s > -1e9) {
                    double pSide = 0.5 * (1.0 + Math.max(-0.98, Math.min(0.98, s / 5100.0)));
                    return (float) (side == 0 ? pSide : (1.0 - pSide));
                }
            }
            return Float.NaN;
        }
        double score = (bot instanceof AdaptiveStochasticBot asb) ? asb.lastHybridHeuristicScore() : Double.NaN;
        if (!Double.isFinite(score) || score <= -1e9 || score >= 1e9) return Float.NaN;
        double pSide = 1.0 / (1.0 + Math.exp(-Math.max(-20.0, Math.min(20.0, score / 2000.0))));
        return (float) (side == 0 ? pSide : (1.0 - pSide));
    }

    public static void main(String[] args) throws Exception {
        Path outDir = null;
        Path valOutDir = null;
        String teacher = "mixed_s";
        int games = 300;
        int workers = 24;
        int steps = 2000;
        int stride = 2;
        boolean validation = false;
        long seed = 445566L;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--out" -> outDir = Path.of(args[++i]);
                case "--val-out" -> valOutDir = Path.of(args[++i]);
                case "--teacher" -> teacher = args[++i];
                case "--games" -> games = Integer.parseInt(args[++i]);
                case "--workers" -> workers = Integer.parseInt(args[++i]);
                case "--steps" -> steps = Integer.parseInt(args[++i]);
                case "--stride" -> stride = Math.max(1, Integer.parseInt(args[++i]));
                case "--split" -> validation = "valid".equalsIgnoreCase(args[++i]);
                case "--seed" -> seed = Long.parseLong(args[++i]);
                default -> throw new IllegalArgumentException("Unknown arg: " + args[i]);
            }
        }
        if (outDir == null) throw new IllegalArgumentException("--out is required");
        Files.createDirectories(outDir);
        if (valOutDir != null) Files.createDirectories(valOutDir);

        final Path fOut = outDir, fValOut = valOutDir;
        final String fTeacher = teacher;
        final boolean fVal = validation;
        final int fSteps = steps, fStride = stride;

        SplittableRandom rng = new SplittableRandom(validation ? 777_773L : (seed ^ (teacher.hashCode() * 1337L)));
        long[] seeds = new long[games];
        for (int i = 0; i < games; i++) seeds[i] = rng.nextLong();

        System.out.printf(Locale.ROOT,
                "[PolicyCollector] teacher=%s split=%s games=%d workers=%d steps=%d stride=%d out=%s%n",
                teacher, validation ? "valid" : "train", games, workers, steps, stride, outDir);

        long t0 = System.nanoTime();
        long totalDecisions = 0;
        try (ExecutorService pool = Executors.newFixedThreadPool(workers)) {
            CompletionService<Integer> cs = new ExecutorCompletionService<>(pool);
            for (int i = 0; i < games; i++) {
                final int id = i;
                final long gs = seeds[i];
                cs.submit(() -> {
                    Path pf = fOut.resolve(id + ".pdat");
                    Path rf = fValOut != null ? fValOut.resolve(id + ".rdat") : null;
                    if (Files.exists(pf) && Files.size(pf) >= 4 && (rf == null || Files.exists(rf))) {
                        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(pf)))) {
                            return in.readInt();
                        }
                    }
                    return playAndRecord(pf, rf, id, gs, fTeacher, fVal, fSteps, fStride);
                });
            }
            for (int done = 1; done <= games; done++) {
                totalDecisions += cs.take().get();
                if (done % Math.max(1, Math.min(50, games / 4)) == 0 || done == games) {
                    double sec = (System.nanoTime() - t0) * 1e-9;
                    System.out.printf(Locale.ROOT,
                            "[PolicyCollector] progress=%d/%d decisions=%d elapsed=%.1fs (%.2f games/s)%n",
                            done, games, totalDecisions, sec, done / Math.max(0.01, sec));
                }
            }
        }
    }
}
