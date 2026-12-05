package com.circus.bot.neural;

import com.circus.engine.ArenaEngine;
import com.circus.engine.Models;
import com.circus.engine.Models.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * Ultra-fast (~60 ns) per-skill & target-hero rollout policy network for pure-CPU search.
 *
 * Uses a hierarchical residual parameterization during training:
 *   logit(key, role, x) = dot(sharedW + skillW[key], x) + sharedRole[role] + skillRole[key][role]
 *
 * At load/inference time, {@code shared} and {@code skill} weights are pre-merged into a single
 * flat {@code float[D + ROLES]} row per skill key so scoring any action inside {@code scoreActionEv}
 * is a single 20-float dot product + 1 array lookup with ZERO allocations and ZERO {@code EffectiveStats} calls.
 */
public final class FastSkillPolicyNet {
    public static final int MAGIC = 0x46535031; // "FSP1"
    public static final int D = 20;
    public static final int ROLES = 19; // 0 = none/multi/corpse, 1..18 = heroIndex + 1
    public static final int ROW_LEN = D + ROLES;

    public final float[] shared;                 // [ROW_LEN]
    public final Map<String, float[]> skillDelta; // [ROW_LEN] per skill key (for training/saving)
    private final Map<String, float[]> merged;    // [ROW_LEN] pre-merged for 60ns inference

    public FastSkillPolicyNet() {
        this.shared = new float[ROW_LEN];
        this.shared[1] = 0.6f; // gentle initial heuristic prior weight
        this.skillDelta = new LinkedHashMap<>();
        this.merged = new HashMap<>(256);
    }

    public static String actionKey(Action a) {
        return "SKILL".equals(a.kind) ? a.skillId : a.kind;
    }

    /** Encode 20 O(1) features into {@code x} and return target role index in {@code [0, 18]}. */
    public static int encode(ArenaEngine e, Action a, double prior, boolean allyDd, float[] x) {
        UnitState u = e.findUnit(a.actorUid);
        UnitState t = null;
        int tn = a.targetUids.size();
        SkillDef sk = (u != null && "SKILL".equals(a.kind)) ? u.heroDef.getSkill(a.skillId) : null;
        boolean enemySkill = sk != null && "enemy".equals(sk.targetTeam);

        float maxWound = 0f, maxStress = 0f, anyDd = 0f, anyActed = 0f, anyProt = 0f;
        float anyMark = 0f, anyStun = 0f, anyRip = 0f, anyDot = 0f, tRank = 0f;
        int role = 0;

        if (tn == 1) {
            UnitState raw = e.findUnit(a.targetUids.get(0));
            if (raw != null && raw.alive && !raw.isCorpse) {
                t = raw;
                if (enemySkill && !sk.ignoresGuard && raw.guardedByUid != null) {
                    UnitState g = e.findUnit(raw.guardedByUid);
                    if (g != null && g.alive && !g.isCorpse) t = g;
                }
                int hid = RichPositionEncoder.heroIndex(t.heroId);
                role = hid >= 0 ? (hid + 1) : 0;
                maxWound = 1f - t.hp / (float) Math.max(1, t.maxHp);
                maxStress = t.stress / 180f;
                anyDd = t.atDeathsDoor ? 1f : 0f;
                anyActed = t.actedThisRound ? 1f : 0f;
                anyProt = (t.aegisBlocks > 0 || t.guardedByUid != null) ? 1f : 0f;
                anyMark = t.markedRounds > 0 ? 1f : 0f;
                anyStun = t.stunned ? 1f : 0f;
                anyRip = t.riposteRounds > 0 ? 1f : 0f;
                anyDot = (t.hasDotKind(Models.DOT_BLEED) || t.hasDotKind(Models.DOT_BLIGHT)) ? 1f : 0f;
                tRank = t.rank * 0.25f;
            }
        } else if (tn > 1) {
            for (int i = 0; i < tn; i++) {
                UnitState ti = e.findUnit(a.targetUids.get(i));
                if (ti == null || !ti.alive || ti.isCorpse) continue;
                float w = 1f - ti.hp / (float) Math.max(1, ti.maxHp);
                if (w > maxWound) maxWound = w;
                float st = ti.stress / 180f;
                if (st > maxStress) maxStress = st;
                if (ti.atDeathsDoor) anyDd = 1f;
                if (ti.actedThisRound) anyActed = 1f;
                if (ti.aegisBlocks > 0 || ti.guardedByUid != null) anyProt = 1f;
                if (ti.markedRounds > 0) anyMark = 1f;
                if (ti.stunned) anyStun = 1f;
                if (ti.riposteRounds > 0) anyRip = 1f;
                if (ti.hasDotKind(Models.DOT_BLEED) || ti.hasDotKind(Models.DOT_BLIGHT)) anyDot = 1f;
                tRank += ti.rank * 0.25f;
            }
            tRank /= tn;
        }

        x[0] = 1f;
        x[1] = (float) Math.max(-2.5, Math.min(6.0, prior / 400.0));
        x[2] = maxWound;
        x[3] = maxWound * maxWound;
        x[4] = anyDd;
        x[5] = anyActed;
        x[6] = maxStress;
        x[7] = maxStress >= (130f / 180f) ? 1f : 0f;
        x[8] = anyProt;
        x[9] = anyMark;
        x[10] = anyStun;
        x[11] = anyRip;
        x[12] = tRank;
        x[13] = u == null ? 0f : (1f - u.hp / (float) Math.max(1, u.maxHp));
        x[14] = (u != null && u.atDeathsDoor) ? 1f : 0f;
        x[15] = u == null ? 0f : (u.rank * 0.25f);
        x[16] = 1f / Math.max(1, e.state.roundNum);
        x[17] = tn * 0.25f;
        x[18] = anyDot;
        x[19] = allyDd ? 1f : 0f;
        return role;
    }

    public void rebuildMerged() {
        merged.clear();
        for (var entry : skillDelta.entrySet()) {
            float[] d = entry.getValue();
            float[] m = new float[ROW_LEN];
            for (int i = 0; i < ROW_LEN; i++) m[i] = shared[i] + d[i];
            merged.put(entry.getKey(), m);
        }
    }

    /**
     * Ultra-fast zero-duplicate-lookup rollout scorer called directly from {@code NeuralRichBot}
     * with the already-resolved {@code actor}, {@code sk}, and {@code singleTarget} (for 1-target skills).
     */
    public double rolloutScoreResolved(
            ArenaEngine e, Action a, UnitState actor, SkillDef sk, UnitState singleTarget,
            double prior, boolean allyDd, float[] x
    ) {
        int tn = a.targetUids.size();
        float maxWound = 0f, maxStress = 0f, anyDd = 0f, anyActed = 0f, anyProt = 0f;
        float anyMark = 0f, anyStun = 0f, anyRip = 0f, anyDot = 0f, tRank = 0f;
        int role = 0;

        if (tn == 1 && singleTarget != null) {
            int hid = RichPositionEncoder.heroIndex(singleTarget.heroId);
            role = hid >= 0 ? (hid + 1) : 0;
            maxWound = 1f - singleTarget.hp / (float) Math.max(1, singleTarget.maxHp);
            maxStress = singleTarget.stress / 180f;
            anyDd = singleTarget.atDeathsDoor ? 1f : 0f;
            anyActed = singleTarget.actedThisRound ? 1f : 0f;
            anyProt = (singleTarget.aegisBlocks > 0 || singleTarget.guardedByUid != null) ? 1f : 0f;
            anyMark = singleTarget.markedRounds > 0 ? 1f : 0f;
            anyStun = singleTarget.stunned ? 1f : 0f;
            anyRip = singleTarget.riposteRounds > 0 ? 1f : 0f;
            if (!singleTarget.dots.isEmpty()) {
                for (int j = 0, dn = singleTarget.dots.size(); j < dn; j++) {
                    int k = singleTarget.dots.get(j).kind;
                    if (k == Models.DOT_BLEED || k == Models.DOT_BLIGHT) { anyDot = 1f; break; }
                }
            }
            tRank = singleTarget.rank * 0.25f;
        } else if (tn > 1) {
            for (int i = 0; i < tn; i++) {
                UnitState ti = e.findUnit(a.targetUids.get(i));
                if (ti == null || !ti.alive || ti.isCorpse) continue;
                float w = 1f - ti.hp / (float) Math.max(1, ti.maxHp);
                if (w > maxWound) maxWound = w;
                float st = ti.stress / 180f;
                if (st > maxStress) maxStress = st;
                if (ti.atDeathsDoor) anyDd = 1f;
                if (ti.actedThisRound) anyActed = 1f;
                if (ti.aegisBlocks > 0 || ti.guardedByUid != null) anyProt = 1f;
                if (ti.markedRounds > 0) anyMark = 1f;
                if (ti.stunned) anyStun = 1f;
                if (ti.riposteRounds > 0) anyRip = 1f;
                if (anyDot == 0f && !ti.dots.isEmpty()) {
                    for (int j = 0, dn = ti.dots.size(); j < dn; j++) {
                        int k = ti.dots.get(j).kind;
                        if (k == Models.DOT_BLEED || k == Models.DOT_BLIGHT) { anyDot = 1f; break; }
                    }
                }
                tRank += ti.rank * 0.25f;
            }
            tRank /= tn;
        }

        x[0] = 1f;
        x[1] = (float) Math.max(-2.5, Math.min(6.0, prior / 400.0));
        x[2] = maxWound;
        x[3] = maxWound * maxWound;
        x[4] = anyDd;
        x[5] = anyActed;
        x[6] = maxStress;
        x[7] = maxStress >= (130f / 180f) ? 1f : 0f;
        x[8] = anyProt;
        x[9] = anyMark;
        x[10] = anyStun;
        x[11] = anyRip;
        x[12] = tRank;
        x[13] = actor == null ? 0f : (1f - actor.hp / (float) Math.max(1, actor.maxHp));
        x[14] = (actor != null && actor.atDeathsDoor) ? 1f : 0f;
        x[15] = actor == null ? 0f : (actor.rank * 0.25f);
        x[16] = 1f / Math.max(1, e.state.roundNum);
        x[17] = tn * 0.25f;
        x[18] = anyDot;
        x[19] = allyDd ? 1f : 0f;

        float[] w = merged.get(actionKey(a));
        if (w == null) w = shared;
        double logit = w[D + role];
        for (int i = 0; i < D; i++) logit += w[i] * x[i];
        return 0.16 * prior + 225.0 * logit;
    }

    /** Ultra-fast rollout score combining learned skill logit with gentle heuristic anchor. */
    public double rolloutScore(ArenaEngine e, Action a, double prior, boolean allyDd, float[] xBuf) {
        int role = encode(e, a, prior, allyDd, xBuf);
        float[] w = merged.get(actionKey(a));
        if (w == null) w = shared;
        double logit = w[D + role];
        for (int i = 0; i < D; i++) logit += w[i] * xBuf[i];
        return 0.16 * prior + 225.0 * logit;
    }

    /** Raw logit for training / root ranking. */
    public float logit(String key, int role, float[] x) {
        float[] w = merged.get(key);
        if (w == null) w = shared;
        float z = w[D + role];
        for (int i = 0; i < D; i++) z += w[i] * x[i];
        return z;
    }

    public float[] getOrCreateDelta(String key) {
        return skillDelta.computeIfAbsent(key, k -> new float[ROW_LEN]);
    }

    public void save(Path file) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, "fsp-", ".tmp");
        try {
            try (var os = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                os.writeInt(MAGIC);
                os.writeInt(D);
                os.writeInt(ROLES);
                for (float f : shared) os.writeFloat(f);
                os.writeInt(skillDelta.size());
                for (var entry : skillDelta.entrySet()) {
                    os.writeUTF(entry.getKey());
                    for (float f : entry.getValue()) os.writeFloat(f);
                }
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public static FastSkillPolicyNet load(Path file) throws IOException {
        try (var is = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            int magic = is.readInt();
            if (magic != MAGIC) throw new IOException("Invalid FastSkillPolicyNet magic: " + Integer.toHexString(magic));
            int d = is.readInt(), roles = is.readInt();
            if (d != D || roles != ROLES) throw new IOException("Dimension mismatch: d=" + d + " roles=" + roles);
            FastSkillPolicyNet net = new FastSkillPolicyNet();
            for (int i = 0; i < ROW_LEN; i++) net.shared[i] = readFinite(is);
            int count = is.readInt();
            for (int k = 0; k < count; k++) {
                String key = is.readUTF();
                float[] delta = new float[ROW_LEN];
                for (int i = 0; i < ROW_LEN; i++) delta[i] = readFinite(is);
                net.skillDelta.put(key, delta);
            }
            if (is.read() != -1) throw new IOException("Unexpected trailing bytes in " + file);
            net.rebuildMerged();
            return net;
        }
    }

    private static float readFinite(DataInputStream is) throws IOException {
        float f = is.readFloat();
        if (!Float.isFinite(f)) throw new IOException("Non-finite FastSkillPolicy weight");
        return f;
    }
}
