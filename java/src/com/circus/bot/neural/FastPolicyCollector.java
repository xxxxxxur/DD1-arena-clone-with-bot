package com.circus.bot.neural;

import com.circus.bot.*;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * High-throughput joint collector for BOTH:
 * 1. {@code FastSkillPolicyNet} decision shards ({@code *.fdat}) with skill keys + target roles + 20-dim features.
 * 2. 94-dim {@link RichPositionEncoder} value shards ({@code *.rdat}) from the exact same games!
 *
 * Supports {@code astra}, {@code adaptive}, {@code mixed_s} (Astra vs Adaptive),
 * and {@code winner_only} filtering (optionally weight/filter policy samples toward the match winner!).
 */
public final class FastPolicyCollector {
    private static final List<TeamConfigStore.TeamEntry> TEAMS = TeamConfigStore.list();
    private static final List<String> PROFILES = new ArrayList<>(new TreeSet<>(CircusSearchBot.PROFILES.keySet()));

    record FastDecision(int side, int numActions, int chosenIdx, String[] keys, int[] roles, float[] feats) {}

    private static String pickBotType(String teacher, int side, int gameId) {
        return switch (teacher.toLowerCase(Locale.ROOT)) {
            case "astra" -> "Astra_bot";
            case "adaptive" -> "adaptive_stochastic";
            case "mixed_s" -> ((gameId + side) % 2 == 0) ? "Astra_bot" : "adaptive_stochastic";
            case "neural_vs_astra" -> ((gameId + side) % 2 == 0) ? "neural_rich" : "Astra_bot";
            case "selfplay_vs_astra" -> {
                int bucket = gameId % 10;
                if (bucket < 5) yield ((gameId + side) % 2 == 0) ? "neural_rich" : "Astra_bot";
                if (bucket < 8) yield "neural_rich";
                yield ((gameId + side) % 2 == 0) ? "Astra_bot" : "adaptive_stochastic";
            }
            default -> throw new IllegalArgumentException("Unknown teacher: " + teacher);
        };
    }

    private static Bot makeTeacher(
            Random rng, TeamConfigStore.TeamEntry entry, TeamConfig team, boolean randomTeam,
            String botType, int stepBudget, String modelPath, String fastPolicyPath
    ) {
        Map<String, Object> opts = new LinkedHashMap<>(entry.botOptions());
        if (randomTeam) {
            opts.clear();
            opts.put("profile", PROFILES.get(rng.nextInt(PROFILES.size())));
        }
        opts.put("step_budget", stepBudget);
        if ("neural_rich".equals(botType)) {
            if (modelPath != null && !modelPath.isBlank()) opts.put("model_path", modelPath);
            if (fastPolicyPath != null && !fastPolicyPath.isBlank()) opts.put("fast_policy_path", fastPolicyPath);
            opts.put("policy_path", "none");
        }
        BotContext ctx = new BotContext(entry.id(), botType + ":" + entry.id(), null, team, opts, rng.nextLong(), 0.15);
        Bot b = BotRegistry.instantiateBotClass(botType, ctx);
        b.setStepBudget(stepBudget);
        return b;
    }

    private static boolean hasAllyDd(ArenaEngine e, int side) {
        var units = e.state.teams[side];
        for (int i = 0, n = units.size(); i < n; i++) {
            UnitState u = units.get(i);
            if (u.alive && !u.isCorpse && u.atDeathsDoor) return true;
        }
        return false;
    }

    private static int[] playGame(
            Path fdatFile, Path rdatFile, int gameId, long seed,
            String teacher, boolean validation, int stepBudget, int policyStride, int valueStride,
            String modelPath, String fastPolicyPath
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
                makeTeacher(rng, e0, t0, randomTeam, pickBotType(teacher, 0, gameId), stepBudget, modelPath, fastPolicyPath),
                makeTeacher(rng, e1, t1, randomTeam, pickBotType(teacher, 1, gameId), stepBudget, modelPath, fastPolicyPath)
        };

        ArenaEngine engine = new ArenaEngine(t0, t1, seed).cloneForSearch();
        ActionPriorHelper priorHelper = new ActionPriorHelper();
        RichPositionEncoder posEnc = rdatFile != null ? new RichPositionEncoder() : null;

        List<FastDecision> fList = fdatFile != null ? new ArrayList<>(48) : null;
        List<float[]> vFlats = rdatFile != null ? new ArrayList<>(32) : null;
        List<Float> vProbs = rdatFile != null ? new ArrayList<>(32) : null;

        int pOff = rng.nextInt(Math.max(1, policyStride));
        int vOff = rng.nextInt(Math.max(1, valueStride));
        float[] xBuf = new float[FastSkillPolicyNet.D];

        try (Bot b0 = bots[0]; Bot b1 = bots[1]; ActionPriorHelper ph = priorHelper) {
            b0.onMatchStart(0, seed);
            b1.onMatchStart(1, seed);
            while (!engine.state.finished) {
                int side = engine.state.activeTeam;
                Observation obs = engine.getActionObservation(side);
                Action chosen = bots[side].chooseAction(obs, engine);

                if (fList != null && engine.state.turnCount % policyStride == pOff
                        && obs.legalActions.size() > 1 && chosen != null && !"SURRENDER".equals(chosen.kind)) {
                    List<ActionPriorHelper.PriorAction> cands = ph.scoreAll(engine, side, obs.legalActions);
                    if (cands.size() > 1) {
                        int chosenIdx = -1;
                        for (int i = 0; i < cands.size(); i++) {
                            if (cands.get(i).action().equals(chosen)) { chosenIdx = i; break; }
                        }
                        if (chosenIdx >= 0) {
                            boolean allyDd = hasAllyDd(engine, side);
                            int na = cands.size();
                            String[] keys = new String[na];
                            int[] roles = new int[na];
                            float[] feats = new float[na * FastSkillPolicyNet.D];
                            for (int i = 0; i < na; i++) {
                                var pa = cands.get(i);
                                keys[i] = FastSkillPolicyNet.actionKey(pa.action());
                                roles[i] = FastSkillPolicyNet.encode(engine, pa.action(), pa.prior(), allyDd, xBuf);
                                System.arraycopy(xBuf, 0, feats, i * FastSkillPolicyNet.D, FastSkillPolicyNet.D);
                            }
                            fList.add(new FastDecision(side, na, chosenIdx, keys, roles, feats));
                        }
                    }
                }

                if (posEnc != null && engine.state.turnCount % valueStride == vOff) {
                    posEnc.encode(engine);
                    float[] flat = new float[RichPositionEncoder.FLAT_SIZE];
                    posEnc.writeFlat(flat, 0);
                    vFlats.add(flat);
                    vProbs.add(extractProbTeam0(bots[side], side));
                }
                engine.step(chosen);
            }
        }

        int winner = engine.state.winner == null ? -1 : engine.state.winner;
        if (fdatFile != null && fList != null) {
            Path tmp = Files.createTempFile(fdatFile.getParent(), "fdat-", ".tmp");
            try {
                try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                    out.writeInt(winner);
                    out.writeInt(fList.size());
                    for (FastDecision fd : fList) {
                        out.writeByte(fd.side);
                        out.writeInt(fd.numActions);
                        out.writeInt(fd.chosenIdx);
                        for (int i = 0; i < fd.numActions; i++) {
                            out.writeUTF(fd.keys[i]);
                            out.writeByte(fd.roles[i]);
                            int off = i * FastSkillPolicyNet.D;
                            for (int j = 0; j < FastSkillPolicyNet.D; j++) out.writeFloat(fd.feats[off + j]);
                        }
                    }
                }
                Files.move(tmp, fdatFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        }

        if (rdatFile != null && vFlats != null) {
            float outcome = winner < 0 ? 0.5f : (winner == 0 ? 1.0f : 0.0f);
            Path tmp = Files.createTempFile(rdatFile.getParent(), "rdat-", ".tmp");
            try {
                try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                    for (int i = 0; i < vFlats.size(); i++) {
                        out.writeFloat(outcome);
                        float tp = vProbs.get(i);
                        out.writeFloat(Float.isFinite(tp) ? tp : outcome);
                        for (float f : vFlats.get(i)) out.writeFloat(f);
                    }
                }
                Files.move(tmp, rdatFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        return new int[]{fList != null ? fList.size() : 0, vFlats != null ? vFlats.size() : 0};
    }

    private static float extractProbTeam0(Bot bot, int side) {
        if (bot instanceof AstraBot || bot instanceof NeuralRichBot) {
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
        Path fOut = null, rOut = null;
        String teacher = "mixed_s";
        String modelPath = "", fastPolicyPath = "";
        int games = 600, workers = 24, steps = 2000, pStride = 1, vStride = 2;
        boolean validation = false;
        long seed = 902100L;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--policy-out" -> fOut = Path.of(args[++i]);
                case "--val-out" -> rOut = Path.of(args[++i]);
                case "--teacher" -> teacher = args[++i];
                case "--model" -> modelPath = args[++i];
                case "--fast-policy" -> fastPolicyPath = args[++i];
                case "--games" -> games = Integer.parseInt(args[++i]);
                case "--workers" -> workers = Integer.parseInt(args[++i]);
                case "--steps" -> steps = Integer.parseInt(args[++i]);
                case "--pstride" -> pStride = Math.max(1, Integer.parseInt(args[++i]));
                case "--vstride" -> vStride = Math.max(1, Integer.parseInt(args[++i]));
                case "--split" -> validation = "valid".equalsIgnoreCase(args[++i]);
                case "--seed" -> seed = Long.parseLong(args[++i]);
                default -> throw new IllegalArgumentException("Unknown arg: " + args[i]);
            }
        }
        if (fOut != null) Files.createDirectories(fOut);
        if (rOut != null) Files.createDirectories(rOut);

        final Path ff = fOut, rr = rOut;
        final String ft = teacher, fm = modelPath, ffp = fastPolicyPath;
        final boolean fv = validation;
        final int fs = steps, fps = pStride, fvs = vStride;

        SplittableRandom rng = new SplittableRandom(validation ? 661_111L : (seed ^ (teacher.hashCode() * 7919L)));
        long[] seeds = new long[games];
        for (int i = 0; i < games; i++) seeds[i] = rng.nextLong();

        System.out.printf(Locale.ROOT,
                "[JointCollector] teacher=%s split=%s games=%d workers=%d steps=%d pStride=%d vStride=%d%n",
                teacher, validation ? "valid" : "train", games, workers, steps, pStride, vStride);

        long t0 = System.nanoTime();
        long totDec = 0, totVal = 0;
        try (ExecutorService pool = Executors.newFixedThreadPool(workers)) {
            CompletionService<int[]> cs = new ExecutorCompletionService<>(pool);
            for (int i = 0; i < games; i++) {
                final int id = i;
                final long gs = seeds[i];
                cs.submit(() -> {
                    Path pf = ff != null ? ff.resolve(id + ".fdat") : null;
                    Path rf = rr != null ? rr.resolve(id + ".rdat") : null;
                    boolean pOk = (pf == null) || (Files.exists(pf) && Files.size(pf) >= 8);
                    boolean rOk = (rf == null) || (Files.exists(rf) && Files.size(rf) > 0 && Files.size(rf) % NeuralDataCollector.RECORD_BYTES == 0);
                    if (pOk && rOk) return new int[]{0, 0};
                    return playGame(pf, rf, id, gs, ft, fv, fs, fps, fvs, fm, ffp);
                });
            }
            for (int done = 1; done <= games; done++) {
                int[] c = cs.take().get();
                totDec += c[0];
                totVal += c[1];
                if (done % Math.max(1, Math.min(100, games / 4)) == 0 || done == games) {
                    double sec = (System.nanoTime() - t0) * 1e-9;
                    System.out.printf(Locale.ROOT,
                            "[JointCollector] progress=%d/%d decisions=%d valPos=%d elapsed=%.1fs (%.2f games/s)%n",
                            done, games, totDec, totVal, sec, done / Math.max(0.01, sec));
                }
            }
        }
    }
}
