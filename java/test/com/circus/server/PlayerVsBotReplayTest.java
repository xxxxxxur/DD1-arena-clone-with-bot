package com.circus.server;

import com.circus.Config;
import com.circus.engine.Models.Action;
import com.circus.util.Json;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Verify that vs_bot matches record frames and save replays into Config.PLAYER_VS_BOT_REPLAY_DIR. */
public final class PlayerVsBotReplayTest {
    public static void main(String[] args) throws Exception {
        // 1) Toggle OFF: should not save replay file
        RoomManager.Room noReplayRoom = RoomManager.INSTANCE.createRoom(
                "vs_bot", false, "legendary",
                "human", "random", null, null,
                null, null, "steps", null, null, null, 100, false
        );
        noReplayRoom.ready[0] = true;
        noReplayRoom.startCombatIfReady();
        if (!noReplayRoom.engine.state.finished) {
            noReplayRoom.handleAction(0, Map.of("kind", "SURRENDER"));
        }
        if (Files.isDirectory(Config.PLAYER_VS_BOT_REPLAY_DIR)) {
            try (var s = Files.list(Config.PLAYER_VS_BOT_REPLAY_DIR)) {
                boolean leaked = s.anyMatch(p -> p.getFileName().toString().contains("_" + noReplayRoom.roomId + "_"));
                if (leaked) throw new AssertionError("Saved replay even though savePvbReplay=false");
            }
        }

        // 2) Toggle ON: should record and save replay file with debug info
        RoomManager.Room room = RoomManager.INSTANCE.createRoom(
                "vs_bot", false, "legendary",
                "human", "Astra_bot", null, null,
                null, null, "steps", null, null, null, 500, true
        );
        room.botDelaySec = 0.25;
        room.ready[0] = true;
        room.startCombatIfReady();

        if (room.engine == null) {
            throw new AssertionError("Combat failed to start");
        }
        // Let at least one AstraBot move happen if human goes first, or wait for AstraBot if it goes first
        long deadline = System.currentTimeMillis() + 15_000;
        boolean humanMoved = false;
        boolean botMoved = false;
        while (!room.engine.state.finished && (!botMoved || !humanMoved) && System.currentTimeMillis() < deadline) {
            if (room.engine.state.activeTeam == 0 && !humanMoved) {
                List<Action> legal = room.engine.getLegalActions(0);
                if (!legal.isEmpty()) {
                    String err = room.handleAction(0, legal.get(0).toMap());
                    if (err != null) throw new AssertionError("Human action failed: " + err);
                    humanMoved = true;
                }
            } else {
                if (room.lastSearchStats != null) botMoved = true;
                Thread.sleep(50);
            }
        }
        if (!room.engine.state.finished) {
            String err = room.handleAction(0, Map.of("kind", "SURRENDER"));
            if (err != null) throw new AssertionError("Surrender failed: " + err);
        }

        String prefix = "pvb_";
        String roomToken = "_" + room.roomId + "_";
        Path saved = null;
        try (var s = Files.list(Config.PLAYER_VS_BOT_REPLAY_DIR)) {
            saved = s.filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith(prefix) && n.contains(roomToken) && n.endsWith(".json");
                    })
                    .findFirst()
                    .orElse(null);
        }
        if (saved == null) {
            throw new AssertionError("Replay file was not saved to " + Config.PLAYER_VS_BOT_REPLAY_DIR);
        }

        try {
            Map<String, Object> data = Json.parseObject(Files.readString(saved, StandardCharsets.UTF_8));
            if (!"vs_bot".equals(data.get("mode"))) throw new AssertionError("Unexpected mode: " + data.get("mode"));
            if (!room.roomId.equals(data.get("room_id"))) throw new AssertionError("Unexpected room_id: " + data.get("room_id"));
            List<Object> frames = Json.listVal(data, "frames");
            if (frames.size() < 2) throw new AssertionError("Expected at least 2 replay frames, got " + frames.size());
            @SuppressWarnings("unchecked")
            Map<String, Object> summary = (Map<String, Object>) data.get("debug_summary");
            if (summary == null || Json.intVal(summary, "bot_moves", 0) < 1) {
                throw new AssertionError("Missing bot_moves in debug_summary: " + summary);
            }
            boolean foundBotSearchStats = false;
            for (Object fObj : frames) {
                if (fObj instanceof Map<?, ?> fMap && "bot".equals(fMap.get("actor_type"))) {
                    Object ssObj = fMap.get("search_stats");
                    if (ssObj instanceof Map<?, ?> ss && ss.containsKey("nps") && ss.containsKey("nodes")) {
                        foundBotSearchStats = true;
                    }
                }
            }
            if (!foundBotSearchStats) throw new AssertionError("Missing search_stats in bot replay frame");
            System.out.println("PASS: PvB replay saved to " + saved.getFileName() + " with " + frames.size()
                    + " frames, debug_summary=" + summary);
        } finally {
            Files.deleteIfExists(saved);
        }
    }
}
