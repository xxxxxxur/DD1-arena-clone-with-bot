package com.circus.bot;

import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.Action;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Generate games for the linear outcome fit. Range of seeds is independent of match validation. */
public final class AstraTrainingGames {
    public static void main(String[] args) throws Exception {
        Path output = Path.of(args[0]); int n = Integer.parseInt(args[1]), workers = Integer.parseInt(args[2]);
        var entries = TeamConfigStore.list().stream().sorted(Comparator.comparing(TeamConfigStore.TeamEntry::id)).toList();
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(output)));
             var pool = Executors.newFixedThreadPool(workers)) {
            var pending = new ArrayList<Future<byte[]>>();
            for (int g = 0; g < n; g++) {
                final int game = g;
                pending.add(pool.submit(() -> {
                    long seed = 5300000L + game;
                    var rng = new SplittableRandom(seed);
                    var a = entries.get(game % entries.size());
                    var b = rng.nextDouble() < .65 ? a : entries.get(rng.nextInt(entries.size()));
                    var e = new ArenaEngine(a.team().copy(), b.team().copy(), seed, 40).cloneForSearch();
                    var feat = new AstraPosition(); var rows = new ArrayList<float[]>();
                    try (var p0 = new CircusSearchBot(new BotContext(a.id(),"p0",null,a.team(),a.botOptions(),seed,null));
                         var p1 = new CircusSearchBot(new BotContext(b.id(),"p1",null,b.team(),b.botOptions(),seed,null))) {
                        p0.setStepBudget(140); p1.setStepBudget(140);
                        int phase = rng.nextInt(5);
                        while (!e.state.finished) {
                            int t = e.state.activeTeam; var p = t == 0 ? p0 : p1;
                            if ((phase++ % 5) == 0) rows.add(feat.encode(e).clone());
                            var obs = e.getActionObservation(t); Action act;
                            if (game % 4 == 0 || rng.nextDouble() < .15) act = p.chooseAction(obs, e);
                            else {
                                var ranked = p.orderedCandidates(e, t, 3, null, -1, obs.legalActions);
                                act = ranked.get(rng.nextDouble() < .13 ? rng.nextInt(ranked.size()) : 0).action();
                                if ("SURRENDER".equals(act.kind)) act = ranked.get(0).action();
                            }
                            e.step(act);
                        }
                    }
                    var bytes = new ByteArrayOutputStream();
                    try (var data = new DataOutputStream(bytes)) {
                        for (int j=0, take=Math.min(14,rows.size()); j<take; j++) {
                            data.writeFloat(game); data.writeFloat(e.state.winner == 0 ? 1 : 0);
                            var row = rows.get(j*rows.size()/take);
                            for (float x:row) data.writeFloat(x);
                        }
                    }
                    return bytes.toByteArray();
                }));
                if (pending.size() >= 4*workers || g == n-1) {
                    for (var f : pending) out.write(f.get());
                    pending.clear();
                }
            }
        }
    }
}
