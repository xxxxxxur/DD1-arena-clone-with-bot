package com.circus.bot;

import com.circus.engine.Simulator;
import java.util.*;
import java.util.concurrent.*;

/** Play each seed with Astra in both seats. A/B fixes the two lineups even when the bots swap. */
public final class AstraMirrorBenchmark {
    public static void main(String[] args) throws Exception {
        if (args.length < 5 || args.length > 8) throw new IllegalArgumentException(
                "steps firstSeed seedCount workers teamIdsCsv|all [opponentClass [secondsPerMove|- [candidateClass]]]");
        int steps = Integer.parseInt(args[0]), n = Integer.parseInt(args[2]);
        long first = Long.parseLong(args[1]);
        String opponentClass = args.length >= 6 ? args[5] : "adaptive_stochastic";
        Double seconds = args.length >= 7 && !args[6].equals("-") ? Double.valueOf(args[6]) : null;
        String candidateClass = args.length == 8 ? args[7] : "Astra_bot";
        String[] teams = args[4].equals("all")
                ? TeamConfigStore.list().stream().map(TeamConfigStore.TeamEntry::id).sorted().toArray(String[]::new)
                : args[4].split(",");
        System.out.println("team,seed,astra_seat,winner,rounds,reason,steps");
        try (var pool = Executors.newFixedThreadPool(Integer.parseInt(args[3]))) {
            var results = new ExecutorCompletionService<String>(pool);
            for (String team : teams) {
                String[] ids = team.split("/", -1);
                if (ids.length > 2) throw new IllegalArgumentException("Expected team or team0/team1: " + team);
                var left = Objects.requireNonNull(TeamConfigStore.get(ids[0]), ids[0]);
                var right = ids.length == 1 ? left : Objects.requireNonNull(TeamConfigStore.get(ids[1]), ids[1]);
                for (int i = 0; i < n; i++) for (int seat = 0; seat < 2; seat++) {
                    final long seed = first + i;
                    final int s = seat;
                    results.submit(() -> {
                        try (Bot astra = BotRegistry.createFromTeam(s == 0 ? left : right, candidateClass, "Candidate", seed, seconds);
                             Bot opponent = BotRegistry.createFromTeam(s == 0 ? right : left, opponentClass, "Opponent", seed, seconds)) {
                            astra.setStepBudget(steps);
                            opponent.setStepBudget(steps);
                            var r = Simulator.runMatch(s == 0 ? astra : opponent, s == 0 ? opponent : astra,
                                    left.team().copy(), right.team().copy(), seed, 40, false);
                            return String.join(",", team, ""+seed, ""+s, ""+r.winner(), ""+r.rounds(), r.winReason(), ""+steps);
                        }
                    });
                }
            }
            for (int k = 0; k < 2*n*teams.length; k++) System.out.println(results.take().get());
        }
    }
}
