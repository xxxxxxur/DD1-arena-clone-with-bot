package com.circus.bot;

import com.circus.bot.AdaptiveStochasticBot.Mode;
import com.circus.engine.Models.TeamConfig;
import com.circus.engine.Simulator;

import java.util.*;
import java.util.concurrent.*;

/**
 * Parallel mirrored head-to-head tournament benchmark comparing {@link AdaptiveStochasticBot}
 * against {@link CircusSearchBot} and {@link DeepSetsBot} across diverse compositions.
 */
public final class AdaptiveTournamentBenchmark {
    public static void main(String[] args) throws Exception {
        double budget = args.length > 0 ? Double.parseDouble(args[0]) : 0.25;
        int threads = Math.max(1, Math.min(6, Runtime.getRuntime().availableProcessors() / 2));
        String[] teams = {"direct_kill", "stun_kill", "iron_wall", "iron_hound", "bleed_damage_hybrid", "beginner_stress"};
        long[] seeds = {42L, 101L};

        System.out.printf("=== Parallel Mirrored Tournament (budget=%.2fs, threads=%d, %d games/series) ===%n%n",
                budget, threads, teams.length * seeds.length * 2);

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            runSeries(pool, "Adaptive(Balanced Hybrid-3) vs CircusSearchBot(Balanced)",
                    teams, seeds, budget, false, false);
            runSeries(pool, "Adaptive(DeepSets Hybrid-3) vs CircusSearchBot(Balanced)",
                    teams, seeds, budget, true, false);
            runSeries(pool, "Adaptive(DeepSets Hybrid-3) vs DeepSetsBot",
                    teams, seeds, budget, true, true);
        } finally {
            pool.shutdown();
        }
    }

    private record GameOutcome(String teamId, int result) {} // +1 win, -1 loss, 0 draw

    private static void runSeries(
            ExecutorService pool,
            String title,
            String[] teamIds,
            long[] seeds,
            double budget,
            boolean adaptiveUsesDeepSets,
            boolean oppIsDeepSets
    ) throws Exception {
        System.out.println("--- " + title + " ---");
        long t0 = System.nanoTime();
        List<Future<GameOutcome>> futures = new ArrayList<>();

        for (String tid : teamIds) {
            TeamConfig baseTeam = TeamConfigStore.get(tid).team();
            for (long seed : seeds) {
                for (int side = 0; side < 2; side++) {
                    final int s = side;
                    futures.add(pool.submit(() -> {
                        AdaptiveStochasticBot adaptive = new AdaptiveStochasticBot(
                                "Adaptive", budget, Mode.HYBRID_3, 3, true,
                                adaptiveUsesDeepSets, 8, "balanced", null
                        );
                        Bot opp = oppIsDeepSets
                                ? new DeepSetsBot(new BotContext("opp", "DeepSets", null, baseTeam.copy(),
                                        Map.of("time_budget", budget), seed, budget))
                                : new CircusSearchBot("Search", budget, "balanced", seed, null, 8, 12, 8);
                        try {
                            Bot b0 = (s == 0) ? adaptive : opp;
                            Bot b1 = (s == 0) ? opp : adaptive;
                            Simulator.MatchResult mr = Simulator.runMatch(
                                    b0, b1, baseTeam.copy(), baseTeam.copy(), seed, 25, false
                            );
                            int res = (mr.winner() < 0) ? 0 : (mr.winner() == s ? 1 : -1);
                            return new GameOutcome(tid, res);
                        } finally {
                            adaptive.close();
                            opp.close();
                        }
                    }));
                }
            }
        }

        Map<String, int[]> perTeam = new LinkedHashMap<>();
        for (String tid : teamIds) perTeam.put(tid, new int[3]);
        int wins = 0, losses = 0, draws = 0;

        for (Future<GameOutcome> f : futures) {
            GameOutcome g = f.get();
            int[] cnt = perTeam.get(g.teamId());
            if (g.result() > 0) { wins++; cnt[0]++; }
            else if (g.result() < 0) { losses++; cnt[1]++; }
            else { draws++; cnt[2]++; }
        }

        for (Map.Entry<String, int[]> e : perTeam.entrySet()) {
            int[] c = e.getValue();
            System.out.printf("  %-22s: %dW - %dL - %dD%n", e.getKey(), c[0], c[1], c[2]);
        }

        double sec = (System.nanoTime() - t0) / 1_000_000_000.0;
        int total = wins + losses + draws;
        double scorePct = total > 0 ? 100.0 * (wins + 0.5 * draws) / total : 0.0;
        System.out.printf("  TOTAL: %dW - %dL - %dD (score=%.1f%%, elapsed=%.1fs)%n%n",
                wins, losses, draws, scorePct, sec);
    }
}
