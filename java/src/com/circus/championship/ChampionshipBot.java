package com.circus.championship;

import com.circus.bot.Bot;
import com.circus.championship.DraftState.DraftSnapshot;
import com.circus.engine.Models.TeamConfig;

import java.util.List;

/**
 * Championship Bot interface: combines BO3 Ban/Pick drafting, optimal 4-hero loadout
 * construction, and 0.25s-budgeted combat AI.
 */
public interface ChampionshipBot extends Bot {
    /** Unified Championship time budget in seconds (0.25s). */
    double CHAMPIONSHIP_BUDGET_SEC = 0.25;
    long CHAMPIONSHIP_TIMEOUT_MS = 250L;

    /** Short unique registry ID (e.g. "champ_s_counter"). */
    String getChampionshipId();

    /** Combat algorithm tier label ("S", "A", "B+"). */
    String getTier();

    /** BP strategy identifier ("counter" or "denial"). */
    String getBpStrategy();

    /** Human-readable Chinese label for UI. */
    String getLabelZh();

    /** Human-readable English label for UI. */
    String getLabelEn();

    /**
     * Choose 1 hero (for P1, B1, P2) or 2 heroes (for P3) from {@code snapshot.legalHeroes()}.
     */
    List<String> chooseDraftAction(DraftSnapshot snapshot, int seat, long seed);

    /**
     * Arrange the 4 drafted heroes into optimal Ranks 1..4 and equip legal skills, trinkets, and variants.
     */
    TeamConfig buildLoadout(List<String> pickedHeroes, DraftSnapshot snapshot, int seat, long seed);
}
