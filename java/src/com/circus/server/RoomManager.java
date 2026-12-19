package com.circus.server;

import com.circus.Config;
import com.circus.bot.Bot;
import com.circus.bot.BotRegistry;
import com.circus.championship.ChampionshipBot;
import com.circus.championship.ChampionshipBotBase;
import com.circus.championship.ChampionshipRegistry;
import com.circus.championship.ChampionshipTimeoutExecutor;
import com.circus.championship.DraftState;
import com.circus.engine.ArenaEngine;
import com.circus.engine.GameData;
import com.circus.engine.Models.*;
import com.circus.server.HttpWsServer.WsSession;
import com.circus.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Multiplayer Room Manager: Local 2-Player PvP, Human vs Bot, Bot vs Bot Spectate,
 * and Best-of-3 (BO3) Championship Mode with Simultaneous Ban/Pick & 0.25s Bot Timeout.
 */
public final class RoomManager {
    public static final RoomManager INSTANCE = new RoomManager();

    private final ConcurrentHashMap<String, Room> rooms = new ConcurrentHashMap<>();
    private final SplittableRandom idRng = new SplittableRandom();

    public static final class Room {
        public final String roomId;
        public final String mode; // "pvp" | "vs_bot" | "bot_vs_bot"
        public final boolean championship;
        public final DraftState draft; // non-null when championship == true
        public volatile String arenaTier;
        public final String bot0Type;
        public final String bot1Type;
        public final String bot0Preset;
        public final String bot1Preset;
        public final boolean savePvbReplay;
        public volatile double botDelaySec = 1.65;

        public final TeamConfig[] teamConfigs = new TeamConfig[2];
        public final boolean[] ready = new boolean[2];
        public final String[] playerNames = new String[]{"Player 1", "Player 2"};

        public volatile ArenaEngine engine = null;
        public final Map<Integer, Bot> bots = new ConcurrentHashMap<>();
        public final Map<Integer, ChampionshipBot> champBots = new ConcurrentHashMap<>();
        public volatile String phase = "SETUP"; // DRAFT | SETUP | COMBAT | GAME_OVER | FINISHED
        public volatile boolean paused = false;

        // seat (0, 1, -1) -> connected WebSockets
        public final Map<Integer, Set<WsSession>> sockets = new ConcurrentHashMap<>();
        private final ReentrantLock lock = new ReentrantLock();
        private volatile Thread botLoopThread = null;
        private volatile Thread bvbDraftThread = null;
        private volatile int matchEpoch = 0;
        public volatile Map<String, Object> lastSearchStats = null;
        private long matchSeed = 0L;
        private List<Map<String, Object>> replayFrames = null;
        private int replayStepIdx = 0;
        private boolean replaySaved = false;

        private static final DateTimeFormatter REPLAY_TS_FMT =
                DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").withZone(ZoneId.systemDefault());

        public Room(String roomId, String mode, boolean championship, String arenaTier,
                    String bot0Type, String bot1Type, String bot0Preset, String bot1Preset,
                    boolean savePvbReplay) {
            this.roomId = roomId;
            this.mode = mode;
            this.championship = championship;
            this.draft = championship ? new DraftState() : null;
            this.arenaTier = arenaTier;
            this.bot0Type = bot0Type;
            this.bot1Type = bot1Type;
            this.bot0Preset = bot0Preset;
            this.bot1Preset = bot1Preset;
            this.savePvbReplay = savePvbReplay;
            if (championship) {
                this.phase = "DRAFT";
            }
            sockets.put(0, ConcurrentHashMap.newKeySet());
            sockets.put(1, ConcurrentHashMap.newKeySet());
            sockets.put(-1, ConcurrentHashMap.newKeySet());
        }

        public Map<String, Object> seatStatus() {
            return seatStatus(-1);
        }

        public Map<String, Object> seatStatus(int viewerSeat) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("room_id", roomId);
            m.put("mode", mode);
            m.put("championship", championship);
            m.put("save_pvb_replay", savePvbReplay);
            m.put("arena_tier", arenaTier);
            m.put("phase", phase);
            m.put("paused", paused);
            m.put("p0_connected", !sockets.get(0).isEmpty() || bots.containsKey(0));
            m.put("p1_connected", !sockets.get(1).isEmpty() || bots.containsKey(1));
            m.put("p0_ready", ready[0]);
            m.put("p1_ready", ready[1]);
            m.put("p0_name", playerNames[0]);
            m.put("p1_name", playerNames[1]);
            m.put("p0_team", teamConfigs[0] != null ? teamConfigs[0].toMap() : null);
            m.put("p1_team", teamConfigs[1] != null ? teamConfigs[1].toMap() : null);
            if (championship && draft != null) {
                m.put("draft", draft.toMapForViewer(viewerSeat));
                m.put("bot_timeout_ms", ChampionshipBot.CHAMPIONSHIP_TIMEOUT_MS);
            }
            return m;
        }

        public void broadcastRoomState() {
            for (int seat : new int[]{0, 1, -1}) {
                Set<WsSession> set = sockets.get(seat);
                if (set == null || set.isEmpty()) continue;
                Map<String, Object> msg = new LinkedHashMap<>();
                msg.put("type", "ROOM_STATE");
                msg.put("seat", seat);
                msg.put("room", seatStatus(seat));
                sendMany(set, msg);
            }
        }

        public void broadcastCombatUpdate(List<Map<String, Object>> events) {
            ArenaEngine eng = this.engine;
            if (eng == null) return;
            Map<String, Object> obs0 = null;
            Map<String, Object> obs1 = null;
            for (int seat : new int[]{0, 1, -1}) {
                Set<WsSession> set = sockets.get(seat);
                if (set == null || set.isEmpty()) continue;
                int viewer = (seat == 1) ? 1 : 0;
                Map<String, Object> obsMap;
                if (viewer == 0) {
                    if (obs0 == null) obs0 = eng.getObservation(0, true).toMap();
                    obsMap = obs0;
                } else {
                    if (obs1 == null) obs1 = eng.getObservation(1, true).toMap();
                    obsMap = obs1;
                }
                Map<String, Object> msg = new LinkedHashMap<>();
                msg.put("type", "COMBAT_UPDATE");
                msg.put("seat", seat);
                msg.put("viewer_team", viewer);
                msg.put("events", events);
                msg.put("observation", obsMap);
                msg.put("room", seatStatus(seat));
                if (lastSearchStats != null) {
                    msg.put("search_stats", lastSearchStats);
                }
                sendMany(set, msg);
            }
        }

        private void sendMany(Set<WsSession> set, Map<String, Object> payload) {
            String json = Json.stringify(payload);
            List<WsSession> dead = null;
            for (WsSession ws : set) {
                try {
                    ws.sendText(json);
                } catch (Exception e) {
                    if (dead == null) dead = new ArrayList<>();
                    dead.add(ws);
                }
            }
            if (dead != null) set.removeAll(dead);
        }

        // ------------------------------------------------------------------ Championship Draft Flow

        /**
         * Handles a human seat's BP submission (P1, B1, P2, P3).
         */
        public String handleDraftSubmit(int seat, List<String> heroIds) {
            lock.lock();
            try {
                if (!championship || draft == null) return "Not a championship room.";
                if (!"DRAFT".equals(phase)) return "Room is not in DRAFT phase.";
                if (seat != 0 && seat != 1) return "Spectators cannot draft.";
                if (bots.containsKey(seat)) return "Bot controls this seat.";

                String err = draft.submit(seat, heroIds);
                if (err != null) return err;

                // If opponent is a Championship Bot and hasn't submitted this step yet, let it submit now
                int opp = 1 - seat;
                if (draft.getStep().isDraftActionStep() && champBots.containsKey(opp) && !draft.hasSubmitted(opp)) {
                    submitBotDraftLocked(opp);
                }

                checkDraftCompletedLocked();
                broadcastRoomState();
                return null;
            } finally {
                lock.unlock();
            }
        }

        /**
         * Ensures a vs_bot AI pre-submits its hidden choice or starts the paced Bot vs Bot BP showcase.
         */
        public void startBotDraftIfNeeded() {
            lock.lock();
            try {
                if (!championship || draft == null || !"DRAFT".equals(phase)) return;
                if ("bot_vs_bot".equals(mode)) {
                    Thread t = bvbDraftThread;
                    if (t != null && t.isAlive()) return;
                    int epoch = this.matchEpoch;
                    bvbDraftThread = Thread.ofVirtual().name("bvb-draft-" + roomId).start(() -> runBotVsBotDraftLoop(epoch));
                } else if ("vs_bot".equals(mode)) {
                    if (draft.getStep().isDraftActionStep() && champBots.containsKey(1) && !draft.hasSubmitted(1)) {
                        submitBotDraftLocked(1);
                        broadcastRoomState();
                    }
                }
            } finally {
                lock.unlock();
            }
        }

        private void runBotVsBotDraftLoop(int epoch) {
            try {
                Thread.sleep(1100L);
                while (this.matchEpoch == epoch) {
                    lock.lock();
                    boolean shouldContinue;
                    try {
                        if (this.matchEpoch != epoch || !"DRAFT".equals(phase) || draft == null) return;
                        if (!draft.getStep().isDraftActionStep()) {
                            checkDraftCompletedLocked();
                            broadcastRoomState();
                            return;
                        }
                        if (champBots.containsKey(0) && !draft.hasSubmitted(0)) {
                            submitBotDraftLocked(0);
                        }
                        if (champBots.containsKey(1) && !draft.hasSubmitted(1)) {
                            submitBotDraftLocked(1);
                        }
                        boolean finishedDraft = checkDraftCompletedLocked();
                        broadcastRoomState();
                        shouldContinue = !finishedDraft && "DRAFT".equals(phase);
                    } finally {
                        lock.unlock();
                    }
                    if (!shouldContinue) break;
                    Thread.sleep(1650L);
                }
                // After draft completes in bot_vs_bot, pause briefly to display final rosters then start combat
                Thread.sleep(1600L);
                if (this.matchEpoch == epoch && "SETUP".equals(this.phase)) {
                    startCombatIfReady();
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                System.err.println("[Room " + roomId + "] BvB draft loop error: " + e.getMessage());
            }
        }

        private void submitBotDraftLocked(int seat) {
            ChampionshipBot bot = champBots.get(seat);
            if (bot == null || draft == null || !draft.getStep().isDraftActionStep()) return;
            long seed = ThreadLocalRandom.current().nextLong();
            DraftState.DraftSnapshot snap = draft.snapshotFor(seat);
            List<String> picks = ChampionshipTimeoutExecutor.chooseDraftWithTimeout(
                    bot, snap, seat, seed, ChampionshipBot.CHAMPIONSHIP_TIMEOUT_MS);
            draft.submit(seat, picks);
        }

        private boolean checkDraftCompletedLocked() {
            if (draft == null) return false;
            if (draft.getStep() == DraftState.Step.LOADOUT) {
                phase = "SETUP";
                long seed = ThreadLocalRandom.current().nextLong();
                for (int s = 0; s < 2; s++) {
                    List<String> picked = draft.getPicks(s);
                    ChampionshipBot cb = champBots.get(s);
                    if (cb != null) {
                        teamConfigs[s] = cb.buildLoadout(picked, draft.snapshotFor(s), s, seed + s * 31L);
                        ready[s] = true;
                    } else {
                        // Pre-populate human player's Setup screen with their 4 drafted heroes & smart defaults
                        teamConfigs[s] = buildDefaultLoadoutForDraftedHeroes(picked, playerNames[s] + " G" + draft.getSeriesGame());
                        ready[s] = false;
                    }
                }
                return true;
            }
            // If vs_bot and still in a draft action step, have the bot lock in its hidden pick for the new step
            if ("vs_bot".equals(mode) && draft.getStep().isDraftActionStep()
                    && champBots.containsKey(1) && !draft.hasSubmitted(1)) {
                submitBotDraftLocked(1);
            }
            return false;
        }

        private static TeamConfig buildDefaultLoadoutForDraftedHeroes(List<String> pickedHeroes, String teamName) {
            ChampionshipBot helper = ChampionshipRegistry.create("champ_b_counter", teamName, 42L);
            try {
                DraftState.DraftSnapshot dummy = new DraftState.DraftSnapshot(
                        1, new int[]{0, 0}, DraftState.Step.LOADOUT,
                        pickedHeroes, List.of(), List.of(), List.of(), List.of(), List.of(), GameData.get().heroOrder
                );
                TeamConfig cfg = helper.buildLoadout(pickedHeroes, dummy, 0, 42L);
                return new TeamConfig(teamName, cfg.heroes);
            } finally {
                helper.close();
            }
        }

        public void advanceNextGame() {
            lock.lock();
            try {
                if (!championship || draft == null) return;
                if (!"GAME_OVER".equals(phase)) return;
                if (!draft.startNextGame()) return;

                matchEpoch++;
                Thread t = botLoopThread;
                if (t != null && t.isAlive()) t.interrupt();
                engine = null;
                replayFrames = null;
                replayStepIdx = 0;
                replaySaved = false;
                paused = false;
                ready[0] = false;
                ready[1] = false;
                phase = "DRAFT";
                broadcastRoomState();
                startBotDraftIfNeeded();
            } finally {
                lock.unlock();
            }
        }

        // ------------------------------------------------------------------ Combat Flow

        public void startCombatIfReady() {
            lock.lock();
            try {
                if (!"SETUP".equals(phase)) return;
                if (!ready[0] || !ready[1]) return;
                if (teamConfigs[0] == null || teamConfigs[1] == null) return;

                long seed = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
                this.engine = new ArenaEngine(teamConfigs[0], teamConfigs[1], seed, 40);
                this.phase = "COMBAT";
                if (championship && draft != null) {
                    draft.enterCombat();
                }
                this.matchEpoch++;
                List<Map<String, Object>> initEvs = new ArrayList<>();
                for (CombatEvent e : engine.consumeInitEvents()) initEvs.add(e.toMap());
                initReplayLocked(seed, initEvs);
                broadcastCombatUpdate(initEvs);
                scheduleBotTurnLocked();
            } finally {
                lock.unlock();
            }
        }

        private void scheduleBotTurnLocked() {
            ArenaEngine eng = this.engine;
            if (eng == null || eng.state.finished) return;
            int active = eng.state.activeTeam;
            if (!bots.containsKey(active)) return;
            Thread t = this.botLoopThread;
            if (t != null && t.isAlive()) return;
            int epoch = this.matchEpoch;
            this.botLoopThread = Thread.ofVirtual().name("bot-loop-" + roomId).start(() -> runBotLoop(epoch));
        }

        private void runBotLoop(int epoch) {
            SplittableRandom timeoutRng = new SplittableRandom(System.nanoTime() ^ roomId.hashCode());
            try {
                ArenaEngine eng0 = this.engine;
                if (eng0 != null && eng0.state.turnCount == 0) {
                    Thread.sleep(2200L);
                }
                while (this.matchEpoch == epoch) {
                    ArenaEngine eng = this.engine;
                    if (eng == null || eng.state.finished) return;
                    while (paused) {
                        Thread.sleep(150L);
                        if (this.matchEpoch != epoch || this.engine == null || this.engine.state.finished) return;
                    }
                    int active = eng.state.activeTeam;
                    if (!bots.containsKey(active)) return;

                    long delayMs = (long) (Math.max(0.25, botDelaySec) * 1000.0);
                    Thread.sleep(delayMs);

                    boolean scheduleAutoNextGame = false;
                    lock.lock();
                    try {
                        if (this.matchEpoch != epoch || this.engine == null || this.engine.state.finished) return;
                        int curActive = this.engine.state.activeTeam;
                        Bot bot = bots.get(curActive);
                        if (bot == null) return;
                        Observation obs = this.engine.getObservation(curActive);

                        Action action;
                        boolean timedOut = false;
                        String timeoutNote = null;
                        double elapsedMs = 0.0;

                        if (championship) {
                            // Championship mode: strict 0.25s wall-clock timeout -> random hero PASS
                            ChampionshipTimeoutExecutor.TimedActionResult res =
                                    ChampionshipTimeoutExecutor.chooseActionWithTimeout(
                                            bot, obs, this.engine, ChampionshipBot.CHAMPIONSHIP_TIMEOUT_MS, timeoutRng);
                            action = res.action();
                            timedOut = res.timedOut();
                            timeoutNote = res.timeoutNote();
                            elapsedMs = res.elapsedMs();
                        } else {
                            ArenaEngine botView = this.engine.cloneEngine();
                            botView.rng.reseed(ThreadLocalRandom.current().nextLong());
                            action = bot.chooseAction(obs, botView);
                        }

                        Map<String, Object> stats = bot.getLastSearchStats();
                        if (stats != null || timedOut) {
                            Map<String, Object> enriched = stats != null ? new LinkedHashMap<>(stats) : new LinkedHashMap<>();
                            enriched.put("team", curActive);
                            enriched.put("round", this.engine.state.roundNum);
                            enriched.put("turn", this.engine.state.turnCount + 1);
                            if (championship) {
                                enriched.put("elapsed_ms", Math.rint(elapsedMs * 10.0) / 10.0);
                                enriched.put("budget_ms", ChampionshipBot.CHAMPIONSHIP_TIMEOUT_MS);
                                enriched.put("timed_out", timedOut);
                                if (timeoutNote != null) enriched.put("timeout_note", timeoutNote);
                            }
                            this.lastSearchStats = enriched;
                            System.out.printf(Locale.ROOT,
                                    "[Room %s] [R%d T%d P%d] %s (%s) -> %s | depth=%s nodes=%s tt_hits=%s nps=%s score=%s elapsed=%sms%n",
                                    roomId,
                                    enriched.get("round"),
                                    enriched.get("turn"),
                                    curActive + 1,
                                    enriched.getOrDefault("bot_name", bot.getName()),
                                    enriched.getOrDefault("bot_class", ""),
                                    action.skillId != null ? action.skillId + " " + action.targetUids : action.kind,
                                    enriched.getOrDefault("depth", 0),
                                    enriched.getOrDefault("nodes", 0),
                                    enriched.getOrDefault("tt_hits", 0),
                                    enriched.getOrDefault("nps", "-"),
                                    enriched.getOrDefault("best_score", "-"),
                                    enriched.getOrDefault("elapsed_ms", "-"));
                        } else {
                            this.lastSearchStats = null;
                        }

                        int roundBefore = this.engine.state.roundNum;
                        int turnBefore = this.engine.state.turnCount + 1;
                        List<CombatEvent> evs = this.engine.step(action);
                        List<Map<String, Object>> evMaps = new ArrayList<>(evs.size());
                        for (CombatEvent e : evs) evMaps.add(e.toMap());
                        if (timedOut) {
                            evMaps.add(0, Map.of(
                                    "type", "BOT_TIMEOUT",
                                    "data", Map.of("team", curActive, "actor_uid", action.actorUid != null ? action.actorUid : "", "note", timeoutNote != null ? timeoutNote : "超时跳过")
                            ));
                        }
                        recordReplayFrameLocked(action.toMap(), evMaps, curActive, "bot",
                                roundBefore, turnBefore, this.lastSearchStats);
                        if (this.engine.state.finished) {
                            onCombatFinishedLocked();
                            if (championship && "bot_vs_bot".equals(mode) && "GAME_OVER".equals(this.phase)) {
                                scheduleAutoNextGame = true;
                            }
                        }
                        broadcastCombatUpdate(evMaps);
                    } finally {
                        lock.unlock();
                    }

                    if (scheduleAutoNextGame) {
                        Thread.sleep(7500L);
                        if (this.matchEpoch == epoch && "GAME_OVER".equals(this.phase)) {
                            advanceNextGame();
                        }
                        return;
                    }
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                System.err.println("[Room " + roomId + "] Bot loop error: " + e.getMessage());
            }
        }

        private void initReplayLocked(long seed, List<Map<String, Object>> initEvs) {
            if (!"vs_bot".equals(mode) || !savePvbReplay || engine == null) {
                replayFrames = null;
                replayStepIdx = 0;
                replaySaved = false;
                return;
            }
            matchSeed = seed;
            replayFrames = new ArrayList<>(64);
            replayStepIdx = 0;
            replaySaved = false;
            Map<String, Object> f0 = new LinkedHashMap<>();
            f0.put("step", 0);
            f0.put("action", null);
            f0.put("events", initEvs);
            f0.put("obs0", engine.getObservation(0).toMap());
            replayFrames.add(f0);
        }

        private void recordReplayFrameLocked(Map<String, Object> actionMap, List<Map<String, Object>> evMaps,
                                             int actorSide, String actorType, int roundNum, int turnNum,
                                             Map<String, Object> searchStats) {
            if (replayFrames == null || engine == null) return;
            replayStepIdx++;
            Map<String, Object> fr = new LinkedHashMap<>();
            fr.put("step", replayStepIdx);
            fr.put("round", roundNum);
            fr.put("turn", turnNum);
            fr.put("actor_side", actorSide);
            fr.put("actor_type", actorType);
            fr.put("action", actionMap);
            if (searchStats != null) {
                fr.put("search_stats", new LinkedHashMap<>(searchStats));
            }
            fr.put("events", evMaps);
            fr.put("obs0", engine.getObservation(0).toMap());
            replayFrames.add(fr);
        }

        private Map<String, Object> buildReplayDebugSummary() {
            int humanMoves = 0, botMoves = 0, botTimeouts = 0;
            long totalNodes = 0L, totalTtHits = 0L;
            double totalElapsedMs = 0.0, maxElapsedMs = 0.0;
            for (Map<String, Object> fr : replayFrames) {
                Object actorType = fr.get("actor_type");
                if ("human".equals(actorType)) humanMoves++;
                else if ("bot".equals(actorType)) botMoves++;
                Object ssObj = fr.get("search_stats");
                if (ssObj instanceof Map<?, ?> ss) {
                    Object n = ss.get("nodes");
                    if (n instanceof Number num) totalNodes += num.longValue();
                    Object th = ss.get("tt_hits");
                    if (th instanceof Number num) totalTtHits += num.longValue();
                    Object em = ss.get("elapsed_ms");
                    if (em instanceof Number num) {
                        double v = num.doubleValue();
                        totalElapsedMs += v;
                        if (v > maxElapsedMs) maxElapsedMs = v;
                    }
                    if (Boolean.TRUE.equals(ss.get("timed_out"))) botTimeouts++;
                }
            }
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("total_frames", replayFrames.size());
            summary.put("human_moves", humanMoves);
            summary.put("bot_moves", botMoves);
            summary.put("bot_total_nodes", totalNodes);
            summary.put("bot_total_tt_hits", totalTtHits);
            summary.put("bot_avg_elapsed_ms", botMoves > 0 ? Math.round((totalElapsedMs / botMoves) * 10.0) / 10.0 : 0.0);
            summary.put("bot_max_elapsed_ms", Math.round(maxElapsedMs * 10.0) / 10.0);
            summary.put("bot_timeouts", botTimeouts);
            return summary;
        }

        private void savePlayerVsBotReplayLocked() {
            if (!"vs_bot".equals(mode) || !savePvbReplay || replaySaved || replayFrames == null || engine == null) return;
            replaySaved = true;
            try {
                Files.createDirectories(Config.PLAYER_VS_BOT_REPLAY_DIR);
                Map<String, Object> replayData = new LinkedHashMap<>();
                replayData.put("seed", matchSeed);
                replayData.put("mode", mode);
                replayData.put("room_id", roomId);
                replayData.put("bot0", playerNames[0]);
                replayData.put("bot1", playerNames[1]);
                replayData.put("bot1_type", bot1Type);
                replayData.put("bot1_preset", bot1Preset);
                replayData.put("team0", teamConfigs[0] != null ? teamConfigs[0].toMap() : null);
                replayData.put("team1", teamConfigs[1] != null ? teamConfigs[1].toMap() : null);
                replayData.put("winner", engine.state.winner);
                replayData.put("win_reason", engine.state.winReason);
                replayData.put("rounds", engine.state.roundNum);
                replayData.put("championship", championship);
                if (championship && draft != null) {
                    replayData.put("series_game", draft.getSeriesGame());
                }
                replayData.put("saved_at", Instant.now().toString());
                replayData.put("debug_summary", buildReplayDebugSummary());
                replayData.put("frames", replayFrames);

                String ts = REPLAY_TS_FMT.format(Instant.now());
                String p0 = sanitizeFileToken(playerNames[0]);
                String p1 = sanitizeFileToken(playerNames[1]);
                String suffix = (championship && draft != null) ? "_g" + draft.getSeriesGame() : "";
                String fname = String.format("pvb_%s_%s%s_%d_%s_vs_%s.json",
                        ts, sanitizeFileToken(roomId), suffix, matchSeed, p0, p1);
                Path outPath = Config.PLAYER_VS_BOT_REPLAY_DIR.resolve(fname);
                Files.writeString(outPath, Json.stringify(replayData), StandardCharsets.UTF_8);
                System.out.printf(Locale.ROOT,
                        "[Room %s] Saved PvB replay -> %s (%d frames, rounds=%d, winner=%s, reason=%s)%n",
                        roomId, outPath.toAbsolutePath(), replayFrames.size(),
                        engine.state.roundNum, engine.state.winner, engine.state.winReason);
            } catch (IOException e) {
                System.err.println("[Room " + roomId + "] Failed to save PvB replay: " + e.getMessage());
            }
        }

        private static String sanitizeFileToken(String s) {
            if (s == null || s.isBlank()) return "unknown";
            String cleaned = s.replaceAll("[^A-Za-z0-9._-]+", "_").replaceAll("^_+|_+$", "");
            if (cleaned.isEmpty()) return "unknown";
            return cleaned.length() > 40 ? cleaned.substring(0, 40) : cleaned;
        }

        private void onCombatFinishedLocked() {
            savePlayerVsBotReplayLocked();
            if (championship && draft != null && engine != null) {
                int winner = engine.state.winner != null ? engine.state.winner : 0;
                draft.recordGameResult(winner, engine.state.winReason, engine.state.roundNum);
                this.phase = (draft.getSeriesWinner() == null) ? "GAME_OVER" : "FINISHED";
            } else {
                this.phase = "FINISHED";
            }
        }

        public String handleAction(int seat, Map<String, Object> rawAction) {
            lock.lock();
            try {
                if (engine == null || engine.state.finished) return "Match is not active.";
                if (seat != 0 && seat != 1) return "Spectators cannot perform actions.";
                String kind = Json.str(rawAction, "kind", "");
                if (seat != engine.state.activeTeam && !"SURRENDER".equals(kind)) return "Not your turn.";

                if ("SURRENDER".equals(kind)) {
                    int winner = 1 - seat;
                    engine.state.finished = true;
                    engine.state.winner = winner;
                    engine.state.winReason = "surrender";
                    List<Map<String, Object>> evs = List.of(
                            Map.of("type", "SURRENDER", "data", Map.of("team", seat, "winner", winner)),
                            Map.of("type", "MATCH_END", "data", Map.of("winner", winner, "reason", "surrender", "round", engine.state.roundNum))
                    );
                    int roundNow = engine.state.roundNum;
                    int turnNow = engine.state.turnCount + 1;
                    recordReplayFrameLocked(Map.of("kind", "SURRENDER", "team", seat), evs,
                            seat, "human", roundNow, turnNow, null);
                    onCombatFinishedLocked();
                    broadcastCombatUpdate(evs);
                    return null;
                }

                List<Map<String, Object>> evMaps;
                try {
                    int roundBefore = engine.state.roundNum;
                    int turnBefore = engine.state.turnCount + 1;
                    Action action = Action.fromMap(rawAction);
                    List<CombatEvent> evs = engine.step(action);
                    evMaps = new ArrayList<>(evs.size());
                    for (CombatEvent e : evs) evMaps.add(e.toMap());
                    recordReplayFrameLocked(action.toMap(), evMaps,
                            seat, "human", roundBefore, turnBefore, null);
                } catch (Exception exc) {
                    return exc.getMessage() != null ? exc.getMessage() : exc.toString();
                }

                if (engine.state.finished) {
                    onCombatFinishedLocked();
                }
                broadcastCombatUpdate(evMaps);
                scheduleBotTurnLocked();
                return null;
            } finally {
                lock.unlock();
            }
        }

        public void resetForRematch() {
            lock.lock();
            try {
                matchEpoch++;
                Thread t = botLoopThread;
                if (t != null && t.isAlive()) t.interrupt();
                Thread dt = bvbDraftThread;
                if (dt != null && dt.isAlive()) dt.interrupt();
                engine = null;
                replayFrames = null;
                replayStepIdx = 0;
                replaySaved = false;
                paused = false;

                if (championship && draft != null) {
                    draft.resetSeries();
                    phase = "DRAFT";
                    ready[0] = false;
                    ready[1] = false;
                    broadcastRoomState();
                    startBotDraftIfNeeded();
                    return;
                }

                phase = "SETUP";
                ready[0] = bots.containsKey(0);
                ready[1] = bots.containsKey(1);
                broadcastRoomState();
                if (ready[0] && ready[1]) {
                    startCombatIfReady();
                }
            } finally {
                lock.unlock();
            }
        }
    }

    private String genRoomId() {
        return String.format("CIRCUS-%04d", idRng.nextInt(10000));
    }

    public Room createRoom(String mode, String arenaTier,
                           String bot0Type, String bot1Type, String bot0Preset, String bot1Preset) {
        return createRoom(mode, false, arenaTier, bot0Type, bot1Type, bot0Preset, bot1Preset, null, null, null, null);
    }

    public Room createRoom(String mode, String arenaTier,
                           String bot0Type, String bot1Type, String bot0Preset, String bot1Preset,
                           String bot0Class, String bot1Class) {
        return createRoom(mode, false, arenaTier, bot0Type, bot1Type, bot0Preset, bot1Preset, bot0Class, bot1Class, null, null);
    }

    public Room createRoom(String mode, String arenaTier,
                           String bot0Type, String bot1Type, String bot0Preset, String bot1Preset,
                           String bot0Class, String bot1Class,
                           Double bot0Budget, Double bot1Budget) {
        return createRoom(mode, false, arenaTier, bot0Type, bot1Type, bot0Preset, bot1Preset,
                bot0Class, bot1Class, bot0Budget, bot1Budget);
    }

    public Room createRoom(String mode, boolean championship, String arenaTier,
                           String bot0Type, String bot1Type, String bot0Preset, String bot1Preset,
                           String bot0Class, String bot1Class,
                           Double bot0Budget, Double bot1Budget) {
        return createRoom(mode, championship, arenaTier, bot0Type, bot1Type, bot0Preset, bot1Preset,
                bot0Class, bot1Class, "time", bot0Budget, bot1Budget, null, null);
    }

    public Room createRoom(String mode, boolean championship, String arenaTier,
                           String bot0Type, String bot1Type, String bot0Preset, String bot1Preset,
                           String bot0Class, String bot1Class,
                           String budgetMode, Double bot0Budget, Double bot1Budget,
                           Integer bot0StepBudget, Integer bot1StepBudget) {
        return createRoom(mode, championship, arenaTier, bot0Type, bot1Type, bot0Preset, bot1Preset,
                bot0Class, bot1Class, budgetMode, bot0Budget, bot1Budget, bot0StepBudget, bot1StepBudget, false);
    }

    public Room createRoom(String mode, boolean championship, String arenaTier,
                           String bot0Type, String bot1Type, String bot0Preset, String bot1Preset,
                           String bot0Class, String bot1Class,
                           String budgetMode, Double bot0Budget, Double bot1Budget,
                           Integer bot0StepBudget, Integer bot1StepBudget, boolean savePvbReplay) {
        String rid = genRoomId();
        while (rooms.containsKey(rid)) rid = genRoomId();

        List<PresetDef> presets = GameData.get().getPresets();
        Room room = new Room(rid, mode, championship, arenaTier, bot0Type, bot1Type, bot0Preset, bot1Preset, savePvbReplay);
        room.teamConfigs[0] = presets.get(0).team.copy();
        room.teamConfigs[1] = presets.get(1 % presets.size()).team.copy();

        if (championship) {
            if ("vs_bot".equals(mode)) {
                String botKey = (bot1Class != null && !bot1Class.isBlank()) ? bot1Class : bot1Type;
                ChampionshipBot cb = ChampionshipRegistry.create(botKey, null, null);
                room.bots.put(1, cb);
                room.champBots.put(1, cb);
                room.playerNames[0] = "挑战者 (Player 1)";
                room.playerNames[1] = cb.getName();
                room.ready[0] = false;
                room.ready[1] = false;
            } else if ("bot_vs_bot".equals(mode)) {
                String k0 = (bot0Class != null && !bot0Class.isBlank()) ? bot0Class : bot0Type;
                String k1 = (bot1Class != null && !bot1Class.isBlank()) ? bot1Class : bot1Type;
                ChampionshipBot b0 = ChampionshipRegistry.create(k0, null, null);
                ChampionshipBot b1 = ChampionshipRegistry.create(k1, null, null);
                room.bots.put(0, b0);
                room.bots.put(1, b1);
                room.champBots.put(0, b0);
                room.champBots.put(1, b1);
                room.playerNames[0] = "P1 · " + b0.getName();
                room.playerNames[1] = "P2 · " + b1.getName();
                room.ready[0] = false;
                room.ready[1] = false;
            } else {
                room.playerNames[0] = "Player 1";
                room.playerNames[1] = "Player 2";
            }
            rooms.put(rid, room);
            return room;
        }

        boolean isStepMode = "steps".equalsIgnoreCase(budgetMode);

        if ("vs_bot".equals(mode)) {
            Bot bot = BotRegistry.create(bot1Type, null, bot1Preset, null, bot1Budget, bot1Class);
            if (isStepMode) {
                int s1 = (bot1StepBudget != null && bot1StepBudget > 0)
                        ? bot1StepBudget
                        : (bot1Budget != null ? com.circus.Config.timeBudgetToSteps(bot1Budget) : 5000);
                bot.setStepBudget(s1);
            } else {
                bot.setStepBudget(0);
            }
            room.bots.put(1, bot);
            String label = bot.getName();
            if (bot1Class != null && !bot1Class.isBlank()) {
                label += " [" + shortBotClassName(bot1Class) + "]";
            }
            room.playerNames[1] = label + " (AI)";
            room.teamConfigs[1] = bot.chooseTeam(ThreadLocalRandom.current().nextInt(1, 9999));
            room.ready[1] = true;
        } else if ("bot_vs_bot".equals(mode)) {
            String n0 = "P1 " + capitalize(bot0Type)
                    + (bot0Class != null && !bot0Class.isBlank() ? "@" + shortBotClassName(bot0Class) : "Bot");
            String n1 = "P2 " + capitalize(bot1Type)
                    + (bot1Class != null && !bot1Class.isBlank() ? "@" + shortBotClassName(bot1Class) : "Bot");
            Bot b0 = BotRegistry.create(bot0Type, n0, bot0Preset, null, bot0Budget, bot0Class);
            Bot b1 = BotRegistry.create(bot1Type, n1, bot1Preset, null, bot1Budget, bot1Class);
            if (isStepMode) {
                int s0 = (bot0StepBudget != null && bot0StepBudget > 0)
                        ? bot0StepBudget
                        : (bot0Budget != null ? com.circus.Config.timeBudgetToSteps(bot0Budget) : 5000);
                int s1 = (bot1StepBudget != null && bot1StepBudget > 0)
                        ? bot1StepBudget
                        : (bot1Budget != null ? com.circus.Config.timeBudgetToSteps(bot1Budget) : 5000);
                b0.setStepBudget(s0);
                b1.setStepBudget(s1);
            } else {
                b0.setStepBudget(0);
                b1.setStepBudget(0);
            }
            room.bots.put(0, b0);
            room.bots.put(1, b1);
            room.playerNames[0] = b0.getName();
            room.playerNames[1] = b1.getName();
            room.teamConfigs[0] = b0.chooseTeam(ThreadLocalRandom.current().nextInt(1, 9999));
            room.teamConfigs[1] = b1.chooseTeam(ThreadLocalRandom.current().nextInt(10000, 19999));
            room.ready[0] = true;
            room.ready[1] = true;
        }

        rooms.put(rid, room);
        return room;
    }

    private static String shortBotClassName(String cls) {
        String trimmed = cls.trim();
        int dot = trimmed.lastIndexOf('.');
        return dot >= 0 ? trimmed.substring(dot + 1) : trimmed;
    }

    public Room getRoom(String roomId) {
        if (roomId == null) return null;
        return rooms.get(roomId.toUpperCase(Locale.ROOT));
    }

    private static String capitalize(String s) {
        if (s == null || s.isEmpty()) return "";
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
