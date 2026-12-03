package com.circus.bot;

import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.Action;
import com.circus.engine.Models.UnitState;

/** A cheap public-position description of a move. Same features in the offline teacher and the rollout. */
final class AstraMoveFeatures {
    static final int D = 16;
    final float[] x = new float[D];
    String targetRole;
    static String key(Action a) { return "SKILL".equals(a.kind) ? a.skillId : a.kind; }

    private static final java.util.Map<String,float[]> WEIGHTS = new java.util.HashMap<>();
    private static final java.util.Map<String,Integer> ROLES = new java.util.HashMap<>();
    static {
        for (int i=0; i<AstraPolicyWeights.SKILLS.length; i++) WEIGHTS.put(AstraPolicyWeights.SKILLS[i], AstraPolicyWeights.ROWS[i]);
        for (int i=0; i<AstraPolicyWeights.ROLES.length; i++) ROLES.put(AstraPolicyWeights.ROLES[i], i);
    }

    double rolloutScore(ArenaEngine e, Action a, double prior) {
        float[] w = WEIGHTS.get(key(a));
        if (w == null) return prior;
        encode(e, a, prior);
        double logit = w[D + ROLES.getOrDefault(targetRole, 0)];
        for (int i = 0; i < D; i++) logit += w[i] * x[i];
        return .18 * prior + 215 * logit;
    }

    void encode(ArenaEngine e, Action a, double prior) {
        UnitState u = e.findUnit(a.actorUid);
        UnitState t = a.targetUids.size() == 1 ? e.findUnit(a.targetUids.get(0)) : null;
        targetRole = t == null || t.isCorpse ? "" : t.heroId;
        x[0] = 1;
        x[1] = (float)Math.clamp(prior / 400, -2, 6);
        x[2] = t == null ? 0 : 1 - t.hp / (float)t.maxHp;
        x[3] = t != null && t.atDeathsDoor ? 1 : 0;
        x[4] = t != null && t.actedThisRound ? 1 : 0;
        x[5] = t == null ? 0 : t.stress / 180f;
        x[6] = t != null && (t.aegisBlocks > 0 || t.guardedByUid != null) ? 1 : 0;
        x[7] = t != null && t.markedRounds > 0 ? 1 : 0;
        x[8] = u == null ? 0 : 1 - u.hp / (float)u.maxHp;
        x[9] = u != null && u.atDeathsDoor ? 1 : 0;
        x[10] = 1f / e.state.roundNum;
        x[11] = a.targetUids.size() / 4f;
        x[12] = t != null && t.stunned ? 1 : 0;
        x[13] = t != null && t.riposteRounds > 0 ? 1 : 0;
        x[14] = t == null ? 0 : t.rank * .25f;
        x[15] = u == null ? 0 : u.rank * .25f;
    }
}
