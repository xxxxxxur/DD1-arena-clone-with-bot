package com.circus.bot.stochastic;

import com.circus.engine.Models.*;

import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;

/**
 * Exact canonical 128-bit state key for {@link GameState}.
 *
 * Ignores non-strategic fields ({@code seed}, {@code turnCount}, {@code rng}, {@code winReason})
 * and hashes order-independent collections ({@code buffs}, {@code dots}, {@code skillUses},
 * {@code skillCooldowns}) using commutative multiset mixing so identical combat states reached
 * via different random paths or buff insertion orders map to the exact same key.
 */
public final class CanonicalStateKey {
    public final long h1;
    public final long h2;

    private CanonicalStateKey(long h1, long h2) {
        this.h1 = h1;
        this.h2 = h2;
    }

    public static CanonicalStateKey of(GameState s) {
        long a = 0x9E3779B97F4A7C15L;
        long b = 0xBF58476D1CE4E5B9L;

        a = mix1(a, s.roundNum);
        b = mix2(b, s.roundNum);
        a = mix1(a, s.firstTeamThisRound);
        b = mix2(b, s.firstTeamThisRound);
        a = mix1(a, s.activeTeam);
        b = mix2(b, s.activeTeam);
        a = mix1(a, s.finished ? 1L : 0L);
        b = mix2(b, s.finished ? 1L : 0L);
        a = mix1(a, s.winner == null ? -1L : s.winner);
        b = mix2(b, s.winner == null ? -1L : s.winner);
        long lockHash = s.lockedActorUid == null ? 0L : strHash(s.lockedActorUid);
        a = mix1(a, lockHash);
        b = mix2(b, lockHash);

        for (int t = 0; t < 2; t++) {
            ArrayList<UnitState> team = s.teams[t];
            int n = team.size();
            a = mix1(a, n);
            b = mix2(b, n);
            for (int i = 0; i < n; i++) {
                UnitState u = team.get(i);
                long uh1 = hashUnit1(u);
                long uh2 = hashUnit2(u);
                a = mix1(a, uh1);
                b = mix2(b, uh2);
            }
        }
        return new CanonicalStateKey(avalanche1(a), avalanche2(b));
    }

    /**
     * Exact structural equality check between two {@link GameState} instances, ignoring
     * RNG state, seed, and turnCount. Used to verify zero hash collisions in tests.
     */
    public static boolean exactEquals(GameState x, GameState y) {
        if (x == y) return true;
        if (x.roundNum != y.roundNum
                || x.firstTeamThisRound != y.firstTeamThisRound
                || x.activeTeam != y.activeTeam
                || x.finished != y.finished
                || !Objects.equals(x.winner, y.winner)
                || !Objects.equals(x.lockedActorUid, y.lockedActorUid)) {
            return false;
        }
        for (int t = 0; t < 2; t++) {
            ArrayList<UnitState> tx = x.teams[t];
            ArrayList<UnitState> ty = y.teams[t];
            if (tx.size() != ty.size()) return false;
            for (int i = 0, n = tx.size(); i < n; i++) {
                if (!unitEquals(tx.get(i), ty.get(i))) return false;
            }
        }
        return true;
    }

    private static boolean unitEquals(UnitState a, UnitState b) {
        if (!Objects.equals(a.uid, b.uid)
                || a.alive != b.alive
                || a.isCorpse != b.isCorpse
                || a.rank != b.rank
                || a.hp != b.hp) {
            return false;
        }
        if (!a.alive) return true;
        if (a.isCorpse) return a.corpseRounds == b.corpseRounds;
        if (a.stress != b.stress
                || a.actedThisRound != b.actedThisRound
                || a.stunned != b.stunned
                || a.dazed != b.dazed
                || a.atDeathsDoor != b.atDeathsDoor
                || a.markedRounds != b.markedRounds
                || a.stealthRounds != b.stealthRounds
                || a.riposteRounds != b.riposteRounds
                || a.guardRounds != b.guardRounds
                || a.guardBlockedRounds != b.guardBlockedRounds
                || a.aegisBlocks != b.aegisBlocks
                || a.deathblowResPenalty != b.deathblowResPenalty
                || a.freshStatusMask != b.freshStatusMask
                || a.isBeast != b.isBeast
                || a.transformedThisRound != b.transformedThisRound
                || Double.compare(a.finaleBonusPct, b.finaleBonusPct) != 0
                || a.isVirtuous != b.isVirtuous
                || a.isAfflicted != b.isAfflicted
                || !Objects.equals(a.guardingUid, b.guardingUid)
                || !Objects.equals(a.guardedByUid, b.guardedByUid)
                || !Objects.equals(a.traitId, b.traitId)
                || !Objects.equals(a.skillCooldowns, b.skillCooldowns)
                || !Objects.equals(a.skillUses, b.skillUses)) {
            return false;
        }
        return a.buffs.size() == b.buffs.size()
                && a.dots.size() == b.dots.size()
                && multisetBuffHash1(a) == multisetBuffHash1(b)
                && multisetBuffHash2(a) == multisetBuffHash2(b)
                && multisetDotHash1(a) == multisetDotHash1(b)
                && multisetDotHash2(a) == multisetDotHash2(b);
    }

    private static long hashUnit1(UnitState u) {
        long h = strHash(u.uid);
        if (!u.alive) return mix1(h, 0xDEADL);
        if (u.isCorpse) {
            h = mix1(h, 0xC0795EL);
            h = mix1(h, (u.rank << 16) | (u.hp << 4) | u.corpseRounds);
            return h;
        }
        long flags = (u.actedThisRound ? 1L : 0L)
                | (u.stunned ? 2L : 0L)
                | (u.dazed ? 4L : 0L)
                | (u.atDeathsDoor ? 8L : 0L)
                | (u.isBeast ? 16L : 0L)
                | (u.transformedThisRound ? 32L : 0L)
                | (u.isVirtuous ? 64L : 0L)
                | (u.isAfflicted ? 128L : 0L)
                | ((long) u.freshStatusMask << 8);
        h = mix1(h, ((long) u.rank << 40) | ((long) u.hp << 24) | ((long) u.stress << 12) | flags);
        h = mix1(h, ((long) u.markedRounds << 40) | ((long) u.stealthRounds << 32)
                | ((long) u.riposteRounds << 24) | ((long) u.guardRounds << 16)
                | ((long) u.guardBlockedRounds << 8) | u.aegisBlocks);
        h = mix1(h, ((long) u.deathblowResPenalty << 32) ^ Double.doubleToLongBits(u.finaleBonusPct));
        if (u.guardingUid != null) h = mix1(h, strHash(u.guardingUid) ^ 0x1111L);
        if (u.guardedByUid != null) h = mix1(h, strHash(u.guardedByUid) ^ 0x2222L);
        if (u.traitId != null) h = mix1(h, strHash(u.traitId) ^ 0x3333L);
        h = mix1(h, multisetBuffHash1(u));
        h = mix1(h, multisetDotHash1(u));
        h = mix1(h, mapHash1(u.skillCooldowns, 0x4444L));
        h = mix1(h, mapHash1(u.skillUses, 0x5555L));
        return h;
    }

    private static long hashUnit2(UnitState u) {
        long h = strHash(u.uid) ^ 0x94D049BB133111EBL;
        if (!u.alive) return mix2(h, 0xBEEFL);
        if (u.isCorpse) {
            h = mix2(h, 0xC0795E2L);
            h = mix2(h, (u.rank << 16) | (u.hp << 4) | u.corpseRounds);
            return h;
        }
        long flags = (u.actedThisRound ? 1L : 0L)
                | (u.stunned ? 2L : 0L)
                | (u.dazed ? 4L : 0L)
                | (u.atDeathsDoor ? 8L : 0L)
                | (u.isBeast ? 16L : 0L)
                | (u.transformedThisRound ? 32L : 0L)
                | (u.isVirtuous ? 64L : 0L)
                | (u.isAfflicted ? 128L : 0L)
                | ((long) u.freshStatusMask << 8);
        h = mix2(h, ((long) u.rank << 40) | ((long) u.hp << 24) | ((long) u.stress << 12) | flags);
        h = mix2(h, ((long) u.markedRounds << 40) | ((long) u.stealthRounds << 32)
                | ((long) u.riposteRounds << 24) | ((long) u.guardRounds << 16)
                | ((long) u.guardBlockedRounds << 8) | u.aegisBlocks);
        h = mix2(h, ((long) u.deathblowResPenalty << 32) ^ Double.doubleToLongBits(u.finaleBonusPct));
        if (u.guardingUid != null) h = mix2(h, strHash(u.guardingUid) ^ 0x1111L);
        if (u.guardedByUid != null) h = mix2(h, strHash(u.guardedByUid) ^ 0x2222L);
        if (u.traitId != null) h = mix2(h, strHash(u.traitId) ^ 0x3333L);
        h = mix2(h, multisetBuffHash2(u));
        h = mix2(h, multisetDotHash2(u));
        h = mix2(h, mapHash2(u.skillCooldowns, 0x4444L));
        h = mix2(h, mapHash2(u.skillUses, 0x5555L));
        return h;
    }

    private static long multisetBuffHash1(UnitState u) {
        long sum = 0L;
        for (int i = 0, n = u.buffs.size(); i < n; i++) {
            ActiveBuff b = u.buffs.get(i);
            long x = ((long) b.statId << 48)
                    ^ ((long) b.condBit << 32)
                    ^ ((long) b.roundsLeft << 16)
                    ^ (b.isDebuff ? 1L : 0L)
                    ^ (b.freshThisTurn ? 2L : 0L)
                    ^ Double.doubleToLongBits(b.value);
            sum += avalanche1(x);
        }
        return sum ^ ((long) u.buffs.size() * 0x9E3779B97F4A7C15L);
    }

    private static long multisetBuffHash2(UnitState u) {
        long sum = 0L;
        for (int i = 0, n = u.buffs.size(); i < n; i++) {
            ActiveBuff b = u.buffs.get(i);
            long x = ((long) b.statId << 48)
                    ^ ((long) b.condBit << 32)
                    ^ ((long) b.roundsLeft << 16)
                    ^ (b.isDebuff ? 1L : 0L)
                    ^ (b.freshThisTurn ? 2L : 0L)
                    ^ Double.doubleToLongBits(b.value);
            sum += avalanche2(x ^ 0x517CC1B727220A95L);
        }
        return sum ^ ((long) u.buffs.size() * 0xBF58476D1CE4E5B9L);
    }

    private static long multisetDotHash1(UnitState u) {
        long sum = 0L;
        for (int i = 0, n = u.dots.size(); i < n; i++) {
            ActiveDot d = u.dots.get(i);
            long x = ((long) d.kind << 32) | ((long) d.amount << 16) | (d.roundsLeft & 0xFFFFL);
            sum += avalanche1(x);
        }
        return sum ^ ((long) u.dots.size() * 0x9E3779B97F4A7C15L);
    }

    private static long multisetDotHash2(UnitState u) {
        long sum = 0L;
        for (int i = 0, n = u.dots.size(); i < n; i++) {
            ActiveDot d = u.dots.get(i);
            long x = ((long) d.kind << 32) | ((long) d.amount << 16) | (d.roundsLeft & 0xFFFFL);
            sum += avalanche2(x ^ 0xA0761D6478BD642FL);
        }
        return sum ^ ((long) u.dots.size() * 0xBF58476D1CE4E5B9L);
    }

    private static long mapHash1(Map<String, Integer> map, long salt) {
        if (map == null || map.isEmpty()) return 0L;
        long sum = 0L;
        for (Map.Entry<String, Integer> e : map.entrySet()) {
            int v = e.getValue() == null ? 0 : e.getValue();
            if (v == 0) continue;
            sum += avalanche1(strHash(e.getKey()) ^ ((long) v * 0x9E3779B97F4A7C15L) ^ salt);
        }
        return sum;
    }

    private static long mapHash2(Map<String, Integer> map, long salt) {
        if (map == null || map.isEmpty()) return 0L;
        long sum = 0L;
        for (Map.Entry<String, Integer> e : map.entrySet()) {
            int v = e.getValue() == null ? 0 : e.getValue();
            if (v == 0) continue;
            sum += avalanche2(strHash(e.getKey()) ^ ((long) v * 0xBF58476D1CE4E5B9L) ^ salt);
        }
        return sum;
    }

    private static long strHash(String s) {
        long h = 0xCBF29CE484222325L;
        for (int i = 0, n = s.length(); i < n; i++) {
            h ^= s.charAt(i);
            h *= 0x100000001B3L;
        }
        return h;
    }

    private static long mix1(long h, long v) {
        return avalanche1(h ^ (v + 0x9E3779B97F4A7C15L));
    }

    private static long mix2(long h, long v) {
        return avalanche2(h ^ (v + 0xBF58476D1CE4E5B9L));
    }

    private static long avalanche1(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static long avalanche2(long z) {
        z = (z ^ (z >>> 33)) * 0xFF51AFD7ED558CCDL;
        z = (z ^ (z >>> 33)) * 0xC4CEB9FE1A85EC53L;
        return z ^ (z >>> 33);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof CanonicalStateKey other)) return false;
        return h1 == other.h1 && h2 == other.h2;
    }

    @Override
    public int hashCode() {
        return Long.hashCode(h1 ^ (h2 * 31L));
    }

    @Override
    public String toString() {
        return String.format("%016x:%016x", h1, h2);
    }
}
