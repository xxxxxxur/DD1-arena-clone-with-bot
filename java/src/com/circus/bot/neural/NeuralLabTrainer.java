package com.circus.bot.neural;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Pure-Java 26 multi-threaded CPU trainer for {@link RichDeepSetsNet}.
 * Zero GPU and zero Python dependency.
 *
 * Features:
 * - Parallel mini-batch AdamW with decoupled weight decay, gradient clipping, and cosine LR schedule.
 * - Configurable outcome + teacher probability blending and optional TD(lambda) trajectory smoothing.
 * - Evaluates held-out validation set on pure game outcomes (BCE log-loss, Brier score, win-prediction accuracy).
 * - Atomic best-checkpoint saving.
 */
public final class NeuralLabTrainer {
    static final int F = RichPositionEncoder.FLAT_SIZE;

    static final class Dataset {
        final float[] features;      // [n * F]
        final float[] targets;       // [n] blended / TD-smoothed training targets
        final float[] outcomes;      // [n] raw game outcomes (0, 0.5, 1) for pure validation metrics
        final int size;
        final int games;

        Dataset(float[] features, float[] targets, float[] outcomes, int size, int games) {
            this.features = features;
            this.targets = targets;
            this.outcomes = outcomes;
            this.size = size;
            this.games = games;
        }
    }

    static Dataset loadDataset(List<Path> dirs, float teacherBlend, double tdLambda) throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path dir : dirs) {
            if (!Files.isDirectory(dir)) throw new IOException("Not a directory: " + dir);
            try (var stream = Files.list(dir)) {
                stream.filter(p -> p.getFileName().toString().endsWith(".rdat"))
                        .sorted()
                        .forEach(files::add);
            }
        }
        int totalPos = 0;
        for (Path p : files) {
            long sz = Files.size(p);
            if (sz % NeuralDataCollector.RECORD_BYTES != 0) {
                throw new IOException("Corrupt shard " + p + " (bytes=" + sz + ")");
            }
            totalPos += (int) (sz / NeuralDataCollector.RECORD_BYTES);
        }
        if (totalPos == 0) throw new IOException("No samples found in " + dirs);

        float[] features = new float[totalPos * F];
        float[] targets = new float[totalPos];
        float[] outcomes = new float[totalPos];

        int cursor = 0;
        for (Path p : files) {
            byte[] raw = Files.readAllBytes(p);
            ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN);
            int n = raw.length / NeuralDataCollector.RECORD_BYTES;
            if (n == 0) continue;

            float[] gOut = new float[n];
            float[] gTeacher = new float[n];
            for (int i = 0; i < n; i++) {
                gOut[i] = bb.getFloat();
                gTeacher[i] = Math.max(0.01f, Math.min(0.99f, bb.getFloat()));
                int dst = (cursor + i) * F;
                for (int k = 0; k < F; k++) {
                    features[dst + k] = bb.getFloat();
                }
            }

            if (tdLambda > 0.0) {
                double future = gOut[n - 1];
                for (int i = n - 1; i >= 0; i--) {
                    double target = (1.0 - teacherBlend) * gOut[i] + teacherBlend * future;
                    targets[cursor + i] = (float) Math.max(0.0, Math.min(1.0, target));
                    outcomes[cursor + i] = gOut[i];
                    future = (1.0 - tdLambda) * gTeacher[i] + tdLambda * future;
                }
            } else {
                for (int i = 0; i < n; i++) {
                    targets[cursor + i] = (1f - teacherBlend) * gOut[i] + teacherBlend * gTeacher[i];
                    outcomes[cursor + i] = gOut[i];
                }
            }
            cursor += n;
        }
        return new Dataset(features, targets, outcomes, totalPos, files.size());
    }

    record Metrics(double bceOutcome, double bceTarget, double brier, double acc) {}

    static Metrics evaluate(RichDeepSetsNet net, Dataset ds, int workers, ExecutorService pool) throws Exception {
        int n = ds.size;
        int chunks = Math.min(workers, Math.max(1, n / 512));
        List<Future<double[]>> futs = new ArrayList<>(chunks);
        for (int c = 0; c < chunks; c++) {
            final int start = (int) ((long) c * n / chunks);
            final int end = (int) ((long) (c + 1) * n / chunks);
            futs.add(pool.submit(() -> {
                RichDeepSetsNet.GradBuffer gb = new RichDeepSetsNet.GradBuffer(net);
                double bceOut = 0, bceTgt = 0, brier = 0, correct = 0, decisive = 0;
                for (int i = start; i < end; i++) {
                    float z = net.forwardFlat(ds.features, i * F, gb);
                    double log1p = z > 0 ? z + Math.log1p(Math.exp(-z)) : Math.log1p(Math.exp(z));
                    float yOut = ds.outcomes[i];
                    float yTgt = ds.targets[i];
                    bceOut += log1p - yOut * z;
                    bceTgt += log1p - yTgt * z;
                    double p = 1.0 / (1.0 + Math.exp(-Math.max(-40.0, Math.min(40.0, z))));
                    double diff = p - yOut;
                    brier += diff * diff;
                    if (yOut != 0.5f) {
                        decisive++;
                        if ((z > 0 && yOut > 0.5f) || (z < 0 && yOut < 0.5f)) correct++;
                    }
                }
                return new double[]{bceOut, bceTgt, brier, correct, decisive};
            }));
        }
        double bceOut = 0, bceTgt = 0, brier = 0, correct = 0, decisive = 0;
        for (var f : futs) {
            double[] r = f.get();
            bceOut += r[0];
            bceTgt += r[1];
            brier += r[2];
            correct += r[3];
            decisive += r[4];
        }
        return new Metrics(bceOut / n, bceTgt / n, brier / n, decisive > 0 ? correct / decisive : 0.0);
    }

    static final class AdamState {
        final float[][] mEnc, vEnc, mHead, vHead;
        final float[] mEncB, vEncB, mHeadB, vHeadB, mOut, vOut;
        int step = 0;

        AdamState(RichDeepSetsNet net) {
            mEnc = new float[net.d][net.h1];
            vEnc = new float[net.d][net.h1];
            mEncB = new float[net.h1];
            vEncB = new float[net.h1];
            mHead = new float[net.headIn][net.h2];
            vHead = new float[net.headIn][net.h2];
            mHeadB = new float[net.h2];
            vHeadB = new float[net.h2];
            mOut = new float[net.h2];
            vOut = new float[net.h2];
        }

        void apply(RichDeepSetsNet net, RichDeepSetsNet.GradBuffer g, float lr, float wd, float clipNorm) {
            step++;
            float invN = 1f / Math.max(1, g.count);
            double normSq = 0.0;
            normSq += sqNorm2D(g.dEnc, invN) + sqNorm1D(g.dEncBias, invN);
            normSq += sqNorm2D(g.dHead, invN) + sqNorm1D(g.dHeadBias, invN);
            normSq += sqNorm1D(g.dOut, invN);
            double norm = Math.sqrt(normSq);
            float scale = (float) (invN * Math.min(1.0, clipNorm / Math.max(norm, 1e-9)));

            float b1 = 0.9f, b2 = 0.999f;
            float bc1 = (float) (1.0 - Math.pow(b1, step));
            float bc2 = (float) (1.0 - Math.pow(b2, step));

            update2D(net.enc, g.dEnc, mEnc, vEnc, scale, lr, wd, b1, b2, bc1, bc2);
            update1D(net.encBias, g.dEncBias, mEncB, vEncB, scale, lr, 0f, b1, b2, bc1, bc2);
            update2D(net.head, g.dHead, mHead, vHead, scale, lr, wd, b1, b2, bc1, bc2);
            update1D(net.headBias, g.dHeadBias, mHeadB, vHeadB, scale, lr, 0f, b1, b2, bc1, bc2);
            update1D(net.out, g.dOut, mOut, vOut, scale, lr, wd, b1, b2, bc1, bc2);
        }

        private static double sqNorm2D(float[][] a, float invN) {
            double s = 0;
            for (float[] row : a) for (float v : row) { double d = v * invN; s += d * d; }
            return s;
        }

        private static double sqNorm1D(float[] a, float invN) {
            double s = 0;
            for (float v : a) { double d = v * invN; s += d * d; }
            return s;
        }

        private static void update2D(
                float[][] w, float[][] g, float[][] m, float[][] v,
                float scale, float lr, float wd, float b1, float b2, float bc1, float bc2
        ) {
            for (int i = 0; i < w.length; i++) {
                update1D(w[i], g[i], m[i], v[i], scale, lr, wd, b1, b2, bc1, bc2);
            }
        }

        private static void update1D(
                float[] w, float[] g, float[] m, float[] v,
                float scale, float lr, float wd, float b1, float b2, float bc1, float bc2
        ) {
            for (int j = 0; j < w.length; j++) {
                float gj = g[j] * scale;
                float mj = b1 * m[j] + (1f - b1) * gj;
                float vj = b2 * v[j] + (1f - b2) * gj * gj;
                m[j] = mj;
                v[j] = vj;
                float mHat = mj / bc1;
                float vHat = vj / bc2;
                w[j] -= lr * (mHat / ((float) Math.sqrt(vHat) + 1e-8f) + wd * w[j]);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        List<Path> trainDirs = new ArrayList<>();
        List<Path> validDirs = new ArrayList<>();
        Path output = null;
        Path initPath = null;
        int h1 = 32, h2 = 32;
        int epochs = 24;
        int batchSize = 256;
        float baseLr = 0.002f;
        float wd = 0.0004f;
        float teacherBlend = 0.35f;
        double tdLambda = 0.85;
        float labelSmooth = 0.0f;
        float logitReg = 0.0f;
        int workers = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() / 2));
        long seed = 912817L;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--train" -> {
                    for (String p : args[++i].split(",")) if (!p.isBlank()) trainDirs.add(Path.of(p.trim()));
                }
                case "--valid" -> {
                    for (String p : args[++i].split(",")) if (!p.isBlank()) validDirs.add(Path.of(p.trim()));
                }
                case "--output" -> output = Path.of(args[++i]);
                case "--init" -> initPath = Path.of(args[++i]);
                case "--h1" -> h1 = Integer.parseInt(args[++i]);
                case "--h2" -> h2 = Integer.parseInt(args[++i]);
                case "--epochs" -> epochs = Integer.parseInt(args[++i]);
                case "--batch" -> batchSize = Integer.parseInt(args[++i]);
                case "--lr" -> baseLr = Float.parseFloat(args[++i]);
                case "--wd" -> wd = Float.parseFloat(args[++i]);
                case "--teacher-blend" -> teacherBlend = Float.parseFloat(args[++i]);
                case "--td-lambda" -> tdLambda = Double.parseDouble(args[++i]);
                case "--label-smooth" -> labelSmooth = Float.parseFloat(args[++i]);
                case "--logit-reg" -> logitReg = Float.parseFloat(args[++i]);
                case "--workers" -> workers = Math.max(1, Integer.parseInt(args[++i]));
                case "--seed" -> seed = Long.parseLong(args[++i]);
                default -> throw new IllegalArgumentException("Unknown arg: " + args[i]);
            }
        }
        if (trainDirs.isEmpty() || validDirs.isEmpty() || output == null) {
            throw new IllegalArgumentException("--train, --valid, and --output are required");
        }

        Dataset train = loadDataset(trainDirs, teacherBlend, tdLambda);
        if (labelSmooth > 0f) {
            for (int i = 0; i < train.size; i++) {
                train.targets[i] = train.targets[i] * (1f - 2f * labelSmooth) + labelSmooth;
            }
        }
        Dataset valid = loadDataset(validDirs, 0.0f, 0.0);

        RichDeepSetsNet net = (initPath != null && Files.exists(initPath))
                ? RichDeepSetsNet.load(initPath)
                : new RichDeepSetsNet(h1, h2, seed);

        final float fLogitReg = logitReg;
        System.out.printf(Locale.ROOT,
                "[Trainer] D=%d G=%d H1=%d H2=%d params=%d | train=%d pos (%d games) valid=%d pos (%d games) | blend=%.2f td=%.2f smooth=%.3f logitReg=%.4f workers=%d%n",
                net.d, net.g, net.h1, net.h2, net.parameterCount(),
                train.size, train.games, valid.size, valid.games, teacherBlend, tdLambda, labelSmooth, logitReg, workers);

        AdamState adam = new AdamState(net);
        int[] order = new int[train.size];
        for (int i = 0; i < train.size; i++) order[i] = i;
        Random rng = new Random(seed);

        ExecutorService pool = Executors.newFixedThreadPool(workers);
        try {
            RichDeepSetsNet.GradBuffer[] threadGbs = new RichDeepSetsNet.GradBuffer[workers];
            for (int w = 0; w < workers; w++) threadGbs[w] = new RichDeepSetsNet.GradBuffer(net);
            RichDeepSetsNet.GradBuffer merged = new RichDeepSetsNet.GradBuffer(net);

            Metrics initM = evaluate(net, valid, workers, pool);
            System.out.printf(Locale.ROOT,
                    "[Trainer] epoch=0 (init) valid_bce=%.5f valid_brier=%.5f valid_acc=%.2f%%%n",
                    initM.bceOutcome, initM.brier, initM.acc * 100.0);

            double bestValid = Double.POSITIVE_INFINITY;
            int bestEpoch = 0;
            long t0 = System.nanoTime();

            for (int epoch = 1; epoch <= epochs; epoch++) {
                // Fisher-Yates shuffle
                for (int i = train.size - 1; i > 0; i--) {
                    int j = rng.nextInt(i + 1);
                    int tmp = order[i];
                    order[i] = order[j];
                    order[j] = tmp;
                }

                // Cosine LR schedule with slight warmup on epoch 1
                double progress = (double) (epoch - 1) / Math.max(1, epochs - 1);
                float lr = (float) (baseLr * (0.1 + 0.9 * 0.5 * (1.0 + Math.cos(Math.PI * progress))));

                double trainLossSum = 0.0;
                for (int start = 0; start < train.size; start += batchSize) {
                    int end = Math.min(train.size, start + batchSize);
                    int bLen = end - start;
                    if (workers == 1 || bLen < 64) {
                        merged.zero();
                        for (int idx = start; idx < end; idx++) {
                            int s = order[idx];
                            net.accumulateSample(train.features, s * F, train.targets[s], 1f, fLogitReg, merged);
                        }
                    } else {
                        int activeW = Math.min(workers, bLen / 32);
                        CountDownLatch latch = new CountDownLatch(activeW);
                        for (int w = 0; w < activeW; w++) {
                            final int wid = w;
                            final int wStart = start + (bLen * w) / activeW;
                            final int wEnd = start + (bLen * (w + 1)) / activeW;
                            pool.execute(() -> {
                                try {
                                    RichDeepSetsNet.GradBuffer gb = threadGbs[wid];
                                    gb.zero();
                                    for (int idx = wStart; idx < wEnd; idx++) {
                                        int s = order[idx];
                                        net.accumulateSample(train.features, s * F, train.targets[s], 1f, fLogitReg, gb);
                                    }
                                } finally {
                                    latch.countDown();
                                }
                            });
                        }
                        latch.await();
                        merged.zero();
                        for (int w = 0; w < activeW; w++) merged.addFrom(threadGbs[w]);
                    }
                    trainLossSum += merged.lossSum;
                    adam.apply(net, merged, lr, wd, 2.0f);
                }

                Metrics vm = evaluate(net, valid, workers, pool);
                boolean improved = vm.bceOutcome < bestValid;
                if (improved) {
                    bestValid = vm.bceOutcome;
                    bestEpoch = epoch;
                    net.save(output);
                }
                if (epoch <= 5 || epoch % 3 == 0 || epoch == epochs || improved) {
                    System.out.printf(Locale.ROOT,
                            "[Trainer] epoch=%02d/%02d lr=%.5f train_loss=%.5f valid_bce=%.5f valid_brier=%.5f valid_acc=%.2f%%%s (%.1fs)%n",
                            epoch, epochs, lr, trainLossSum / train.size,
                            vm.bceOutcome, vm.brier, vm.acc * 100.0,
                            improved ? " *BEST*" : "",
                            (System.nanoTime() - t0) * 1e-9);
                }
            }
            System.out.printf(Locale.ROOT,
                    "[Trainer] DONE best_epoch=%d best_valid_bce=%.5f saved=%s%n",
                    bestEpoch, bestValid, output);
        } finally {
            pool.shutdown();
        }
    }
}
