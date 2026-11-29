package com.circus;

import com.circus.bot.AbstractBot;
import com.circus.bot.Bot;
import com.circus.championship.*;
import com.circus.engine.ArenaEngine;
import com.circus.engine.GameData;
import com.circus.engine.Models.*;

import java.util.*;

/**
 * Verifies Championship BO3 BP rules, independent Game 2/3 self-locking,
 * 6 championship bots instantiation, 0.6s timeout -> random PASS fallback,
 * and end-to-end BO3 series simulation.
 */
public final class ChampionshipTest {
    public static void main(String[] args) {
        testAllSixBotsInstantiate();
        testBo3DraftRulesAndSelfLocking();
        testTimeoutForcesRandomPass();
        testEndToEndBo3Series();
        System.out.println("ALL CHAMPIONSHIP TESTS PASSED!");
    }

    private static void testAllSixBotsInstantiate() {
        List<ChampionshipRegistry.Entry> entries = ChampionshipRegistry.entries();
        assertTrue(entries.size() == 6, "Expected 6 championship bots, got " + entries.size());
        for (ChampionshipRegistry.Entry e : entries) {
            ChampionshipBot bot = ChampionshipRegistry.create(e.id(), null, 42L);
            assertTrue(bot != null, "Failed to create " + e.id());
            assertTrue(e.id().equals(bot.getChampionshipId()), "ID mismatch for " + e.id());
            bot.close();
        }
        System.out.println("[PASS] All 6 championship bots in championship_bot/ instantiated cleanly.");
    }

    private static void testBo3DraftRulesAndSelfLocking() {
        DraftState d = new DraftState();
        assertTrue(d.getSeriesGame() == 1 && d.getStep() == DraftState.Step.P1, "Game 1 starts at P1");

        // P1: simultaneous pick 1 (hidden until both submit)
        assertNull(d.submit(0, List.of("crusader")));
        Map<String, Object> view1 = d.toMapForViewer(1);
        assertTrue(Boolean.TRUE.equals(view1.get("p0_submitted")), "p0_submitted should be true");
        assertTrue(((List<?>) view1.get("p0_picks")).isEmpty(), "p0_picks must stay hidden before reveal");
        assertNull(d.submit(1, List.of("houndmaster")));
        assertTrue(d.getStep() == DraftState.Step.B1, "Should advance to B1");

        // B1: cannot ban ANY already-picked hero (neither crusader nor houndmaster)
        assertTrue(d.submit(0, List.of("crusader")) != null, "Must reject banning own P1");
        assertTrue(d.submit(0, List.of("houndmaster")) != null, "Must reject banning enemy P1");
        assertNull(d.submit(0, List.of("jester")));
        assertNull(d.submit(1, List.of("vestal")));
        assertTrue(d.getStep() == DraftState.Step.P2, "Should advance to P2");

        // P2: B1 bans apply globally to both sides
        assertTrue(d.submit(0, List.of("jester")) != null, "Must reject picking own B1 ban");
        assertTrue(d.submit(0, List.of("vestal")) != null, "Must reject picking enemy B1 ban");
        assertTrue(d.submit(0, List.of("crusader")) != null, "Must reject picking own P1 again");
        assertNull(d.submit(0, List.of("highwayman")));
        assertNull(d.submit(1, List.of("bounty_hunter")));
        assertTrue(d.getStep() == DraftState.Step.P3, "Should advance to P3");

        // P3: pick 2 distinct heroes
        assertTrue(d.submit(0, List.of("occultist")) != null, "P3 requires 2 heroes");
        assertNull(d.submit(0, List.of("occultist", "flagellant")));
        assertNull(d.submit(1, List.of("man_at_arms", "musketeer")));
        assertTrue(d.getStep() == DraftState.Step.LOADOUT, "Should advance to LOADOUT");

        // Record Game 1 win for team 0 -> advance to Game 2
        d.enterCombat();
        d.recordGameResult(0, "elimination", 6);
        assertTrue(d.getStep() == DraftState.Step.GAME_OVER, "Should be GAME_OVER after 1-0");
        assertTrue(d.startNextGame(), "Should start Game 2");
        assertTrue(d.getSeriesGame() == 2 && d.getStep() == DraftState.Step.P1, "Game 2 starts at P1");

        // Game 2 independent self-lock:
        // Team 0 cannot pick crusader or highwayman (own G1 P1/P2), CAN pick houndmaster (enemy G1 P1)
        assertTrue(d.submit(0, List.of("crusader")) != null, "Team 0 must be self-locked out of G1 P1");
        assertTrue(d.submit(0, List.of("highwayman")) != null, "Team 0 must be self-locked out of G1 P2");
        assertNull(d.submit(0, List.of("houndmaster"))); // Legal for Team 0!
        // Team 1 cannot pick houndmaster or bounty_hunter, CAN pick crusader!
        assertTrue(d.submit(1, List.of("houndmaster")) != null, "Team 1 must be self-locked out of G1 P1");
        assertTrue(d.submit(1, List.of("bounty_hunter")) != null, "Team 1 must be self-locked out of G1 P2");
        assertNull(d.submit(1, List.of("crusader"))); // Legal for Team 1!

        // Finish Game 2 draft -> Team 1 wins -> Game 3 should self-lock 4 heroes per side!
        assertNull(d.submit(0, List.of("jester")));
        assertNull(d.submit(1, List.of("vestal")));
        assertNull(d.submit(0, List.of("flagellant")));
        assertNull(d.submit(1, List.of("leper")));
        assertNull(d.submit(0, List.of("occultist", "shieldbreaker")));
        assertNull(d.submit(1, List.of("arbalest", "antiquarian")));
        d.enterCombat();
        d.recordGameResult(1, "elimination", 7);
        assertTrue(d.startNextGame(), "Should start Game 3 at 1-1");
        assertTrue(d.getSeriesGame() == 3, "Should be Game 3");
        assertTrue(d.getSelfLockedHeroes(0).size() == 4, "Team 0 must have 4 self-locked heroes in G3");
        assertTrue(d.getSelfLockedHeroes(1).size() == 4, "Team 1 must have 4 self-locked heroes in G3");
        assertTrue(d.submit(0, List.of("flagellant")) != null, "Team 0 self-locked out of G2 P2");
        assertTrue(d.submit(0, List.of("crusader")) != null, "Team 0 still self-locked out of G1 P1");
        System.out.println("[PASS] BO3 BP rules, B1 protection, global bans, and G2/G3 independent self-locking verified.");
    }

    private static void testTimeoutForcesRandomPass() {
        TeamConfig t0 = GameData.get().getPresets().get(0).team.copy();
        TeamConfig t1 = GameData.get().getPresets().get(1).team.copy();
        ArenaEngine engine = new ArenaEngine(t0, t1, 12345L, 40);
        engine.consumeInitEvents();

        Bot slowBot = new AbstractBot("SlowBot", (String) null) {
            @Override
            public Action chooseAction(Observation obs, ArenaEngine eng) {
                try {
                    Thread.sleep(1500L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return obs.legalActions.get(0);
            }
        };

        Observation obs = engine.getObservation(engine.state.activeTeam);
        ChampionshipTimeoutExecutor.TimedActionResult res =
                ChampionshipTimeoutExecutor.chooseActionWithTimeout(
                        slowBot, obs, engine, ChampionshipBot.CHAMPIONSHIP_TIMEOUT_MS, new SplittableRandom(7L));
        assertTrue(res.timedOut(), "Slow bot must time out at 600ms");
        assertTrue("PASS".equals(res.action().kind), "Timeout fallback must be PASS, got " + res.action().kind);
        assertTrue(res.elapsedMs() >= 550.0 && res.elapsedMs() < 1100.0,
                "Timeout elapsed should be near 600ms, got " + res.elapsedMs());
        System.out.printf("[PASS] 0.6s timeout enforced (%.1f ms) -> random hero PASS (%s).%n",
                res.elapsedMs(), res.action().actorUid);
    }

    private static void testEndToEndBo3Series() {
        ChampionshipSimulator.SeriesResult sr = ChampionshipSimulator.runSingleSeries(
                "champ_b_counter", "champ_b_denial", 2026L, 6, false);
        assertTrue(sr.seriesWinner() == 0 || sr.seriesWinner() == 1, "Must produce a series winner");
        assertTrue(Math.max(sr.score0(), sr.score1()) == 2, "BO3 winner must have 2 wins");
        assertTrue(sr.gamesPlayed() == 2 || sr.gamesPlayed() == 3, "BO3 must play 2 or 3 games");
        System.out.printf("[PASS] End-to-end BO3 series completed: %s vs %s -> %d-%d (%d games, %.1fs, timeouts=%d/%d).%n",
                sr.bot0Name(), sr.bot1Name(), sr.score0(), sr.score1(),
                sr.gamesPlayed(), sr.elapsedMs() / 1000.0, sr.team0Timeouts(), sr.team1Timeouts());
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void assertNull(Object val) {
        if (val != null) throw new AssertionError("Expected null, got: " + val);
    }
}
