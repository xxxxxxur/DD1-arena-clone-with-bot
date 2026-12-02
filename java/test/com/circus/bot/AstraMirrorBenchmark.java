package com.circus.bot;

import com.circus.engine.Simulator;
import java.util.*;
import java.util.concurrent.*;

/** Same loadout, same game seed, both seats; stdout is one CSV row per completed game. */
public final class AstraMirrorBenchmark {
    public static void main(String[] args) throws Exception {
        if (args.length != 5) throw new IllegalArgumentException("steps firstSeed seedCount workers teamIdsCsv|all");
        int steps = Integer.parseInt(args[0]), n = Integer.parseInt(args[2]);
        long first = Long.parseLong(args[1]);
        String[] teams = args[4].equals("all")
                ? TeamConfigStore.list().stream().map(TeamConfigStore.TeamEntry::id).sorted().toArray(String[]::new)
                : args[4].split(",");
        System.out.println("team,seed,astra_seat,winner,rounds,reason,steps");
        try (var pool = Executors.newFixedThreadPool(Integer.parseInt(args[3]))) {
            var results = new ExecutorCompletionService<String>(pool);
            for (int i = 0; i < n; i++) for (String team : teams) for (int seat = 0; seat < 2; seat++) {
                final long seed = first + i;
                final int s = seat;
                results.submit(() -> {
                    var entry = Objects.requireNonNull(TeamConfigStore.get(team), team);
                    try (Bot astra = BotRegistry.createFromTeam(entry, "Astra_bot", "Astra", seed, null);
                         Bot adaptive = BotRegistry.createFromTeam(entry, "adaptive_stochastic", "Adaptive", seed, null)) {
                        astra.setStepBudget(steps); adaptive.setStepBudget(steps);
                        var r = Simulator.runMatch(s == 0 ? astra : adaptive, s == 0 ? adaptive : astra,
                                entry.team().copy(), entry.team().copy(), seed, 40, false);
                        return String.join(",", team, ""+seed, ""+s, ""+r.winner(), ""+r.rounds(), r.winReason(), ""+steps);
                    }
                });
            }
            for (int k = 0; k < 2*n*teams.length; k++) System.out.println(results.take().get());
        }
    }
}
