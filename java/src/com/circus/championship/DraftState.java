package com.circus.championship;

import com.circus.engine.GameData;

import java.util.*;

/**
 * Best-of-3 (BO3) Championship Series & Simultaneous Ban/Pick (BP) State Machine.
 *
 * Per-game BP flow:
 *   P1: Both sides simultaneously pick 1 hero (establishes core)
 *   B1: Both sides simultaneously ban 1 hero (applies to BOTH sides; cannot ban any already-picked hero)
 *   P2: Both sides simultaneously pick 1 hero (establishes archetype)
 *   P3: Both sides simultaneously pick 2 heroes (completes 4-hero roster & final counter)
 *
 * BO3 Fearless Self-Lock rule:
 *   Game 1: No self-locked heroes.
 *   Game 2: Each side independently cannot pick their own Game 1 P1 & P2 heroes (2 heroes).
 *   Game 3: Each side independently cannot pick their own Game 1 & Game 2 P1 & P2 heroes (4 heroes).
 */
public final class DraftState {

    public enum Step {
        P1("P1", 1, false, "同时选 1 名 · 确立阵容核心", "Simultaneous Pick 1 · Establish Core"),
        B1("B1", 1, true,  "同时禁 1 名 · 双方生效（不可禁已选）", "Simultaneous Ban 1 · Global (No Picked)"),
        P2("P2", 1, false, "同时选 1 名 · 确立阵容体系", "Simultaneous Pick 1 · Establish Synergy"),
        P3("P3", 2, false, "同时选 2 名 · 补全阵容与反制", "Simultaneous Pick 2 · Complete & Counter"),
        LOADOUT("LOADOUT", 0, false, "配装与站位调整", "Loadout & Formation"),
        COMBAT("COMBAT", 0, false, "角斗场实战中", "In Combat"),
        GAME_OVER("GAME_OVER", 0, false, "本局结束", "Game Over"),
        SERIES_OVER("SERIES_OVER", 0, false, "冠军赛结束", "Championship Over");

        public final String code;
        public final int requiredCount;
        public final boolean isBan;
        public final String descZh;
        public final String descEn;

        Step(String code, int requiredCount, boolean isBan, String descZh, String descEn) {
            this.code = code;
            this.requiredCount = requiredCount;
            this.isBan = isBan;
            this.descZh = descZh;
            this.descEn = descEn;
        }

        public boolean isDraftActionStep() {
            return this == P1 || this == B1 || this == P2 || this == P3;
        }
    }

    public static final class GameRecord {
        public final int gameNum;
        public final List<String> team0Picks;
        public final List<String> team1Picks;
        public final String team0Ban;
        public final String team1Ban;
        public final List<String> team0SelfLocks;
        public final List<String> team1SelfLocks;
        public final int winner;
        public final String winReason;
        public final int rounds;

        public GameRecord(
                int gameNum,
                List<String> team0Picks,
                List<String> team1Picks,
                String team0Ban,
                String team1Ban,
                List<String> team0SelfLocks,
                List<String> team1SelfLocks,
                int winner,
                String winReason,
                int rounds
        ) {
            this.gameNum = gameNum;
            this.team0Picks = List.copyOf(team0Picks);
            this.team1Picks = List.copyOf(team1Picks);
            this.team0Ban = team0Ban;
            this.team1Ban = team1Ban;
            this.team0SelfLocks = List.copyOf(team0SelfLocks);
            this.team1SelfLocks = List.copyOf(team1SelfLocks);
            this.winner = winner;
            this.winReason = winReason;
            this.rounds = rounds;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("game_num", gameNum);
            m.put("team0_picks", team0Picks);
            m.put("team1_picks", team1Picks);
            m.put("team0_ban", team0Ban);
            m.put("team1_ban", team1Ban);
            m.put("team0_self_locks", team0SelfLocks);
            m.put("team1_self_locks", team1SelfLocks);
            m.put("winner", winner);
            m.put("win_reason", winReason);
            m.put("rounds", rounds);
            return m;
        }
    }

    /** Immutable snapshot passed to ChampionshipBot for BP decision-making. */
    public record DraftSnapshot(
            int seriesGame,
            int[] seriesScore,
            Step step,
            List<String> myPicks,
            List<String> enemyPicks,
            List<String> effectiveBans,
            List<String> mySelfLocks,
            List<String> enemySelfLocks,
            List<String> legalHeroes,
            List<String> allHeroes
    ) {}

    public final int bestOf = 3;
    public final int winsNeeded = 2;

    private int seriesGame = 1; // 1, 2, 3
    private final int[] seriesScore = new int[]{0, 0};
    private Integer seriesWinner = null;

    private Step step = Step.P1;

    // Current game state
    @SuppressWarnings("unchecked")
    private final List<String>[] picks = new List[]{new ArrayList<>(), new ArrayList<>()};
    private final String[] bans = new String[]{null, null};
    private final LinkedHashSet<String> effectiveBans = new LinkedHashSet<>();

    // Accumulated P1 & P2 picks from previous games (independent per side)
    @SuppressWarnings("unchecked")
    private final LinkedHashSet<String>[] selfLockedHeroes = new LinkedHashSet[]{
            new LinkedHashSet<>(), new LinkedHashSet<>()
    };

    // Pending hidden simultaneous submissions for current draft step
    @SuppressWarnings("unchecked")
    private final List<String>[] pendingSubmissions = new List[]{null, null};

    // Last revealed step info for dramatic UI animations
    private String lastRevealStep = null;
    private List<String> lastRevealTeam0 = List.of();
    private List<String> lastRevealTeam1 = List.of();

    private final List<GameRecord> history = new ArrayList<>();

    public DraftState() {}

    public int getSeriesGame() { return seriesGame; }
    public int[] getSeriesScore() { return seriesScore.clone(); }
    public Integer getSeriesWinner() { return seriesWinner; }
    public Step getStep() { return step; }
    public List<String> getPicks(int seat) { return List.copyOf(picks[seat]); }
    public String getBan(int seat) { return bans[seat]; }
    public List<String> getEffectiveBans() { return List.copyOf(effectiveBans); }
    public List<String> getSelfLockedHeroes(int seat) { return List.copyOf(selfLockedHeroes[seat]); }
    public boolean hasSubmitted(int seat) { return pendingSubmissions[seat] != null; }
    public List<GameRecord> getHistory() { return List.copyOf(history); }

    /**
     * Returns all legal hero IDs that {@code seat} may select for the current draft step.
     */
    public List<String> getLegalHeroesFor(int seat) {
        GameData gd = GameData.get();
        List<String> out = new ArrayList<>(gd.heroOrder.size());
        if (!step.isDraftActionStep()) return out;

        if (step == Step.B1) {
            // B1: Cannot ban any already-picked hero (from either side in P1)
            Set<String> pickedAny = new HashSet<>(picks[0]);
            pickedAny.addAll(picks[1]);
            for (String h : gd.heroOrder) {
                if (!pickedAny.contains(h)) {
                    out.add(h);
                }
            }
            return out;
        }

        // P1, P2, P3: Cannot pick own already-picked heroes, global B1 bans, or own self-locked P1/P2 heroes
        Set<String> blocked = new HashSet<>(picks[seat]);
        blocked.addAll(effectiveBans);
        blocked.addAll(selfLockedHeroes[seat]);
        for (String h : gd.heroOrder) {
            if (!blocked.contains(h)) {
                out.add(h);
            }
        }
        return out;
    }

    /**
     * Builds an immutable perspective-normalized snapshot for {@code seat}.
     */
    public DraftSnapshot snapshotFor(int seat) {
        int opp = 1 - seat;
        return new DraftSnapshot(
                seriesGame,
                new int[]{seriesScore[seat], seriesScore[opp]},
                step,
                List.copyOf(picks[seat]),
                List.copyOf(picks[opp]),
                List.copyOf(effectiveBans),
                List.copyOf(selfLockedHeroes[seat]),
                List.copyOf(selfLockedHeroes[opp]),
                getLegalHeroesFor(seat),
                List.copyOf(GameData.get().heroOrder)
        );
    }

    /**
     * Validates and records a simultaneous submission for {@code seat}.
     * Returns {@code null} if accepted, or an error message if invalid.
     * When both seats have submitted, automatically reveals and advances to the next step.
     */
    public String submit(int seat, List<String> heroIds) {
        if (seat != 0 && seat != 1) return "Invalid seat.";
        if (!step.isDraftActionStep()) return "Draft is not accepting submissions in step " + step.code + ".";
        if (pendingSubmissions[seat] != null) return "You have already locked in for " + step.code + ".";
        if (heroIds == null || heroIds.size() != step.requiredCount) {
            return "Step " + step.code + " requires exactly " + step.requiredCount + " hero(es).";
        }

        List<String> legal = getLegalHeroesFor(seat);
        Set<String> legalSet = new HashSet<>(legal);
        Set<String> unique = new LinkedHashSet<>();
        for (String raw : heroIds) {
            if (raw == null || raw.isBlank()) return "Hero ID cannot be empty.";
            String hid = raw.trim();
            if (!legalSet.contains(hid)) {
                if (step == Step.B1) {
                    return "Cannot ban hero '" + hid + "' (already picked or invalid).";
                }
                return "Hero '" + hid + "' is not legal to pick in " + step.code + ".";
            }
            if (!unique.add(hid)) {
                return "Duplicate hero '" + hid + "' in submission.";
            }
        }

        pendingSubmissions[seat] = List.copyOf(unique);
        if (pendingSubmissions[0] != null && pendingSubmissions[1] != null) {
            revealAndAdvance();
        }
        return null;
    }

    private void revealAndAdvance() {
        List<String> s0 = pendingSubmissions[0];
        List<String> s1 = pendingSubmissions[1];
        pendingSubmissions[0] = null;
        pendingSubmissions[1] = null;

        lastRevealStep = step.code;
        lastRevealTeam0 = s0;
        lastRevealTeam1 = s1;

        switch (step) {
            case P1 -> {
                picks[0].addAll(s0);
                picks[1].addAll(s1);
                step = Step.B1;
            }
            case B1 -> {
                bans[0] = s0.get(0);
                bans[1] = s1.get(0);
                effectiveBans.add(bans[0]);
                effectiveBans.add(bans[1]);
                step = Step.P2;
            }
            case P2 -> {
                picks[0].addAll(s0);
                picks[1].addAll(s1);
                step = Step.P3;
            }
            case P3 -> {
                picks[0].addAll(s0);
                picks[1].addAll(s1);
                step = Step.LOADOUT;
            }
            default -> {}
        }
    }

    public void enterCombat() {
        if (step == Step.LOADOUT) {
            step = Step.COMBAT;
        }
    }

    /**
     * Records the result of the current game, updates BO3 score, and transitions to GAME_OVER or SERIES_OVER.
     */
    public void recordGameResult(int winner, String winReason, int rounds) {
        if (winner != 0 && winner != 1) winner = 0;
        seriesScore[winner]++;

        history.add(new GameRecord(
                seriesGame,
                picks[0],
                picks[1],
                bans[0],
                bans[1],
                List.copyOf(selfLockedHeroes[0]),
                List.copyOf(selfLockedHeroes[1]),
                winner,
                winReason != null ? winReason : "elimination",
                rounds
        ));

        if (seriesScore[winner] >= winsNeeded || seriesGame >= bestOf) {
            seriesWinner = (seriesScore[0] >= seriesScore[1]) ? 0 : 1;
            step = Step.SERIES_OVER;
        } else {
            step = Step.GAME_OVER;
        }
    }

    /**
     * Advances from GAME_OVER to the next game's P1 draft step.
     * Independently locks each side's P1 & P2 picks from the finished game.
     */
    public boolean startNextGame() {
        if (step != Step.GAME_OVER || seriesWinner != null) return false;

        // Independently lock each side's P1 (index 0) and P2 (index 1) from this game
        for (int seat = 0; seat < 2; seat++) {
            if (picks[seat].size() >= 1) selfLockedHeroes[seat].add(picks[seat].get(0));
            if (picks[seat].size() >= 2) selfLockedHeroes[seat].add(picks[seat].get(1));
        }

        seriesGame++;
        picks[0].clear();
        picks[1].clear();
        bans[0] = null;
        bans[1] = null;
        effectiveBans.clear();
        pendingSubmissions[0] = null;
        pendingSubmissions[1] = null;
        lastRevealStep = null;
        lastRevealTeam0 = List.of();
        lastRevealTeam1 = List.of();
        step = Step.P1;
        return true;
    }

    /**
     * Resets the entire BO3 Championship series for a fresh rematch.
     */
    public void resetSeries() {
        seriesGame = 1;
        seriesScore[0] = 0;
        seriesScore[1] = 0;
        seriesWinner = null;
        step = Step.P1;
        picks[0].clear();
        picks[1].clear();
        bans[0] = null;
        bans[1] = null;
        effectiveBans.clear();
        selfLockedHeroes[0].clear();
        selfLockedHeroes[1].clear();
        pendingSubmissions[0] = null;
        pendingSubmissions[1] = null;
        lastRevealStep = null;
        lastRevealTeam0 = List.of();
        lastRevealTeam1 = List.of();
        history.clear();
    }

    /**
     * Validates that a submitted 4-hero loadout matches the exact 4 heroes drafted by {@code seat}.
     */
    public String validateLoadoutMatchesDraft(int seat, List<String> loadoutHeroIds) {
        if (picks[seat].size() != 4) return "Draft is not complete yet.";
        if (loadoutHeroIds == null || loadoutHeroIds.size() != 4) {
            return "Loadout must contain exactly the 4 drafted heroes.";
        }
        Set<String> expected = new HashSet<>(picks[seat]);
        Set<String> actual = new HashSet<>(loadoutHeroIds);
        if (!expected.equals(actual)) {
            return "Loadout heroes must exactly match your drafted heroes: " + picks[seat];
        }
        return null;
    }

    /**
     * Serializes the draft state for a specific viewer seat (0, 1, or -1 for spectator).
     * Pending simultaneous picks are hidden from the opponent until both sides submit!
     */
    public Map<String, Object> toMapForViewer(int viewerSeat) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("best_of", bestOf);
        m.put("wins_needed", winsNeeded);
        m.put("series_game", seriesGame);
        m.put("series_score", List.of(seriesScore[0], seriesScore[1]));
        m.put("series_winner", seriesWinner);
        m.put("step", step.code);
        m.put("step_required_count", step.requiredCount);
        m.put("step_is_ban", step.isBan);
        m.put("step_desc_zh", step.descZh);
        m.put("step_desc_en", step.descEn);

        m.put("p0_picks", List.copyOf(picks[0]));
        m.put("p1_picks", List.copyOf(picks[1]));
        m.put("p0_ban", bans[0]);
        m.put("p1_ban", bans[1]);
        m.put("effective_bans", List.copyOf(effectiveBans));
        m.put("p0_self_locks", List.copyOf(selfLockedHeroes[0]));
        m.put("p1_self_locks", List.copyOf(selfLockedHeroes[1]));

        m.put("p0_submitted", pendingSubmissions[0] != null);
        m.put("p1_submitted", pendingSubmissions[1] != null);

        // Only expose a seat's own pending submission before reveal (never expose opponent's!)
        if (viewerSeat == 0 && pendingSubmissions[0] != null) {
            m.put("my_pending", List.copyOf(pendingSubmissions[0]));
        } else if (viewerSeat == 1 && pendingSubmissions[1] != null) {
            m.put("my_pending", List.copyOf(pendingSubmissions[1]));
        } else {
            m.put("my_pending", Collections.emptyList());
        }

        if (viewerSeat == 0 || viewerSeat == 1) {
            m.put("legal_heroes", getLegalHeroesFor(viewerSeat));
        } else {
            m.put("legal_heroes", Collections.emptyList());
        }

        // Protected from B1 ban (both sides' P1 picks)
        Set<String> protectedB1 = new LinkedHashSet<>(picks[0]);
        protectedB1.addAll(picks[1]);
        m.put("b1_protected", List.copyOf(protectedB1));

        m.put("last_reveal_step", lastRevealStep);
        m.put("last_reveal_p0", lastRevealTeam0);
        m.put("last_reveal_p1", lastRevealTeam1);

        List<Map<String, Object>> histList = new ArrayList<>(history.size());
        for (GameRecord r : history) histList.add(r.toMap());
        m.put("history", histList);
        return m;
    }
}
