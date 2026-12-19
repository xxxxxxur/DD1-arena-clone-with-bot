package com.circus.championship;

import com.circus.Config;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.*;
import com.circus.engine.Simulator;
import com.circus.util.Json;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Headless Best-of-3 (BO3) Championship Tournament Engine.
 *
 * Each series runs full P1 -> B1 -> P2 -> P3 simultaneous BP (with Game 2 & 3 fearless self-locking
 * of previous P1/P2 picks), automatic loadout construction, and 0.25s-timeout-enforced combat
 * (on timeout, a random selectable hero executes PASS).
 */
public final class ChampionshipSimulator {
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
            .withZone(ZoneId.systemDefault());

    private ChampionshipSimulator() {}

    public record SeriesResult(
            long seed,
            String bot0Id,
            String bot1Id,
            String bot0Name,
            String bot1Name,
            int seriesWinner,
            int score0,
            int score1,
            int gamesPlayed,
            int totalRounds,
            int totalTurns,
            int deathblowKills,
            int heartAttackKills,
            int team0Timeouts,
            int team1Timeouts,
            List<Map<String, Object>> gameSummaries,
            Map<String, Object> sampleReplay,
            double elapsedMs
    ) {}

    public static SeriesResult runSingleSeries(
            String bot0Id,
            String bot1Id,
            long seed,
            int maxRounds,
            boolean recordSampleReplay
    ) {
        return runSingleSeries(bot0Id, bot1Id, seed, maxRounds, recordSampleReplay, "time", null, null);
    }

    public static SeriesResult runSingleSeries(
            String bot0Id,
            String bot1Id,
            long seed,
            int maxRounds,
            boolean recordSampleReplay,
            String budgetMode,
            Double timeBudgetSec,
            Integer stepBudget
    ) {
        long tStart = System.nanoTime();
        boolean isStepMode = "steps".equalsIgnoreCase(budgetMode);
        Integer effSteps = isStepMode
                ? (stepBudget != null && stepBudget > 0 ? stepBudget : 5000)
                : null;
        Double effTime = !isStepMode
                ? (timeBudgetSec != null && timeBudgetSec > 0 ? timeBudgetSec : ChampionshipBot.CHAMPIONSHIP_BUDGET_SEC)
                : 15.0;
        long actionTimeoutMs = isStepMode
                ? 15_000L
                : Math.max(100L, Math.round(effTime * 1000.0));
        ChampionshipBot bot0 = ChampionshipRegistry.create(bot0Id, null, seed ^ 0x1111L, effTime, effSteps);
        ChampionshipBot bot1 = ChampionshipRegistry.create(bot1Id, null, seed ^ 0x2222L, effTime, effSteps);
        try {
            DraftState draft = new DraftState();
            SplittableRandom rng = new SplittableRandom(seed ^ 0x55AA55AAL);

            int totalRounds = 0;
            int totalTurns = 0;
            int dbKills = 0;
            int haKills = 0;
            int[] timeouts = new int[2];
            List<Map<String, Object>> gameSummaries = new ArrayList<>(3);
            Map<String, Object> lastReplay = null;

            while (draft.getSeriesWinner() == null) {
                int gameNum = draft.getSeriesGame();
                long gameSeed = seed + gameNum * 100_003L;

                // 1. Run full P1 -> B1 -> P2 -> P3 simultaneous BP
                while (draft.getStep().isDraftActionStep()) {
                    DraftState.DraftSnapshot snap0 = draft.snapshotFor(0);
                    DraftState.DraftSnapshot snap1 = draft.snapshotFor(1);
                    List<String> sub0 = ChampionshipTimeoutExecutor.chooseDraftWithTimeout(
                            bot0, snap0, 0, gameSeed ^ 0xA0L, ChampionshipBot.CHAMPIONSHIP_TIMEOUT_MS);
                    List<String> sub1 = ChampionshipTimeoutExecutor.chooseDraftWithTimeout(
                            bot1, snap1, 1, gameSeed ^ 0xB1L, ChampionshipBot.CHAMPIONSHIP_TIMEOUT_MS);
                    String err0 = draft.submit(0, sub0);
                    if (err0 != null) throw new IllegalStateException("Bot0 draft error: " + err0);
                    String err1 = draft.submit(1, sub1);
                    if (err1 != null) throw new IllegalStateException("Bot1 draft error: " + err1);
                }

                // 2. Build 4-hero loadouts
                TeamConfig cfg0 = bot0.buildLoadout(draft.getPicks(0), draft.snapshotFor(0), 0, gameSeed);
                TeamConfig cfg1 = bot1.buildLoadout(draft.getPicks(1), draft.snapshotFor(1), 1, gameSeed + 17);
                draft.enterCombat();

                // 3. Run combat with strict 0.25s bot timeout (timeout -> random hero PASS)
                ArenaEngine engine = new ArenaEngine(cfg0, cfg1, gameSeed, maxRounds);
                bot0.onMatchStart(0, gameSeed);
                bot1.onMatchStart(1, gameSeed);

                boolean recThis = recordSampleReplay && (gameNum == 1);
                List<Map<String, Object>> frames = recThis ? new ArrayList<>(64) : null;
                if (recThis) {
                    List<Map<String, Object>> initEvs = new ArrayList<>();
                    for (CombatEvent e : engine.consumeInitEvents()) initEvs.add(e.toMap());
                    Map<String, Object> f0 = new LinkedHashMap<>();
                    f0.put("step", 0);
                    f0.put("action", null);
                    f0.put("events", initEvs);
                    f0.put("obs0", engine.getObservation(0).toMap());
                    frames.add(f0);
                } else {
                    engine.consumeInitEvents();
                }

                int stepIdx = 0;
                while (!engine.state.finished) {
                    int active = engine.state.activeTeam;
                    ChampionshipBot cur = (active == 0) ? bot0 : bot1;
                    Observation obs = cur.requiresUnitObservations()
                            ? engine.getObservation(active) : engine.getActionObservation(active);
                    ChampionshipTimeoutExecutor.TimedActionResult res =
                            ChampionshipTimeoutExecutor.chooseActionWithTimeout(
                                    cur, obs, engine, actionTimeoutMs, rng);
                    if (res.timedOut()) timeouts[active]++;

                    List<CombatEvent> evs = engine.step(res.action());
                    stepIdx++;
                    for (CombatEvent ev : evs) {
                        if ("DEATHBLOW".equals(ev.type)) {
                            if ("heart_attack".equals(ev.data.get("cause"))) haKills++;
                            else dbKills++;
                        }
                    }

                    if (recThis) {
                        List<Map<String, Object>> evList = new ArrayList<>(evs.size());
                        for (CombatEvent e : evs) evList.add(e.toMap());
                        Map<String, Object> fr = new LinkedHashMap<>();
                        fr.put("step", stepIdx);
                        fr.put("action", res.action().toMap());
                        fr.put("events", evList);
                        fr.put("obs0", engine.getObservation(0).toMap());
                        frames.add(fr);
                    }
                }

                int winner = engine.state.winner != null ? engine.state.winner : 0;
                bot0.onMatchEnd(winner, engine.state.winReason);
                bot1.onMatchEnd(winner, engine.state.winReason);

                totalRounds += engine.state.roundNum;
                totalTurns += engine.state.turnCount;

                if (recThis) {
                    lastReplay = new LinkedHashMap<>();
                    lastReplay.put("seed", gameSeed);
                    lastReplay.put("bot0", bot0.getName() + " [G" + gameNum + "]");
                    lastReplay.put("bot1", bot1.getName() + " [G" + gameNum + "]");
                    lastReplay.put("team0", cfg0.toMap());
                    lastReplay.put("team1", cfg1.toMap());
                    lastReplay.put("winner", winner);
                    lastReplay.put("win_reason", engine.state.winReason);
                    lastReplay.put("rounds", engine.state.roundNum);
                    lastReplay.put("frames", frames);
                }

                draft.recordGameResult(winner, engine.state.winReason, engine.state.roundNum);
                DraftState.GameRecord latest = draft.getHistory().get(draft.getHistory().size() - 1);
                gameSummaries.add(latest.toMap());

                if (draft.getSeriesWinner() == null) {
                    draft.startNextGame();
                }
            }

            int[] sc = draft.getSeriesScore();
            double elapsedMs = (System.nanoTime() - tStart) / 1_000_000.0;
            return new SeriesResult(
                    seed,
                    bot0Id,
                    bot1Id,
                    bot0.getName(),
                    bot1.getName(),
                    draft.getSeriesWinner(),
                    sc[0],
                    sc[1],
                    draft.getHistory().size(),
                    totalRounds,
                    totalTurns,
                    dbKills,
                    haKills,
                    timeouts[0],
                    timeouts[1],
                    gameSummaries,
                    lastReplay,
                    elapsedMs
            );
        } finally {
            bot0.close();
            bot1.close();
        }
    }

    public static Simulator.TournamentReport runChampionshipTournament(
            List<String> botIds,
            int seriesPerPair,
            int workers,
            long seed,
            int maxRounds,
            int saveReplays,
            Path replayDir,
            Path tournamentDir,
            Simulator.ProgressListener progressListener
    ) {
        return runChampionshipTournament(
                botIds, seriesPerPair, workers, seed, maxRounds, saveReplays, replayDir, tournamentDir,
                "time", null, null, progressListener
        );
    }

    public static Simulator.TournamentReport runChampionshipTournament(
            List<String> botIds,
            int seriesPerPair,
            int workers,
            long seed,
            int maxRounds,
            int saveReplays,
            Path replayDir,
            Path tournamentDir,
            String budgetMode,
            Double timeBudgetSec,
            Integer stepBudget,
            Simulator.ProgressListener progressListener
    ) {
        long t0 = System.nanoTime();
        List<String> effective = new ArrayList<>();
        for (String id : botIds) {
            if (id != null && !id.isBlank()) effective.add(id.trim());
        }
        if (effective.isEmpty()) {
            for (ChampionshipRegistry.Entry e : ChampionshipRegistry.entries()) {
                effective.add(e.id());
            }
        }
        boolean mirror = effective.size() == 1;
        List<String> participants = new ArrayList<>(effective);
        if (mirror) {
            participants.add(effective.get(0));
        }

        List<String> labels = new ArrayList<>(participants.size());
        for (int i = 0; i < participants.size(); i++) {
            ChampionshipRegistry.Entry e = ChampionshipRegistry.lookup(participants.get(i));
            String base = e != null ? e.labelZh() : participants.get(i);
            labels.add(mirror ? (base + " #" + (i + 1)) : base);
        }

        record SeriesTask(int idx, int i, int j, boolean swap, long matchSeed, boolean recordReplay) {}
        List<SeriesTask> tasks = new ArrayList<>();
        int idx = 0;
        int replayQuota = Math.max(0, saveReplays);
        for (int i = 0; i < participants.size(); i++) {
            for (int j = i + 1; j < participants.size(); j++) {
                for (int m = 0; m < seriesPerPair; m++) {
                    boolean swap = (m % 2 == 1);
                    long mSeed = seed + idx * 7919L + 131L;
                    boolean rec = idx < replayQuota;
                    tasks.add(new SeriesTask(idx, i, j, swap, mSeed, rec));
                    idx++;
                }
            }
        }

        int totalTasks = tasks.size();
        AtomicInteger doneCounter = new AtomicInteger(0);
        if (progressListener != null) progressListener.onProgress(0, totalTasks, 0.0);

        SeriesResult[] results = new SeriesResult[totalTasks];
        int poolSize = Math.max(1, Math.min(workers, Math.max(1, totalTasks)));
        ExecutorService exec = Executors.newFixedThreadPool(poolSize);
        try {
            List<Future<?>> futures = new ArrayList<>(totalTasks);
            for (SeriesTask task : tasks) {
                futures.add(exec.submit(() -> {
                    int a = task.swap ? task.j : task.i;
                    int b = task.swap ? task.i : task.j;
                    SeriesResult sr = runSingleSeries(
                            participants.get(a),
                            participants.get(b),
                            task.matchSeed,
                            maxRounds,
                            task.recordReplay,
                            budgetMode,
                            timeBudgetSec,
                            stepBudget
                    );
                    results[task.idx] = sr;
                    int done = doneCounter.incrementAndGet();
                    if (progressListener != null) {
                        double el = (System.nanoTime() - t0) / 1_000_000_000.0;
                        progressListener.onProgress(done, totalTasks, el);
                    }
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (Exception e) {
                    throw new RuntimeException("Championship series failed: " + e.getMessage(), e);
                }
            }
        } finally {
            exec.shutdownNow();
        }

        // Aggregate ELO, winrates, head-to-head, replays, match records
        Map<String, Double> elo = new LinkedHashMap<>();
        Map<String, Integer> wins = new LinkedHashMap<>();
        Map<String, Integer> losses = new LinkedHashMap<>();
        Map<String, Integer> gamesWon = new LinkedHashMap<>();
        Map<String, Integer> gamesLost = new LinkedHashMap<>();
        Map<String, Integer> botTimeouts = new LinkedHashMap<>();
        Map<String, Map<String, Integer>> h2h = new LinkedHashMap<>();

        for (String lbl : labels) {
            elo.put(lbl, 1500.0);
            wins.put(lbl, 0);
            losses.put(lbl, 0);
            gamesWon.put(lbl, 0);
            gamesLost.put(lbl, 0);
            botTimeouts.put(lbl, 0);
            Map<String, Integer> row = new LinkedHashMap<>();
            for (String opp : labels) row.put(opp, 0);
            h2h.put(lbl, row);
        }

        List<String> savedReplays = new ArrayList<>();
        List<Map<String, Object>> matchMaps = new ArrayList<>(totalTasks);
        int sumRounds = 0;
        int sumGames = 0;
        int totalDb = 0;
        int totalHa = 0;

        for (int k = 0; k < totalTasks; k++) {
            SeriesTask task = tasks.get(k);
            SeriesResult sr = results[k];
            String l0 = labels.get(task.swap ? task.j : task.i);
            String l1 = labels.get(task.swap ? task.i : task.j);

            String winLabel = sr.seriesWinner == 0 ? l0 : l1;
            String loseLabel = sr.seriesWinner == 0 ? l1 : l0;

            wins.merge(winLabel, 1, Integer::sum);
            losses.merge(loseLabel, 1, Integer::sum);
            gamesWon.merge(l0, sr.score0, Integer::sum);
            gamesLost.merge(l0, sr.score1, Integer::sum);
            gamesWon.merge(l1, sr.score1, Integer::sum);
            gamesLost.merge(l1, sr.score0, Integer::sum);
            botTimeouts.merge(l0, sr.team0Timeouts, Integer::sum);
            botTimeouts.merge(l1, sr.team1Timeouts, Integer::sum);
            h2h.get(winLabel).merge(loseLabel, 1, Integer::sum);

            // Standard ELO update (K=32)
            double r0 = elo.get(l0);
            double r1 = elo.get(l1);
            double e0 = 1.0 / (1.0 + Math.pow(10.0, (r1 - r0) / 400.0));
            double s0 = sr.seriesWinner == 0 ? 1.0 : 0.0;
            elo.put(l0, r0 + 32.0 * (s0 - e0));
            elo.put(l1, r1 + 32.0 * ((1.0 - s0) - (1.0 - e0)));

            sumRounds += sr.totalRounds;
            sumGames += sr.gamesPlayed;
            totalDb += sr.deathblowKills;
            totalHa += sr.heartAttackKills;

            if (sr.sampleReplay != null && replayDir != null) {
                try {
                    Files.createDirectories(replayDir);
                    String fname = String.format("champ_bo3_%s_%03d.json", FILE_TS.format(Instant.now()), k + 1);
                    Path rp = replayDir.resolve(fname);
                    Files.writeString(rp, Json.stringify(sr.sampleReplay), StandardCharsets.UTF_8);
                    savedReplays.add(rp.toString());
                } catch (Exception ignored) {}
            }

            Map<String, Object> mm = new LinkedHashMap<>();
            mm.put("match_index", k);
            mm.put("seed", sr.seed);
            mm.put("championship_bo3", true);
            mm.put("rounds", sr.totalRounds);
            mm.put("turns", sr.totalTurns);
            mm.put("games_played", sr.gamesPlayed);
            mm.put("series_score", sr.score0 + "-" + sr.score1);
            mm.put("winner", sr.seriesWinner);
            mm.put("winner_name", winLabel);
            mm.put("loser_name", loseLabel);
            mm.put("win_reason", "bo3_" + sr.score0 + "_" + sr.score1);
            mm.put("team0_id", sr.bot0Id);
            mm.put("team0_name", l0);
            mm.put("team1_id", sr.bot1Id);
            mm.put("team1_name", l1);
            mm.put("team0_timeouts", sr.team0Timeouts);
            mm.put("team1_timeouts", sr.team1Timeouts);
            mm.put("games", sr.gameSummaries);
            mm.put("elapsed_ms", Math.rint(sr.elapsedMs * 100.0) / 100.0);
            matchMaps.add(mm);
        }

        // Build winrates map sorted by ELO descending
        List<String> sortedLabels = new ArrayList<>(labels);
        sortedLabels.sort((a, b) -> Double.compare(elo.get(b), elo.get(a)));

        Map<String, Double> sortedElo = new LinkedHashMap<>();
        Map<String, Map<String, Object>> winrates = new LinkedHashMap<>();
        for (String lbl : sortedLabels) {
            double rating = Math.rint(elo.get(lbl) * 10.0) / 10.0;
            sortedElo.put(lbl, rating);
            int w = wins.get(lbl);
            int l = losses.get(lbl);
            int tot = w + l;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("wins", w);
            row.put("losses", l);
            row.put("matches", tot);
            row.put("winrate", tot > 0 ? Math.rint((1000.0 * w) / tot) / 10.0 : 0.0);
            row.put("elo", rating);
            row.put("games_won", gamesWon.get(lbl));
            row.put("games_lost", gamesLost.get(lbl));
            row.put("timeouts", botTimeouts.get(lbl));
            winrates.put(lbl, row);
        }

        double elapsedSec = Math.max(0.001, (System.nanoTime() - t0) / 1_000_000_000.0);
        double avgRounds = sumGames > 0 ? Math.rint((10.0 * sumRounds) / sumGames) / 10.0 : 0.0;
        String tid = "champ_" + FILE_TS.format(Instant.now()) + "_" + seed;
        String createdAt = Instant.now().toString();

        String reportPath = null;
        Simulator.TournamentReport report = new Simulator.TournamentReport(
                tid,
                createdAt,
                totalTasks,
                Math.rint(elapsedSec * 100.0) / 100.0,
                Math.rint((totalTasks / elapsedSec) * 100.0) / 100.0,
                sortedElo,
                winrates,
                h2h,
                avgRounds,
                totalDb,
                totalHa,
                savedReplays,
                matchMaps,
                null
        );

        if (tournamentDir != null) {
            try {
                Files.createDirectories(tournamentDir);
                Path out = tournamentDir.resolve(tid + ".json");
                Map<String, Object> full = report.toFullReportMap();
                full.put("championship_mode", true);
                boolean isStepMode = "steps".equalsIgnoreCase(budgetMode);
                full.put("budget_mode", isStepMode ? "steps" : "time");
                if (isStepMode) {
                    full.put("step_budget", stepBudget != null && stepBudget > 0 ? stepBudget : 5000);
                } else {
                    full.put("bot_budget_sec", timeBudgetSec != null && timeBudgetSec > 0 ? timeBudgetSec : ChampionshipBot.CHAMPIONSHIP_BUDGET_SEC);
                }
                Files.writeString(out, Json.stringify(full), StandardCharsets.UTF_8);
                reportPath = out.toString();
            } catch (Exception ignored) {}
        }

        return new Simulator.TournamentReport(
                report.tournamentId(),
                report.createdAt(),
                report.totalMatches(),
                report.elapsedSec(),
                report.matchesPerSec(),
                report.eloRatings(),
                report.winrates(),
                report.headToHead(),
                report.avgRounds(),
                report.deathblowKills(),
                report.heartAttackKills(),
                report.sampleReplays(),
                report.matches(),
                reportPath
        );
    }
}
