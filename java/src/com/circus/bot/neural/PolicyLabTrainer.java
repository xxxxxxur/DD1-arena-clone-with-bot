package com.circus.bot.neural;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * Pure-Java CPU trainer for {@link RichActionPolicyNet} via listwise Softmax Cross-Entropy.
 */
public final class PolicyLabTrainer {
    static final int D = ActionFeatureEncoder.D;

    static final class DecisionSet {
        final float[] allFeats;
        final int[] offsets;
        final int[] numActions;
        final int[] chosen;
        final int size;
        final int maxActions;

        DecisionSet(float[] allFeats, int[] offsets, int[] numActions, int[] chosen, int size, int maxActions) {
            this.allFeats = allFeats;
            this.offsets = offsets;
            this.numActions = numActions;
            this.chosen = chosen;
            this.size = size;
            this.maxActions = maxActions;
        }
    }

    static DecisionSet load(List<Path> dirs) throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path dir : dirs) {
            try (var st = Files.list(dir)) {
                st.filter(p -> p.getFileName().toString().endsWith(".pdat")).sorted().forEach(files::add);
            }
        }
        List<float[]> chunks = new ArrayList<>();
        List<Integer> numList = new ArrayList<>();
        List<Integer> chosenList = new ArrayList<>();
        int totalFloats = 0, maxA = 2;

        for (Path p : files) {
            try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(p)))) {
                int n = in.readInt();
                for (int i = 0; i < n; i++) {
                    int na = in.readInt();
                    int ch = in.readInt();
                    float[] f = new float[na * D];
                    for (int k = 0; k < f.length; k++) f[k] = in.readFloat();
                    if (na > 1 && ch >= 0 && ch < na) {
                        chunks.add(f);
                        numList.add(na);
                        chosenList.add(ch);
                        totalFloats += f.length;
                        if (na > maxA) maxA = na;
                    }
                }
            }
        }
        int sz = chunks.size();
        float[] flat = new float[totalFloats];
        int[] offsets = new int[sz];
        int[] nums = new int[sz];
        int[] chosen = new int[sz];
        int pos = 0;
        for (int i = 0; i < sz; i++) {
            float[] c = chunks.get(i);
            offsets[i] = pos;
            nums[i] = numList.get(i);
            chosen[i] = chosenList.get(i);
            System.arraycopy(c, 0, flat, pos, c.length);
            pos += c.length;
        }
        return new DecisionSet(flat, offsets, nums, chosen, sz, maxA);
    }

    static double[] evaluate(RichActionPolicyNet net, DecisionSet ds) {
        RichActionPolicyNet.GradBuffer gb = new RichActionPolicyNet.GradBuffer(net);
        float[] logits = new float[ds.maxActions];
        float[][] hBuf = new float[ds.maxActions][net.h];
        for (int i = 0; i < ds.size; i++) {
            net.accumulateDecision(ds.allFeats, ds.offsets[i], ds.numActions[i], ds.chosen[i], logits, hBuf, gb, false);
        }
        return new double[]{
                gb.lossSum / Math.max(1, gb.count),
                gb.top1Correct * 100.0 / Math.max(1, gb.count),
                gb.top3Correct * 100.0 / Math.max(1, gb.count)
        };
    }

    public static void main(String[] args) throws Exception {
        List<Path> trainDirs = new ArrayList<>();
        List<Path> validDirs = new ArrayList<>();
        Path output = null;
        int h = 24;
        int epochs = 30;
        int batch = 128;
        float baseLr = 0.003f;
        float wd = 0.001f;
        long seed = 13579L;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--train" -> { for (String s : args[++i].split(",")) if (!s.isBlank()) trainDirs.add(Path.of(s.trim())); }
                case "--valid" -> { for (String s : args[++i].split(",")) if (!s.isBlank()) validDirs.add(Path.of(s.trim())); }
                case "--output" -> output = Path.of(args[++i]);
                case "--h" -> h = Integer.parseInt(args[++i]);
                case "--epochs" -> epochs = Integer.parseInt(args[++i]);
                case "--batch" -> batch = Integer.parseInt(args[++i]);
                case "--lr" -> baseLr = Float.parseFloat(args[++i]);
                case "--wd" -> wd = Float.parseFloat(args[++i]);
                case "--seed" -> seed = Long.parseLong(args[++i]);
                default -> throw new IllegalArgumentException("Unknown arg: " + args[i]);
            }
        }
        if (trainDirs.isEmpty() || validDirs.isEmpty() || output == null) {
            throw new IllegalArgumentException("--train, --valid, --output required");
        }

        DecisionSet train = load(trainDirs);
        DecisionSet valid = load(validDirs);
        RichActionPolicyNet net = new RichActionPolicyNet(h, seed);

        System.out.printf(Locale.ROOT,
                "[PolicyTrainer] D=%d H=%d params=%d | train=%d decisions | valid=%d decisions%n",
                net.d, net.h, net.parameterCount(), train.size, valid.size);

        double[] initM = evaluate(net, valid);
        System.out.printf(Locale.ROOT,
                "[PolicyTrainer] epoch=0 (prior-only init) valid_nll=%.4f top1=%.2f%% top3=%.2f%%%n",
                initM[0], initM[1], initM[2]);

        float[] mLin = new float[net.d], vLin = new float[net.d];
        float[][] mW1 = new float[net.d][net.h], vW1 = new float[net.d][net.h];
        float[] mB1 = new float[net.h], vB1 = new float[net.h];
        float[] mW2 = new float[net.h], vW2 = new float[net.h];

        RichActionPolicyNet.GradBuffer gb = new RichActionPolicyNet.GradBuffer(net);
        float[] logits = new float[train.maxActions];
        float[][] hBuf = new float[train.maxActions][net.h];
        int[] order = new int[train.size];
        for (int i = 0; i < train.size; i++) order[i] = i;
        Random rng = new Random(seed);

        int step = 0;
        double bestNll = Double.POSITIVE_INFINITY;
        int bestEpoch = 0;
        long t0 = System.nanoTime();

        for (int ep = 1; ep <= epochs; ep++) {
            for (int i = train.size - 1; i > 0; i--) {
                int j = rng.nextInt(i + 1);
                int tmp = order[i]; order[i] = order[j]; order[j] = tmp;
            }
            double prog = (double) (ep - 1) / Math.max(1, epochs - 1);
            float lr = (float) (baseLr * (0.1 + 0.9 * 0.5 * (1.0 + Math.cos(Math.PI * prog))));
            double trainLoss = 0.0;

            for (int start = 0; start < train.size; start += batch) {
                int end = Math.min(train.size, start + batch);
                gb.zero();
                for (int idx = start; idx < end; idx++) {
                    int s = order[idx];
                    net.accumulateDecision(train.allFeats, train.offsets[s], train.numActions[s], train.chosen[s], logits, hBuf, gb, true);
                }
                trainLoss += gb.lossSum;
                step++;
                float inv = 1f / Math.max(1, gb.count);
                float bc1 = (float) (1.0 - Math.pow(0.9, step));
                float bc2 = (float) (1.0 - Math.pow(0.999, step));

                adam1D(net.lin, gb.dLin, mLin, vLin, inv, lr, wd, bc1, bc2);
                for (int i = 0; i < net.d; i++) adam1D(net.w1[i], gb.dW1[i], mW1[i], vW1[i], inv, lr, wd, bc1, bc2);
                adam1D(net.b1, gb.dB1, mB1, vB1, inv, lr, 0f, bc1, bc2);
                adam1D(net.w2, gb.dW2, mW2, vW2, inv, lr, wd, bc1, bc2);
            }

            double[] vm = evaluate(net, valid);
            boolean best = vm[0] < bestNll;
            if (best) {
                bestNll = vm[0];
                bestEpoch = ep;
                net.save(output);
            }
            if (ep <= 5 || ep % 5 == 0 || ep == epochs || best) {
                System.out.printf(Locale.ROOT,
                        "[PolicyTrainer] epoch=%02d/%02d train_nll=%.4f valid_nll=%.4f top1=%.2f%% top3=%.2f%%%s (%.1fs)%n",
                        ep, epochs, trainLoss / train.size, vm[0], vm[1], vm[2], best ? " *BEST*" : "", (System.nanoTime() - t0) * 1e-9);
            }
        }
        System.out.printf(Locale.ROOT, "[PolicyTrainer] DONE best_epoch=%d best_valid_nll=%.4f saved=%s%n", bestEpoch, bestNll, output);
    }

    private static void adam1D(float[] w, float[] g, float[] m, float[] v, float inv, float lr, float wd, float bc1, float bc2) {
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
