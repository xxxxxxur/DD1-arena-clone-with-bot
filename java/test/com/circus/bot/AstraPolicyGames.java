package com.circus.bot;

import com.circus.engine.ArenaEngine;
import com.circus.engine.GameData;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Label complete legal choice sets with an Astra search; game IDs are the unit of the data split. */
public final class AstraPolicyGames {
    public static void main(String[] args) throws Exception {
        Path file = Path.of(args[0]); int n = Integer.parseInt(args[1]), workers = Integer.parseInt(args[2]);
        int start = Integer.parseInt(args[3]), steps = Integer.parseInt(args[4]);
        String teacher = args.length == 6 ? args[5] : "Astra_bot";
        var teams = TeamConfigStore.list().stream().sorted(Comparator.comparing(TeamConfigStore.TeamEntry::id)).toList();
        var skills = new TreeSet<>(List.of("PASS", "MOVE"));
        for (var hero : GameData.get().heroes.values()) for (var s : hero.skills) skills.add(s.id);
        var names = List.copyOf(skills); var roles = new ArrayList<>(List.of(""));
        roles.addAll(GameData.get().heroOrder);
        Files.write(Path.of(file + ".skills"), names); Files.write(Path.of(file + ".roles"), roles);
        try (var pool = Executors.newFixedThreadPool(workers);
             var out = new BufferedOutputStream(Files.newOutputStream(file))) {
            var pending = new ArrayList<Future<byte[]>>();
            for (int idx = 0; idx < n; idx++) {
                final int game = start + idx;
                pending.add(pool.submit(() -> {
                    long seed = game * 5711L + 630000;
                    var rng = new SplittableRandom(seed);
                    var l = teams.get(game % teams.size());
                    var r = rng.nextDouble() < .6 ? l : teams.get(rng.nextInt(teams.size()));
                    var eng = new ArenaEngine(l.team().copy(),r.team().copy(), seed,40);
                    var feat = new AstraMoveFeatures();
                    var bytes = new ByteArrayOutputStream();
                    try (var p0 = (AdaptiveStochasticBot)BotRegistry.createFromTeam(l,teacher,"teacher",seed,null);
                         var p1 = (AdaptiveStochasticBot)BotRegistry.createFromTeam(r,teacher,"teacher",seed,null);
                         var outGame = new DataOutputStream(bytes)) {
                        p0.setStepBudget(steps); p1.setStepBudget(steps);
                        int turn = 0;
                        while (!eng.state.finished) {
                            int side = eng.state.activeTeam;
                            var p = side == 0 ? p0 : p1;
                            var obs = eng.getActionObservation(side);
                            var moves = p.deepExtender.orderedCandidates(eng,side,obs.legalActions.size(),null,-1,obs.legalActions)
                                    .stream().filter(m -> !m.action().kind.equals("SURRENDER")).toList();
                            var action = moves.get(0).action();
                            if (moves.size() > 1 && rng.nextDouble() < .30) {
                                action = p.chooseAction(obs,eng);
                                for (var m : moves) {
                                    feat.encode(eng,m.action(),m.score());
                                    outGame.writeInt(game); outGame.writeInt(turn);
                                    outGame.writeShort(names.indexOf(AstraMoveFeatures.key(m.action())));
                                    outGame.writeByte(roles.indexOf(feat.targetRole));
                                    outGame.writeByte(m.action().equals(action) ? 1 : 0);
                                    for (float x : feat.x) outGame.writeFloat(x);
                                }
                            } else if (rng.nextDouble() < .12) action = moves.get(rng.nextInt(Math.min(4,moves.size()))).action();
                            else if (p instanceof AstraBot parent && rng.nextDouble() < .75)
                                action = parent.rolloutMoves(eng,side,1,obs.legalActions).get(0).action();
                            eng.step(action); turn++;
                        }
                    }
                    return bytes.toByteArray();
                }));
                if (pending.size() >= workers*3 || idx == n-1) {
                    for (var f : pending) out.write(f.get());
                    pending.clear();
                }
            }
        }
    }
}
