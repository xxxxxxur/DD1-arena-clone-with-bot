package com.circus.bot;

import com.circus.engine.ArenaEngine;
import com.circus.engine.Models;
import com.circus.engine.Models.*;
import java.util.Arrays;

/** Antisymmetric features: linear win-odds evaluator shared by training and search. */
final class AstraPosition {
    static final int SHARED = 56, PER_HERO = 9, D = SHARED + 18 * PER_HERO;
    private final DeepSetsPosition position = new DeepSetsPosition();
    private final float[] features = new float[D];
    private static int hero(String id) {
        return switch (id) {
            case "crusader" -> 0; case "highwayman" -> 1; case "bounty_hunter" -> 2;
            case "houndmaster" -> 3; case "man_at_arms" -> 4; case "hellion" -> 5;
            case "leper" -> 6; case "flagellant" -> 7; case "shieldbreaker" -> 8;
            case "abomination" -> 9; case "grave_robber" -> 10; case "jester" -> 11;
            case "occultist" -> 12; case "plague_doctor" -> 13; case "vestal" -> 14;
            case "arbalest" -> 15; case "musketeer" -> 16; case "antiquarian" -> 17;
            default -> -1;
        };
    }
    float[] encode(ArenaEngine e) {
        position.encode(e);
        Arrays.fill(features, 0);
        for (int t = 0; t < 2; t++) {
            int sign = 1 - 2*t;
            double worst = 0, worstStress = 0, bestHeal = 0, bestDamage = 0;
            for (UnitState u : e.state.teams[t]) {
                if (!u.alive || u.isCorpse) continue;
                float[] x = position.row[4*t + u.rank-1];
                for (int i = 0; i < x.length; i++) features[i] += sign * x[i];
                double hp = x[1], stress = x[5], incoming = 0, horror = 0;
                for (ActiveDot d : u.dots) {
                    double amount = d.amount * Math.min(d.roundsLeft, 3);
                    if (d.kind == Models.DOT_HORROR) horror += amount;
                    else incoming += d.kind == Models.DOT_REGEN ? -amount : amount;
                }
                double nextHp = Math.clamp((u.hp - .60 * incoming) / u.maxHp, 0, 1);
                double nextStress = Math.min(1.1, stress + horror/300);
                features[39] += sign * nextHp;
                features[40] += sign * nextStress;
                features[41] += sign * Math.max(0, nextStress - .50);
                features[42] += sign * (u.atDeathsDoor ? x[4] : 0);
                features[43] += sign * hp * x[26];
                features[44] += sign * x[17] * (1 - hp);
                features[45] += sign * (u.atDeathsDoor ? x[12] + x[14] + x[15] : 0);
                features[46] += sign * Math.min(3, u.finaleBonusPct);
                features[47] += sign * Math.min(1.4, x[20]) * hp;
                features[48] += sign * Math.min(1, x[21]);
                features[49] += sign * x[10] * (x[26] + x[31]);
                features[50] += sign * Math.max(0, .35 - nextHp);
                worst = Math.max(worst, (1-nextHp)*(1-nextHp) * (u.guardedByUid != null ? .7 : 1));
                worstStress = Math.max(worstStress, nextStress);
                bestHeal = Math.max(bestHeal, x[31]);
                bestDamage = Math.max(bestDamage, x[26]);
                int id = hero(u.heroId);
                if (id < 0) continue;
                int b = SHARED + PER_HERO * id;
                features[b + u.rank - 1] += sign;
                features[b + 4] += sign * hp;
                features[b + 5] += sign * nextStress;
                features[b + 6] += sign * x[3];
                features[b + 7] += sign * x[26];
                features[b + 8] += sign * x[9];
            }
            features[51] += sign * worst;
            features[52] += sign * worstStress;
            features[53] += sign * bestHeal;
            features[54] += sign * bestDamage;
        }
        features[55] = e.state.activeTeam == 0 ? 1 : -1;
        return features;
    }
}
