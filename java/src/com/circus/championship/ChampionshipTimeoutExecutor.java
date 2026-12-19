package com.circus.championship;

import com.circus.bot.Bot;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.Action;
import com.circus.engine.Models.Observation;

import java.util.*;
import java.util.concurrent.*;

/**
 * Enforces the unified 0.25s (250ms) wall-clock timeout for Championship bots.
 *
 * Rules:
 * - Bots run against an isolated {@code engine.cloneEngine()} copy so a timed-out worker thread
 *   can never race with or corrupt the live match engine.
 * - If a bot fails to return within {@code timeoutMs} (250ms) or throws an exception,
 *   we immediately select a random selectable hero and execute {@code PASS} (skip turn).
 * - Human players are never subject to this timeout.
 */
public final class ChampionshipTimeoutExecutor {

    private static final ExecutorService POOL = Executors.newVirtualThreadPerTaskExecutor();

    public record TimedActionResult(
            Action action,
            boolean timedOut,
            double elapsedMs,
            String timeoutNote
    ) {}

    private ChampionshipTimeoutExecutor() {}

    public static TimedActionResult chooseActionWithTimeout(
            Bot bot,
            Observation obs,
            ArenaEngine liveEngine,
            long timeoutMs,
            SplittableRandom fallbackRng
    ) {
        long t0 = System.nanoTime();
        ArenaEngine isolatedCopy = liveEngine != null ? liveEngine.cloneEngine() : null;
        if (isolatedCopy != null) {
            isolatedCopy.rng.reseed(ThreadLocalRandom.current().nextLong());
        }

        Future<Action> future = POOL.submit(() -> bot.chooseAction(obs, isolatedCopy));
        try {
            Action chosen = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
            if (chosen == null || !isActionInLegal(chosen, obs.legalActions)) {
                Action fallback = randomPassAction(obs.legalActions, fallbackRng);
                return new TimedActionResult(fallback, true, elapsedMs, "非法动作，随机角色跳过回合");
            }
            return new TimedActionResult(chosen, false, elapsedMs, null);
        } catch (TimeoutException te) {
            future.cancel(true);
            double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
            Action fallback = randomPassAction(obs.legalActions, fallbackRng);
            return new TimedActionResult(
                    fallback,
                    true,
                    elapsedMs,
                    String.format("超时 (%.0fms > %dms)，随机角色跳过回合", elapsedMs, timeoutMs)
            );
        } catch (Exception e) {
            future.cancel(true);
            double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
            Action fallback = randomPassAction(obs.legalActions, fallbackRng);
            return new TimedActionResult(fallback, true, elapsedMs, "异常降级，随机角色跳过回合");
        }
    }

    /**
     * Picks a random selectable hero and returns its PASS action.
     * Falls back to a random legal action only if no PASS action exists in {@code legalActions}.
     */
    public static Action randomPassAction(List<Action> legalActions, SplittableRandom rng) {
        if (legalActions == null || legalActions.isEmpty()) {
            throw new IllegalStateException("No legal actions available for timeout fallback.");
        }
        List<Action> passActions = new ArrayList<>();
        for (Action a : legalActions) {
            if ("PASS".equals(a.kind)) {
                passActions.add(a);
            }
        }
        if (!passActions.isEmpty()) {
            return passActions.get(rng.nextInt(passActions.size()));
        }
        return legalActions.get(rng.nextInt(legalActions.size()));
    }

    /**
     * Executes a Championship Bot's BP draft decision with a 0.25s timeout.
     * On timeout, falls back to random legal heroes.
     */
    public static List<String> chooseDraftWithTimeout(
            ChampionshipBot bot,
            DraftState.DraftSnapshot snapshot,
            int seat,
            long seed,
            long timeoutMs
    ) {
        Future<List<String>> future = POOL.submit(() -> bot.chooseDraftAction(snapshot, seat, seed));
        try {
            List<String> res = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (isValidDraftResult(res, snapshot)) {
                return res;
            }
        } catch (Exception ignored) {
            future.cancel(true);
        }
        return fallbackRandomDraft(snapshot, new SplittableRandom(seed ^ 0x9E3779B97F4A7C15L));
    }

    private static boolean isValidDraftResult(List<String> res, DraftState.DraftSnapshot snap) {
        if (res == null || res.size() != snap.step().requiredCount) return false;
        Set<String> legal = new HashSet<>(snap.legalHeroes());
        Set<String> seen = new HashSet<>();
        for (String h : res) {
            if (h == null || !legal.contains(h) || !seen.add(h)) return false;
        }
        return true;
    }

    private static List<String> fallbackRandomDraft(DraftState.DraftSnapshot snap, SplittableRandom rng) {
        List<String> pool = new ArrayList<>(snap.legalHeroes());
        int need = snap.step().requiredCount;
        List<String> out = new ArrayList<>(need);
        for (int i = 0; i < need && !pool.isEmpty(); i++) {
            int idx = rng.nextInt(pool.size());
            out.add(pool.remove(idx));
        }
        return out;
    }

    private static boolean isActionInLegal(Action chosen, List<Action> legal) {
        if (legal == null) return false;
        for (Action a : legal) {
            if (Objects.equals(a.kind, chosen.kind)
                    && Objects.equals(a.actorUid, chosen.actorUid)
                    && Objects.equals(a.skillId, chosen.skillId)
                    && a.moveDelta == chosen.moveDelta
                    && Objects.equals(a.targetUids, chosen.targetUids)) {
                return true;
            }
        }
        return false;
    }
}
