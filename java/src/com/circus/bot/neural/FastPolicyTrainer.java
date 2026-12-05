package com.circus.bot.neural;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * Pure-Java CPU trainer for {@link FastSkillPolicyNet} using hierarchical residual
 * listwise Softmax Cross-Entropy with separate L2 regularization for shared vs per-skill deltas
 * and optional winner upweighting.
 */
public final class FastPolicyTrainer {
    static final int D = FastSkillPolicyNet.D;
    static final int ROLES = FastSkillPolicyNet.ROLES;
    static final int ROW_LEN = FastSkillPolicyNet.ROW_LEN;

    record Decision(int numActions, int chosenIdx, float weight, int[] skillIds, int[] roles, float[] feats) {}

    static final class Vocab {
        final Map<String, Integer> map = new LinkedHashMap<>();
        final List<String> keys = new ArrayList<>();

        int id(String key) {
            Integer idx = map.get(key);
            if (idx != null) return idx;
            int nid = keys.size();
            map.put(key, nid);
            keys.add(key);
            return nid;
        }
    }

    static List<Decision> load(List<Path> dirs, Vocab vocab, float winnerBoost) throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path d : dirs) {
            try (var st = Files.list(d)) {
                st.filter(p -> p.getFileName().toString().endsWith(".fdat")).sorted().forEach(files::add);
            }
        }
        List<Decision> out = new ArrayList<>(32768);
        for (Path p : files) {
            try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(p)))) {
                int winner = in.readInt();
                int count = in.readInt();
                for (int i = 0; i < count; i++) {
                    int side = in.readByte();
                    int na = in.readInt();
                    int chosen = in.readInt();
                    int[] sids = new int[na];
                    int[] roles = new int[na];
                    float[] feats = new float[na * D];
                    for (int a = 0; a < na; a++) {
                        sids[a] = vocab.id(in.readUTF());
                        roles[a] = in.readByte() & 0xFF;
                        int off = a * D;
                        for (int j = 0; j < D; j++) feats[off + j] = in.readFloat();
                    }
                    if (na > 1 && chosen >= 0 && chosen < na) {
                        float w = (winner >= 0 && winner == side) ? winnerBoost : 1.0f;
                        out.add(new Decision(na, chosen, w, sids, roles, feats));
                    }
                }
            }
        }
        return out;
    }

    static double[] eval(float[] shared, float[][] delta, List<Decision> list) {
        double loss = 0.0;
        int top1 = 0, top3 = 0, n = list.size();
        float[] logits = new float[64];
        for (int i = 0; i < n; i++) {
            Decision d = list.get(i);
            if (d.numActions > logits.length) logits = new float[d.numActions];
            float maxL = Float.NEGATIVE_INFINITY;
            for (int a = 0; a < d.numActions; a++) {
                float[] sk = d.skillIds[a] < delta.length ? delta[d.skillIds[a]] : null;
                int role = d.roles[a];
                float z = shared[D + role] + (sk != null ? sk[D + role] : 0f);
                int off = a * D;
                for (int j = 0; j < D; j++) {
                    float wj = shared[j] + (sk != null ? sk[j] : 0f);
                    z += wj * d.feats[off + j];
                }
                logits[a] = z;
                if (z > maxL) maxL = z;
            }
            double sumExp = 0.0;
            int better = 0;
            float chL = logits[d.chosenIdx];
            for (int a = 0; a < d.numActions; a++) {
                if (logits[a] > chL) better++;
                sumExp += Math.exp(logits[a] - maxL);
            }
            loss += (maxL + Math.log(sumExp) - chL);
            if (better == 0) top1++;
            if (better < 3) top3++;
        }
        return new double[]{loss / Math.max(1, n), top1 * 100.0 / Math.max(1, n), top3 * 100.0 / Math.max(1, n)};
    }

    public static void main(String[] args) throws Exception {
        List<Path> trainDirs = new ArrayList<>();
        List<Path> validDirs = new ArrayList<>();
        Path output = null;
        int epochs = 30, batch = 256;
        float baseLr = 0.015f, sharedWd = 0.0005f, skillWd = 0.004f, winnerBoost = 1.35f;
        long seed = 424242L;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--train" -> { for (String s : args[++i].split(",")) if (!s.isBlank()) trainDirs.add(Path.of(s.trim())); }
                case "--valid" -> { for (String s : args[++i].split(",")) if (!s.isBlank()) validDirs.add(Path.of(s.trim())); }
                case "--output" -> output = Path.of(args[++i]);
                case "--epochs" -> epochs = Integer.parseInt(args[++i]);
                case "--batch" -> batch = Integer.parseInt(args[++i]);
                case "--lr" -> baseLr = Float.parseFloat(args[++i]);
                case "--skill-wd" -> skillWd = Float.parseFloat(args[++i]);
                case "--winner-boost" -> winnerBoost = Float.parseFloat(args[++i]);
                default -> throw new IllegalArgumentException("Unknown arg: " + args[i]);
            }
        }
        if (trainDirs.isEmpty() || validDirs.isEmpty() || output == null) {
            throw new IllegalArgumentException("--train, --valid, --output required");
        }

        Vocab vocab = new Vocab();
        List<Decision> train = load(trainDirs, vocab, winnerBoost);
        List<Decision> valid = load(validDirs, vocab, 1.0f);
        int K = vocab.keys.size();

        float[] shared = new float[ROW_LEN];
        shared[1] = 0.6f;
        float[][] delta = new float[K][ROW_LEN];

        float[] mS = new float[ROW_LEN], vS = new float[ROW_LEN], gS = new float[ROW_LEN];
        float[][] mD = new float[K][ROW_LEN], vD = new float[K][ROW_LEN], gD = new float[K][ROW_LEN];
        boolean[] touched = new boolean[K];
        int[] touchedList = new int[K];

        System.out.printf(Locale.ROOT,
                "[FastPolicyTrainer] skills=%d params=%d | train=%d decisions | valid=%d decisions | winnerBoost=%.2f skillWd=%.4f%n",
                K, (K + 1) * ROW_LEN, train.size(), valid.size(), winnerBoost, skillWd);

        double[] initM = eval(shared, delta, valid);
        System.out.printf(Locale.ROOT,
                "[FastPolicyTrainer] epoch=0 (prior init) valid_nll=%.4f top1=%.2f%% top3=%.2f%%%n",
                initM[0], initM[1], initM[2]);

        int[] order = new int[train.size()];
        for (int i = 0; i < train.size(); i++) order[i] = i;
        Random rng = new Random(seed);
        float[] logits = new float[64];

        int step = 0, bestEpoch = 0;
        double bestNll = Double.POSITIVE_INFINITY;
        long t0 = System.nanoTime();

        for (int ep = 1; ep <= epochs; ep++) {
            for (int i = train.size() - 1; i > 0; i--) {
                int j = rng.nextInt(i + 1);
                int tmp = order[i]; order[i] = order[j]; order[j] = tmp;
            }
            double prog = (double) (ep - 1) / Math.max(1, epochs - 1);
            float lr = (float) (baseLr * (0.08 + 0.92 * 0.5 * (1.0 + Math.cos(Math.PI * prog))));
            double trainLoss = 0.0;

            for (int start = 0; start < train.size(); start += batch) {
                int end = Math.min(train.size(), start + batch);
                Arrays.fill(gS, 0f);
                int nTouched = 0;
                double wSum = 0.0;

                for (int idx = start; idx < end; idx++) {
                    Decision d = train.get(order[idx]);
                    if (d.numActions > logits.length) logits = new float[d.numActions];
                    float maxL = Float.NEGATIVE_INFINITY;
                    for (int a = 0; a < d.numActions; a++) {
                        int sid = d.skillIds[a];
                        float[] sk = delta[sid];
                        int role = d.roles[a];
                        float z = shared[D + role] + sk[D + role];
                        int off = a * D;
                        for (int j = 0; j < D; j++) z += (shared[j] + sk[j]) * d.feats[off + j];
                        logits[a] = z;
                        if (z > maxL) maxL = z;
                    }
                    double sumExp = 0.0;
                    for (int a = 0; a < d.numActions; a++) sumExp += Math.exp(logits[a] - maxL);
                    double logZ = maxL + Math.log(sumExp);
                    trainLoss += (logZ - logits[d.chosenIdx]);
                    wSum += d.weight;

                    for (int a = 0; a < d.numActions; a++) {
                        float p = (float) Math.exp(logits[a] - logZ);
                        float dl = (p - (a == d.chosenIdx ? 1f : 0f)) * d.weight;
                        int sid = d.skillIds[a];
                        if (!touched[sid]) {
                            touched[sid] = true;
                            touchedList[nTouched++] = sid;
                        }
                        float[] gd = gD[sid];
                        int role = d.roles[a];
                        gS[D + role] += dl;
                        gd[D + role] += dl;
                        int off = a * D;
                        for (int j = 0; j < D; j++) {
                            float val = dl * d.feats[off + j];
                            gS[j] += val;
                            gd[j] += val;
                        }
                    }
                }

                step++;
                float inv = (float) (1.0 / Math.max(1.0, wSum));
                float bc1 = (float) (1.0 - Math.pow(0.9, step));
                float bc2 = (float) (1.0 - Math.pow(0.999, step));
                adamUpdate(shared, gS, mS, vS, inv, lr, sharedWd, bc1, bc2);
                for (int ti = 0; ti < nTouched; ti++) {
                    int sid = touchedList[ti];
                    adamUpdate(delta[sid], gD[sid], mD[sid], vD[sid], inv, lr, skillWd, bc1, bc2);
                    Arrays.fill(gD[sid], 0f);
                    touched[sid] = false;
                }
            }

            double[] vm = eval(shared, delta, valid);
            boolean best = vm[0] < bestNll;
            if (best) {
                bestNll = vm[0];
                bestEpoch = ep;
                FastSkillPolicyNet model = new FastSkillPolicyNet();
                System.arraycopy(shared, 0, model.shared, 0, ROW_LEN);
                for (int k = 0; k < K; k++) {
                    float[] copy = Arrays.copyOf(delta[k], ROW_LEN);
                    model.skillDelta.put(vocab.keys.get(k), copy);
                }
                model.rebuildMerged();
                model.save(output);
            }
            if (ep <= 5 || ep % 5 == 0 || ep == epochs || best) {
                System.out.printf(Locale.ROOT,
                        "[FastPolicyTrainer] epoch=%02d/%02d train_nll=%.4f valid_nll=%.4f top1=%.2f%% top3=%.2f%%%s (%.1fs)%n",
                        ep, epochs, trainLoss / train.size(), vm[0], vm[1], vm[2], best ? " *BEST*" : "", (System.nanoTime() - t0) * 1e-9);
            }
        }
        System.out.printf(Locale.ROOT, "[FastPolicyTrainer] DONE best_epoch=%d best_valid_nll=%.4f saved=%s%n", bestEpoch, bestNll, output);
    }

    private static void adamUpdate(float[] w, float[] g, float[] m, float[] v, float inv, float lr, float wd, float bc1, float bc2) {
        for (int j = 0; j < w.length; j++) {
            float gj = Math.max(-5f, Math.min(5f, g[j] * inv));
            float mj = 0.9f * m[j] + 0.1f * gj;
            float vj = 0.999f * v[j] + 0.001f * gj * gj;
            m[j] = mj;
            v[j] = vj;
            w[j] -= lr * ((mj / bc1) / ((float) Math.sqrt(vj / bc2) + 1e-8f) + wd * w[j]);
        }
    }
}
