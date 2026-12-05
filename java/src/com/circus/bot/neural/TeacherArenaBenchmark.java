package com.circus.bot.neural;

import com.circus.bot.*;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.*;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/**
 * Paired-seat benchmark & CPU verification suite for the Neural Training Lab.
 *
 * Modes:
 * 1. {@code --microbench}: Verifies antisymmetry, finite-difference gradient correctness,
 *    and single-thread CPU evaluation latency (microseconds per leaf).
 * 2. Paired match arena: Evaluates Bot A vs Bot B on identical lineups and seeds with swapped
 *    seats under exact wall-clock budget (e.g. {@code -Dcircus.budget.mode=time --budget 0.25 --steps 0})
 *    or deterministic step budget.
 */
public final class TeacherArenaBenchmark {
    private static final List<TeamConfigStore.TeamEntry> TEAMS = TeamConfigStore.list();

    record MatchOutcome(
            double pointsA,
            long nodesA, long nodesB,
            long depthA, long depthB,
            long turnsA, long turnsB,
            long nanosA, long nanosB,
            int rounds
    ) {}

    private static void runMicrobench() {
        System.out.println("=== RichDeepSetsNet Correctness & CPU Microbenchmark ===");
        RichDeepSetsNet net = new RichDeepSetsNet(32, 32, 42L);

        // 1. Create a realistic mid-battle position with buffs, DoTs, trinkets, guard, mark, etc.
        TeamConfig t0 = TEAMS.get(0).team().copy();
        TeamConfig t1 = TEAMS.get(Math.min(1, TEAMS.size() - 1)).team().copy();
        ArenaEngine engine = new ArenaEngine(t0, t1, 12345L).cloneForSearch();
        Random rng = new Random(99L);
        for (int step = 0; step < 10 && !engine.state.finished; step++) {
            List<Action> legal = engine.getLegalActions(engine.state.activeTeam);
            if (legal.isEmpty()) break;
            engine.stepLegalForSearch(legal.get(rng.nextInt(legal.size())));
        }

        // 2. Antisymmetry check
        RichDeepSetsNet.Evaluator eval = net.newEvaluator();
        float z0 = eval.evaluateLogit(engine, 0);
        float z1 = eval.evaluateLogit(engine, 1);
        float symErr = Math.abs(z0 + z1);
        System.out.printf(Locale.ROOT, "Antisymmetry check: z0=%.6f z1=%.6f |z0+z1|=%.2e%n", z0, z1, symErr);
        if (symErr > 1e-5f) throw new AssertionError("Antisymmetry violated!");

        // 3. Analytical vs finite-difference gradient check
        RichPositionEncoder enc = new RichPositionEncoder();
        enc.encode(engine);
        float[] flat = new float[RichPositionEncoder.FLAT_SIZE];
        enc.writeFlat(flat, 0);
        RichDeepSetsNet.GradBuffer gb = new RichDeepSetsNet.GradBuffer(net);
        float target = 0.73f;
        gb.zero();
        net.accumulateSample(flat, 0, target, 1f, gb);

        double maxRelErr = 0.0;
        float eps = 1e-3f;
        // Check a slice of enc, head, and out weights
        for (int i = 0; i < Math.min(20, net.d); i++) {
            for (int j = 0; j < 4; j++) {
                float orig = net.enc[i][j];
                double lp = lossAt(net, flat, target, i, j, orig + eps, 0);
                double lm = lossAt(net, flat, target, i, j, orig - eps, 0);
                net.enc[i][j] = orig;
                double num = (lp - lm) / (2 * eps);
                double ana = gb.dEnc[i][j];
                double err = Math.abs(num - ana) / Math.max(1e-3, Math.abs(num) + Math.abs(ana));
                maxRelErr = Math.max(maxRelErr, err);
            }
        }
        for (int j = 0; j < net.h2; j++) {
            float orig = net.out[j];
            double lp = lossAt(net, flat, target, 0, j, orig + eps, 2);
            double lm = lossAt(net, flat, target, 0, j, orig - eps, 2);
            net.out[j] = orig;
            double num = (lp - lm) / (2 * eps);
            double ana = gb.dOut[j];
            double err = Math.abs(num - ana) / Math.max(1e-3, Math.abs(num) + Math.abs(ana));
            maxRelErr = Math.max(maxRelErr, err);
        }
        System.out.printf(Locale.ROOT, "Gradient check (analytic vs finite-diff): max_rel_err=%.4e%n", maxRelErr);
        if (maxRelErr > 2e-2) throw new AssertionError("Gradient check failed: " + maxRelErr);

        // 4. Single-thread CPU latency benchmark (encode + forward pass)
        int warmup = 10_000;
        int iters = 50_000;
        double sink = 0;
        for (int i = 0; i < warmup; i++) {
            sink += eval.evaluateTeam0Logit(engine);
        }
        // Cold (all rows forced changed by alternating two states)
        ArenaEngine engine2 = engine.cloneForSearch();
        List<Action> legal2 = engine2.getLegalActions(engine2.state.activeTeam);
        if (!legal2.isEmpty()) engine2.stepLegalForSearch(legal2.get(0));

        long tStart = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            sink += eval.evaluateTeam0Logit((i & 1) == 0 ? engine : engine2);
        }
        long elapsedNs = System.nanoTime() - tStart;
        double usPerEval = (elapsedNs / (double) iters) / 1000.0;

        // Also measure encode-only vs forward-only
        long tEnc0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            enc.encode((i & 1) == 0 ? engine : engine2);
            sink += enc.global[0];
        }
        double usEncode = ((System.nanoTime() - tEnc0) / (double) iters) / 1000.0;

        System.out.printf(Locale.ROOT,
                "CPU Latency (D=%d, G=%d, H1=%d, H2=%d, params=%d): total=%.2f us/eval (encode=%.2f us, net=%.2f us) | throughput=%.0f evals/s (sink=%.1f)%n",
                net.d, net.g, net.h1, net.h2, net.parameterCount(),
                usPerEval, usEncode, Math.max(0.0, usPerEval - usEncode), 1e6 / usPerEval, sink);
    }

    private static double lossAt(RichDeepSetsNet net, float[] flat, float target, int i, int j, float val, int which) {
        if (which == 0) net.enc[i][j] = val;
        else net.out[j] = val;
        RichDeepSetsNet.GradBuffer tmp = new RichDeepSetsNet.GradBuffer(net);
        float z = net.forwardFlat(flat, 0, tmp);
        return (z > 0 ? z + Math.log1p(Math.exp(-z)) : Math.log1p(Math.exp(z))) - target * z;
    }

    private static Bot makeBot(
            String botType, String modelPath, String policyPath, String fastPolicyPath, String searchMode,
            TeamConfigStore.TeamEntry entry, long seed, double budget, int steps
    ) {
        Map<String, Object> opts = new LinkedHashMap<>(entry.botOptions());
        opts.put("step_budget", steps);
        if (modelPath != null && !modelPath.isBlank()) opts.put("model_path", modelPath);
        if (policyPath != null && !policyPath.isBlank()) opts.put("policy_path", policyPath);
        if (fastPolicyPath != null && !fastPolicyPath.isBlank()) opts.put("fast_policy_path", fastPolicyPath);
        if (searchMode != null && !searchMode.isBlank()) opts.put("search_mode", searchMode);
        BotContext ctx = new BotContext(entry.id(), botType + ":" + entry.id(), null, entry.team().copy(), opts, seed, budget);
        Bot bot = BotRegistry.instantiateBotClass(botType, ctx);
        bot.setStepBudget(steps);
        return bot;
    }

    private static MatchOutcome playPairGame(
            int gameIdx, long baseSeed,
            String botA, String modelA, String policyA, String fastPolicyA, String modeA,
            String botB, String modelB, String policyB, String fastPolicyB, String modeB,
            double budget, int steps, boolean mirrorOnly
    ) {
        int pair = gameIdx / 2;
        int sideA = gameIdx % 2;
        long seed = baseSeed + pair * 7919L;

        int idx0 = pair % TEAMS.size();
        int idx1 = mirrorOnly ? idx0 : ((pair % 2 == 0) ? idx0 : ((pair * 5 + 3) % TEAMS.size()));
        TeamConfigStore.TeamEntry e0 = TEAMS.get(idx0);
        TeamConfigStore.TeamEntry e1 = TEAMS.get(idx1);

        ArenaEngine engine = new ArenaEngine(e0.team().copy(), e1.team().copy(), seed).cloneForSearch();
        Bot[] bots = new Bot[2];
        bots[sideA] = makeBot(botA, modelA, policyA, fastPolicyA, modeA, sideA == 0 ? e0 : e1, seed + 11, budget, steps);
        bots[1 - sideA] = makeBot(botB, modelB, policyB, fastPolicyB, modeB, sideA == 0 ? e1 : e0, seed + 29, budget, steps);

        long[] nodes = new long[2], depth = new long[2], turns = new long[2], nanos = new long[2];
        try (Bot b0 = bots[0]; Bot b1 = bots[1]) {
            b0.onMatchStart(0, seed);
            b1.onMatchStart(1, seed);
            while (!engine.state.finished) {
                int side = engine.state.activeTeam;
                Bot bot = bots[side];
                Observation obs = engine.getActionObservation(side);
                long t0 = System.nanoTime();
                Action act = bot.chooseAction(obs, engine);
                long dt = System.nanoTime() - t0;
                if (obs.legalActions.size() > 1) {
                    int k = side == sideA ? 0 : 1;
                    turns[k]++;
                    nanos[k] += dt;
                    Map<String, Object> st = bot.getLastSearchStats();
                    if (st != null) {
                        if (st.get("nodes") instanceof Number n) nodes[k] += n.longValue();
                        if (st.get("depth") instanceof Number d) depth[k] += d.longValue();
                    }
                }
                engine.step(act);
            }
        }
        double ptsA = engine.state.winner == null ? 0.5 : (engine.state.winner == sideA ? 1.0 : 0.0);
        return new MatchOutcome(ptsA, nodes[0], nodes[1], depth[0], depth[1], turns[0], turns[1], nanos[0], nanos[1], engine.state.roundNum);
    }

    public static void main(String[] args) throws Exception {
        for (String a : args) {
            if ("--microbench".equals(a)) {
                runMicrobench();
                return;
            }
        }

        String botA = "neural_rich", modelA = "", policyA = "", fastPolicyA = "", modeA = "rollout";
        String botB = "Astra_bot", modelB = "", policyB = "", fastPolicyB = "", modeB = "";
        int games = 24;
        int workers = 8;
        double budget = 0.25;
        int steps = 0;
        long seed = 551001L;
        boolean mirrorOnly = false;
        String label = "";

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--botA" -> botA = args[++i];
                case "--modelA" -> modelA = args[++i];
                case "--policyA" -> policyA = args[++i];
                case "--fastPolicyA" -> fastPolicyA = args[++i];
                case "--modeA" -> modeA = args[++i];
                case "--botB" -> botB = args[++i];
                case "--modelB" -> modelB = args[++i];
                case "--policyB" -> policyB = args[++i];
                case "--fastPolicyB" -> fastPolicyB = args[++i];
                case "--modeB" -> modeB = args[++i];
                case "--games" -> games = Integer.parseInt(args[++i]);
                case "--workers" -> workers = Integer.parseInt(args[++i]);
                case "--budget" -> budget = Double.parseDouble(args[++i]);
                case "--steps" -> steps = Integer.parseInt(args[++i]);
                case "--seed" -> seed = Long.parseLong(args[++i]);
                case "--mirror-only" -> mirrorOnly = true;
                case "--label" -> label = args[++i];
                default -> throw new IllegalArgumentException("Unknown arg: " + args[i]);
            }
        }
        if (games % 2 != 0) games++;

        final String fBotA = botA, fModelA = modelA, fPolicyA = policyA, fFastA = fastPolicyA, fModeA = modeA;
        final String fBotB = botB, fModelB = modelB, fPolicyB = policyB, fFastB = fastPolicyB, fModeB = modeB;
        final double fBudget = budget;
        final int fSteps = steps;
        final long fSeed = seed;
        final boolean fMirror = mirrorOnly;

        long t0 = System.nanoTime();
        int wins = 0, losses = 0, draws = 0;
        long nA = 0, nB = 0, dA = 0, dB = 0, tA = 0, tB = 0, nsA = 0, nsB = 0, totRounds = 0;

        try (ExecutorService pool = Executors.newFixedThreadPool(workers)) {
            List<Future<MatchOutcome>> futs = new ArrayList<>(games);
            for (int g = 0; g < games; g++) {
                final int idx = g;
                futs.add(pool.submit(() -> playPairGame(idx, fSeed, fBotA, fModelA, fPolicyA, fFastA, fModeA, fBotB, fModelB, fPolicyB, fFastB, fModeB, fBudget, fSteps, fMirror)));
            }
            for (var f : futs) {
                MatchOutcome r = f.get();
                if (r.pointsA > 0.75) wins++;
                else if (r.pointsA < 0.25) losses++;
                else draws++;
                nA += r.nodesA; nB += r.nodesB;
                dA += r.depthA; dB += r.depthB;
                tA += r.turnsA; tB += r.turnsB;
                nsA += r.nanosA; nsB += r.nanosB;
                totRounds += r.rounds;
            }
        }

        double scorePct = (wins + 0.5 * draws) * 100.0 / games;
        double sec = (System.nanoTime() - t0) * 1e-9;
        String tag = label.isEmpty() ? (botA + (modeA.isEmpty() ? "" : "[" + modeA + "]") + " vs " + botB) : label;
        System.out.printf(Locale.ROOT,
                "[Bench] %s | W-L-D=%d-%d-%d (%.1f%%) | avgRounds=%.1f | budget=%s | elapsed=%.1fs%n",
                tag, wins, losses, draws, scorePct, totRounds / (double) games,
                steps > 0 ? (steps + "steps") : String.format(Locale.ROOT, "%.2fs", budget), sec);
        System.out.printf(Locale.ROOT,
                "   A (%s): avgMs=%.1f avgDepth=%.2f avgNodes=%.0f nps=%.0f (turns=%d)%n",
                botA, nsA / 1e6 / Math.max(1, tA), dA / (double) Math.max(1, tA),
                nA / (double) Math.max(1, tA), nA * 1e9 / Math.max(1, nsA), tA);
        System.out.printf(Locale.ROOT,
                "   B (%s): avgMs=%.1f avgDepth=%.2f avgNodes=%.0f nps=%.0f (turns=%d)%n",
                botB, nsB / 1e6 / Math.max(1, tB), dB / (double) Math.max(1, tB),
                nB / (double) Math.max(1, tB), nB * 1e9 / Math.max(1, nsB), tB);
    }
}
