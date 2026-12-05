package com.circus.bot.neural;

import java.io.*;
import java.nio.file.*;
import java.util.Arrays;
import java.util.Random;

/**
 * Ultra-fast CPU Neural Action Policy Network ({@code linear + MLP(40 -> H -> 1)}).
 *
 * Total parameters for H=24: 40 + 40*24 + 24 + 24 = 1,048 floats (~4 KB, fits in L1 cache).
 * Scores one candidate action in ~0.2-0.4 microseconds on a single CPU thread.
 * Trained via listwise Softmax Cross-Entropy to distill S-tier search decisions.
 */
public final class RichActionPolicyNet {
    public static final int MAGIC = 0x52415031; // "RAP1"

    public final int d;
    public final int h;

    public final float[] lin;     // [d] direct linear skip connection
    public final float[][] w1;    // [d][h]
    public final float[] b1;      // [h]
    public final float[] w2;      // [h]

    public RichActionPolicyNet(int h, long seed) {
        this(ActionFeatureEncoder.D, h, seed);
    }

    public RichActionPolicyNet(int d, int h, long seed) {
        this.d = d;
        this.h = h;
        this.lin = new float[d];
        this.w1 = new float[d][h];
        this.b1 = new float[h];
        this.w2 = new float[h];
        Random rng = new Random(seed);
        float s1 = (float) Math.sqrt(2.0 / d) * 0.4f;
        float s2 = (float) Math.sqrt(1.0 / h) * 0.4f;
        // Initialize heuristic prior weight gently positive
        if (d > 1) this.lin[1] = 0.5f;
        for (int i = 0; i < d; i++) {
            for (int j = 0; j < h; j++) w1[i][j] = (float) (rng.nextGaussian() * s1);
        }
        for (int j = 0; j < h; j++) w2[j] = (float) (rng.nextGaussian() * s2);
    }

    public int parameterCount() {
        return d + d * h + h + h;
    }

    /** Zero-allocation single-action logit evaluation. */
    public float score(float[] x, float[] hiddenScratch) {
        float y = 0f;
        System.arraycopy(b1, 0, hiddenScratch, 0, h);
        for (int i = 0; i < d; i++) {
            float xi = x[i];
            if (xi == 0f) continue;
            y += xi * lin[i];
            float[] row = w1[i];
            for (int j = 0; j < h; j++) hiddenScratch[j] += xi * row[j];
        }
        for (int j = 0; j < h; j++) {
            float v = hiddenScratch[j];
            if (v > 0f) y += v * w2[j];
        }
        return y;
    }

    /** Gradient buffer for listwise softmax cross-entropy training. */
    public static final class GradBuffer {
        public final float[] dLin;
        public final float[][] dW1;
        public final float[] dB1;
        public final float[] dW2;
        public double lossSum;
        public int count;
        public int top1Correct;
        public int top3Correct;

        public GradBuffer(RichActionPolicyNet net) {
            dLin = new float[net.d];
            dW1 = new float[net.d][net.h];
            dB1 = new float[net.h];
            dW2 = new float[net.h];
        }

        public void zero() {
            Arrays.fill(dLin, 0f);
            for (float[] r : dW1) Arrays.fill(r, 0f);
            Arrays.fill(dB1, 0f);
            Arrays.fill(dW2, 0f);
            lossSum = 0.0;
            count = 0;
            top1Correct = 0;
            top3Correct = 0;
        }

        public void addFrom(GradBuffer o) {
            for (int i = 0; i < dLin.length; i++) dLin[i] += o.dLin[i];
            for (int i = 0; i < dW1.length; i++) {
                float[] a = dW1[i], b = o.dW1[i];
                for (int j = 0; j < a.length; j++) a[j] += b[j];
            }
            for (int j = 0; j < dB1.length; j++) dB1[j] += o.dB1[j];
            for (int j = 0; j < dW2.length; j++) dW2[j] += o.dW2[j];
            lossSum += o.lossSum;
            count += o.count;
            top1Correct += o.top1Correct;
            top3Correct += o.top3Correct;
        }
    }

    /**
     * Forward + backward on a single decision state with {@code numActions} candidate rows.
     * {@code feats} has shape {@code [numActions * d]} starting at {@code offset}.
     * {@code chosenIdx} is the teacher-selected action index in {@code [0, numActions)}.
     */
    public void accumulateDecision(
            float[] feats, int offset, int numActions, int chosenIdx,
            float[] logitsBuf, float[][] hBuf, GradBuffer gb, boolean computeGrad
    ) {
        if (numActions <= 1 || chosenIdx < 0 || chosenIdx >= numActions) return;
        float maxLogit = Float.NEGATIVE_INFINITY;
        for (int a = 0; a < numActions; a++) {
            int base = offset + a * d;
            float[] hid = hBuf[a];
            System.arraycopy(b1, 0, hid, 0, h);
            float y = 0f;
            for (int i = 0; i < d; i++) {
                float xi = feats[base + i];
                if (xi == 0f) continue;
                y += xi * lin[i];
                float[] row = w1[i];
                for (int j = 0; j < h; j++) hid[j] += xi * row[j];
            }
            for (int j = 0; j < h; j++) {
                float v = hid[j];
                if (v > 0f) {
                    y += v * w2[j];
                } else {
                    hid[j] = 0f;
                }
            }
            logitsBuf[a] = y;
            if (y > maxLogit) maxLogit = y;
        }

        // Softmax & rank accuracy
        double sumExp = 0.0;
        int betterCount = 0;
        float chosenLogit = logitsBuf[chosenIdx];
        for (int a = 0; a < numActions; a++) {
            if (logitsBuf[a] > chosenLogit) betterCount++;
            sumExp += Math.exp(logitsBuf[a] - maxLogit);
        }
        double logZ = maxLogit + Math.log(sumExp);
        gb.lossSum += (logZ - chosenLogit);
        gb.count++;
        if (betterCount == 0) gb.top1Correct++;
        if (betterCount < 3) gb.top3Correct++;

        if (!computeGrad) return;

        for (int a = 0; a < numActions; a++) {
            float p = (float) Math.exp(logitsBuf[a] - logZ);
            float dLogit = p - (a == chosenIdx ? 1f : 0f);
            int base = offset + a * d;
            float[] hid = hBuf[a];
            for (int i = 0; i < d; i++) {
                float xi = feats[base + i];
                if (xi != 0f) gb.dLin[i] += dLogit * xi;
            }
            for (int j = 0; j < h; j++) {
                float act = hid[j];
                if (act <= 0f) continue;
                gb.dW2[j] += dLogit * act;
                float dh = dLogit * w2[j];
                gb.dB1[j] += dh;
                for (int i = 0; i < d; i++) {
                    float xi = feats[base + i];
                    if (xi != 0f) gb.dW1[i][j] += xi * dh;
                }
            }
        }
    }

    public void save(Path file) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, "rap-", ".tmp");
        try {
            try (var os = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                os.writeInt(MAGIC);
                os.writeInt(d);
                os.writeInt(h);
                for (float f : lin) os.writeFloat(f);
                for (float[] row : w1) for (float f : row) os.writeFloat(f);
                for (float f : b1) os.writeFloat(f);
                for (float f : w2) os.writeFloat(f);
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public static RichActionPolicyNet load(Path file) throws IOException {
        try (var is = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            int magic = is.readInt();
            if (magic != MAGIC) throw new IOException("Invalid RichActionPolicyNet magic: " + Integer.toHexString(magic));
            int d = is.readInt();
            int h = is.readInt();
            if (d != ActionFeatureEncoder.D || h < 1 || h > 256) {
                throw new IOException("Incompatible policy dimensions: d=" + d + " h=" + h);
            }
            RichActionPolicyNet net = new RichActionPolicyNet(d, h, 0L);
            for (int i = 0; i < d; i++) net.lin[i] = readFinite(is);
            for (int i = 0; i < d; i++) for (int j = 0; j < h; j++) net.w1[i][j] = readFinite(is);
            for (int j = 0; j < h; j++) net.b1[j] = readFinite(is);
            for (int j = 0; j < h; j++) net.w2[j] = readFinite(is);
            if (is.read() != -1) throw new IOException("Unexpected trailing bytes in " + file);
            return net;
        }
    }

    private static float readFinite(DataInputStream is) throws IOException {
        float f = is.readFloat();
        if (!Float.isFinite(f)) throw new IOException("Non-finite policy weight");
        return f;
    }
}
