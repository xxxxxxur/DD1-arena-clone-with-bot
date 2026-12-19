package com.circus.bot.neural;

import com.circus.engine.ArenaEngine;

import java.io.*;
import java.nio.file.*;
import java.util.Arrays;
import java.util.Random;

/**
 * Pure-Java CPU DeepSets Residual Network for Butcher's Circus.
 *
 * Architecture:
 * - Shared unit encoder: D (76) -> H1 (default 32, ReLU), masked by alive bit x[0]
 * - Antisymmetric pooling: [mySum - oppSum (H1), myMax (H1), oppMax (H1), globalView (G=18)]
 * - Head MLP: (3*H1 + G) -> H2 (default 32, ReLU) -> 1
 * - Structurally exact antisymmetry:
 *     logit(team0) = baseResidual + 0.5 * (head(view0) - head(view1))
 *
 * Total weights (~6.2K floats for H1=32, H2=32) fit inside CPU L1 cache.
 * Inference uses zero heap allocations and slot-level row change caching.
 */
public final class RichDeepSetsNet {
    public static final int MAGIC = 0x52445332; // "RDS2" (94-dim unit + 18-dim global)

    public final int d;
    public final int g;
    public final int h1;
    public final int h2;
    public final int headIn;

    public final float[][] enc;     // [d][h1]
    public final float[] encBias;   // [h1]
    public final float[][] head;    // [headIn][h2]
    public final float[] headBias;  // [h2]
    public final float[] out;       // [h2]

    public RichDeepSetsNet(int h1, int h2, long seed) {
        this(RichPositionEncoder.D, RichPositionEncoder.G, h1, h2, seed);
    }

    public RichDeepSetsNet(int d, int g, int h1, int h2, long seed) {
        this.d = d;
        this.g = g;
        this.h1 = h1;
        this.h2 = h2;
        this.headIn = 3 * h1 + g;
        this.enc = new float[d][h1];
        this.encBias = new float[h1];
        this.head = new float[headIn][h2];
        this.headBias = new float[h2];
        this.out = new float[h2];

        Random rng = new Random(seed);
        float sEnc = (float) Math.sqrt(2.0 / d) * 0.5f;
        float sHead = (float) Math.sqrt(2.0 / headIn) * 0.5f;
        float sOut = (float) Math.sqrt(1.0 / h2) * 0.5f;
        for (int i = 0; i < d; i++) {
            for (int j = 0; j < h1; j++) enc[i][j] = (float) (rng.nextGaussian() * sEnc);
        }
        for (int i = 0; i < headIn; i++) {
            for (int j = 0; j < h2; j++) head[i][j] = (float) (rng.nextGaussian() * sHead);
        }
        for (int j = 0; j < h2; j++) out[j] = (float) (rng.nextGaussian() * sOut);
    }

    public RichDeepSetsNet copy() {
        RichDeepSetsNet c = new RichDeepSetsNet(d, g, h1, h2, 0L);
        for (int i = 0; i < d; i++) System.arraycopy(enc[i], 0, c.enc[i], 0, h1);
        System.arraycopy(encBias, 0, c.encBias, 0, h1);
        for (int i = 0; i < headIn; i++) System.arraycopy(head[i], 0, c.head[i], 0, h2);
        System.arraycopy(headBias, 0, c.headBias, 0, h2);
        System.arraycopy(out, 0, c.out, 0, h2);
        return c;
    }

    public int parameterCount() {
        return d * h1 + h1 + headIn * h2 + h2 + h2;
    }

    /** Per-thread zero-allocation inference context with incremental slot caching and flat contiguous weights. */
    public final class Evaluator {
        public final RichPositionEncoder encoder = new RichPositionEncoder();
        private final float[] encFlat;
        private final float[] headFlat;
        private final float[][] lastRows = new float[8][d];
        private final float[][] embeddings = new float[8][h1];
        private final float[][] sum = new float[2][h1];
        private final float[][] max = new float[2][h1];
        private final float[] hidden1 = new float[h1];
        private final float[] hidden2 = new float[h2];
        private final float[] headInput = new float[headIn];

        public Evaluator() {
            this.encFlat = new float[d * h1];
            for (int i = 0; i < d; i++) System.arraycopy(enc[i], 0, encFlat, i * h1, h1);
            this.headFlat = new float[headIn * h2];
            for (int i = 0; i < headIn; i++) System.arraycopy(head[i], 0, headFlat, i * h2, h2);
            for (int i = 0; i < 8; i++) Arrays.fill(lastRows[i], Float.NaN);
        }

        /** Returns team-0 win-odds logit (positive favors team 0, negative favors team 1). */
        public float evaluateTeam0Logit(ArenaEngine engine) {
            encoder.encode(engine);
            return evaluateEncodedTeam0Logit(encoder.row, encoder.global);
        }

        /** Returns win-odds logit from the given viewer team's perspective. */
        public float evaluateLogit(ArenaEngine engine, int team) {
            float z = evaluateTeam0Logit(engine);
            return team == 0 ? z : -z;
        }

        /** Evaluate already-encoded rows + global (with incremental slot caching). */
        public float evaluateEncodedTeam0Logit(float[][] rows, float[] global) {
            float base = 0f;
            final int h = h1;
            for (int side = 0; side < 2; side++) {
                float[] sideSum = sum[side];
                float[] sideMax = max[side];
                Arrays.fill(sideSum, 0f);
                Arrays.fill(sideMax, 0f);
                float sideSign = side == 0 ? 1f : -1f;
                for (int rank = 0; rank < 4; rank++) {
                    int slot = 4 * side + rank;
                    float[] x = rows[slot];
                    if (x[0] == 0f) continue;
                    // Alignment-safe minimal anchor: alive + projected HP - projected stress
                    base += sideSign * (0.90f + 0.75f * x[7] - 0.50f * x[12]);
                    float[] emb = embeddings[slot];
                    if (!Arrays.equals(x, lastRows[slot])) {
                        denseFlat(x, encFlat, encBias, hidden1, h);
                        for (int j = 0; j < h; j++) {
                            float v = hidden1[j];
                            emb[j] = v > 0f ? v : 0f;
                        }
                        System.arraycopy(x, 0, lastRows[slot], 0, d);
                    }
                    for (int j = 0; j < h; j++) {
                        float v = emb[j];
                        sideSum[j] += v;
                        if (v > sideMax[j]) sideMax[j] = v;
                    }
                }
            }
            return base + 0.5f * (evalHead(0, global) - evalHead(1, global));
        }

        private float evalHead(int side, float[] global) {
            int opp = 1 - side;
            float[] mySum = sum[side];
            float[] oppSum = sum[opp];
            float[] myMax = max[side];
            float[] oppMax = max[opp];
            for (int j = 0; j < h1; j++) {
                headInput[j] = mySum[j] - oppSum[j];
                headInput[j + h1] = myMax[j];
                headInput[j + 2 * h1] = oppMax[j];
            }
            RichPositionEncoder.fillGlobalView(global, side, headInput, 3 * h1);
            denseFlat(headInput, headFlat, headBias, hidden2, h2);
            float res = 0f;
            for (int j = 0; j < h2; j++) {
                float v = hidden2[j];
                if (v > 0f) res += v * out[j];
            }
            return res;
        }
    }

    public Evaluator newEvaluator() {
        return new Evaluator();
    }

    static void denseFlat(float[] x, float[] wFlat, float[] b, float[] out, int cols) {
        System.arraycopy(b, 0, out, 0, cols);
        for (int i = 0, len = x.length; i < len; i++) {
            float val = x[i];
            if (val == 0f) continue;
            int off = i * cols;
            for (int j = 0; j < cols; j++) {
                out[j] += val * wFlat[off + j];
            }
        }
    }

    static void dense(float[] x, float[][] w, float[] b, float[] out, int cols) {
        System.arraycopy(b, 0, out, 0, cols);
        for (int i = 0, len = x.length; i < len; i++) {
            float val = x[i];
            if (val == 0f) continue;
            float[] wi = w[i];
            for (int j = 0; j < cols; j++) {
                out[j] += val * wi[j];
            }
        }
    }

    /** Per-thread gradient accumulator for pure-Java multi-threaded mini-batch backprop. */
    public static final class GradBuffer {
        public final float[][] dEnc;
        public final float[] dEncBias;
        public final float[][] dHead;
        public final float[] dHeadBias;
        public final float[] dOut;
        public double lossSum;
        public int count;

        // Reusable forward/backward scratch buffers (zero GC in inner loop)
        final float[][] uRows;
        final float[] gBuf;
        final float[][] hEmb;
        final float[][] sum;
        final float[][] max;
        final int[][] maxCount;
        final float[][] headIn;
        final float[][] h2Act;
        final float[] dHeadIn0;
        final float[] dHeadIn1;
        final float[] dSum0;
        final float[] dMax0;
        final float[] dMax1;
        final float[] dEmb;

        public GradBuffer(RichDeepSetsNet net) {
            dEnc = new float[net.d][net.h1];
            dEncBias = new float[net.h1];
            dHead = new float[net.headIn][net.h2];
            dHeadBias = new float[net.h2];
            dOut = new float[net.h2];

            uRows = new float[8][net.d];
            gBuf = new float[net.g];
            hEmb = new float[8][net.h1];
            sum = new float[2][net.h1];
            max = new float[2][net.h1];
            maxCount = new int[2][net.h1];
            headIn = new float[2][net.headIn];
            h2Act = new float[2][net.h2];
            dHeadIn0 = new float[net.headIn];
            dHeadIn1 = new float[net.headIn];
            dSum0 = new float[net.h1];
            dMax0 = new float[net.h1];
            dMax1 = new float[net.h1];
            dEmb = new float[net.h1];
        }

        public void zero() {
            for (float[] row : dEnc) Arrays.fill(row, 0f);
            Arrays.fill(dEncBias, 0f);
            for (float[] row : dHead) Arrays.fill(row, 0f);
            Arrays.fill(dHeadBias, 0f);
            Arrays.fill(dOut, 0f);
            lossSum = 0.0;
            count = 0;
        }

        public void addFrom(GradBuffer other) {
            for (int i = 0; i < dEnc.length; i++) {
                float[] a = dEnc[i], b = other.dEnc[i];
                for (int j = 0; j < a.length; j++) a[j] += b[j];
            }
            for (int j = 0; j < dEncBias.length; j++) dEncBias[j] += other.dEncBias[j];
            for (int i = 0; i < dHead.length; i++) {
                float[] a = dHead[i], b = other.dHead[i];
                for (int j = 0; j < a.length; j++) a[j] += b[j];
            }
            for (int j = 0; j < dHeadBias.length; j++) dHeadBias[j] += other.dHeadBias[j];
            for (int j = 0; j < dOut.length; j++) dOut[j] += other.dOut[j];
            lossSum += other.lossSum;
            count += other.count;
        }
    }

    /** Forward + backward on a single flat sample, accumulating gradients into {@code gb}. */
    public float accumulateSample(float[] flatFeatures, int offset, float target, float sampleWeight, GradBuffer gb) {
        return accumulateSample(flatFeatures, offset, target, sampleWeight, 0f, gb);
    }

    /** Forward + backward with optional L2 logit regularization to keep search logits calibrated and non-saturating. */
    public float accumulateSample(float[] flatFeatures, int offset, float target, float sampleWeight, float logitReg, GradBuffer gb) {
        // Unpack flat features
        int p = offset;
        for (int s = 0; s < 8; s++) {
            System.arraycopy(flatFeatures, p, gb.uRows[s], 0, d);
            p += d;
        }
        System.arraycopy(flatFeatures, p, gb.gBuf, 0, g);

        float base = 0f;
        for (int side = 0; side < 2; side++) {
            Arrays.fill(gb.sum[side], 0f);
            Arrays.fill(gb.max[side], 0f);
            Arrays.fill(gb.maxCount[side], 0);
            float sideSign = side == 0 ? 1f : -1f;
            for (int r = 0; r < 4; r++) {
                int slot = 4 * side + r;
                float[] x = gb.uRows[slot];
                float[] emb = gb.hEmb[slot];
                if (x[0] == 0f) {
                    Arrays.fill(emb, 0f);
                    continue;
                }
                base += sideSign * (0.90f + 0.75f * x[7] - 0.50f * x[12]);
                dense(x, enc, encBias, emb, h1);
                for (int j = 0; j < h1; j++) {
                    float v = emb[j];
                    if (v < 0f) v = 0f;
                    emb[j] = v;
                    gb.sum[side][j] += v;
                    if (v > gb.max[side][j]) gb.max[side][j] = v;
                }
            }
            // Count ties for max pooling gradient distribution
            for (int r = 0; r < 4; r++) {
                int slot = 4 * side + r;
                if (gb.uRows[slot][0] == 0f) continue;
                float[] emb = gb.hEmb[slot];
                for (int j = 0; j < h1; j++) {
                    if (emb[j] == gb.max[side][j]) gb.maxCount[side][j]++;
                }
            }
        }

        // Build both views and run head MLP
        float y0 = forwardHeadTrain(0, gb);
        float y1 = forwardHeadTrain(1, gb);
        float logit = base + 0.5f * (y0 - y1);

        // Numerically stable BCE loss & gradient w.r.t. logit
        double clamped = Math.max(-40.0, Math.min(40.0, logit));
        double prob = 1.0 / (1.0 + Math.exp(-clamped));
        double bce = (logit > 0 ? logit + Math.log1p(Math.exp(-logit)) : Math.log1p(Math.exp(logit))) - target * logit;
        gb.lossSum += bce * sampleWeight;
        gb.count++;

        float dLogit = (float) ((prob - target) * sampleWeight) + 2f * logitReg * logit * sampleWeight;
        float dy0 = 0.5f * dLogit;
        float dy1 = -0.5f * dLogit;

        // Backprop through head (both views)
        Arrays.fill(gb.dHeadIn0, 0f);
        Arrays.fill(gb.dHeadIn1, 0f);
        backpropHead(0, dy0, gb, gb.dHeadIn0);
        backpropHead(1, dy1, gb, gb.dHeadIn1);

        // Combine gradients into dSum0, dMax0, dMax1
        for (int j = 0; j < h1; j++) {
            gb.dSum0[j] = gb.dHeadIn0[j] - gb.dHeadIn1[j];
            gb.dMax0[j] = gb.dHeadIn0[h1 + j] + gb.dHeadIn1[2 * h1 + j];
            gb.dMax1[j] = gb.dHeadIn0[2 * h1 + j] + gb.dHeadIn1[h1 + j];
        }

        // Backprop through unit encoder
        for (int side = 0; side < 2; side++) {
            float sumSign = side == 0 ? 1f : -1f;
            float[] dMaxSide = side == 0 ? gb.dMax0 : gb.dMax1;
            for (int r = 0; r < 4; r++) {
                int slot = 4 * side + r;
                float[] x = gb.uRows[slot];
                if (x[0] == 0f) continue;
                float[] emb = gb.hEmb[slot];
                boolean anyGrad = false;
                for (int j = 0; j < h1; j++) {
                    if (emb[j] <= 0f) {
                        gb.dEmb[j] = 0f;
                        continue;
                    }
                    float gVal = sumSign * gb.dSum0[j];
                    if (emb[j] == gb.max[side][j] && gb.maxCount[side][j] > 0) {
                        gVal += dMaxSide[j] / gb.maxCount[side][j];
                    }
                    gb.dEmb[j] = gVal;
                    if (gVal != 0f) {
                        gb.dEncBias[j] += gVal;
                        anyGrad = true;
                    }
                }
                if (!anyGrad) continue;
                for (int i = 0; i < d; i++) {
                    float xi = x[i];
                    if (xi == 0f) continue;
                    float[] dRow = gb.dEnc[i];
                    for (int j = 0; j < h1; j++) {
                        dRow[j] += xi * gb.dEmb[j];
                    }
                }
            }
        }
        return logit;
    }

    private float forwardHeadTrain(int side, GradBuffer gb) {
        int opp = 1 - side;
        float[] in = gb.headIn[side];
        for (int j = 0; j < h1; j++) {
            in[j] = gb.sum[side][j] - gb.sum[opp][j];
            in[h1 + j] = gb.max[side][j];
            in[2 * h1 + j] = gb.max[opp][j];
        }
        RichPositionEncoder.fillGlobalView(gb.gBuf, side, in, 3 * h1);
        float[] h2a = gb.h2Act[side];
        dense(in, head, headBias, h2a, h2);
        float y = 0f;
        for (int j = 0; j < h2; j++) {
            float v = h2a[j];
            if (v > 0f) {
                y += v * out[j];
            } else {
                h2a[j] = 0f;
            }
        }
        return y;
    }

    private void backpropHead(int side, float dy, GradBuffer gb, float[] dIn) {
        float[] in = gb.headIn[side];
        float[] h2a = gb.h2Act[side];
        for (int j = 0; j < h2; j++) {
            float act = h2a[j];
            if (act <= 0f) continue;
            gb.dOut[j] += dy * act;
            float dh = dy * out[j];
            gb.dHeadBias[j] += dh;
            for (int i = 0; i < headIn; i++) {
                float xi = in[i];
                if (xi != 0f) gb.dHead[i][j] += xi * dh;
                dIn[i] += dh * head[i][j];
            }
        }
    }

    /** Forward-only logit for fast validation evaluation. */
    public float forwardFlat(float[] flatFeatures, int offset, GradBuffer gb) {
        int p = offset;
        for (int s = 0; s < 8; s++) {
            System.arraycopy(flatFeatures, p, gb.uRows[s], 0, d);
            p += d;
        }
        System.arraycopy(flatFeatures, p, gb.gBuf, 0, g);

        float base = 0f;
        for (int side = 0; side < 2; side++) {
            Arrays.fill(gb.sum[side], 0f);
            Arrays.fill(gb.max[side], 0f);
            float sideSign = side == 0 ? 1f : -1f;
            for (int r = 0; r < 4; r++) {
                int slot = 4 * side + r;
                float[] x = gb.uRows[slot];
                if (x[0] == 0f) continue;
                base += sideSign * (0.90f + 0.75f * x[7] - 0.50f * x[12]);
                float[] emb = gb.hEmb[slot];
                dense(x, enc, encBias, emb, h1);
                for (int j = 0; j < h1; j++) {
                    float v = emb[j] > 0f ? emb[j] : 0f;
                    gb.sum[side][j] += v;
                    if (v > gb.max[side][j]) gb.max[side][j] = v;
                }
            }
        }
        float y0 = forwardHeadTrain(0, gb);
        float y1 = forwardHeadTrain(1, gb);
        return base + 0.5f * (y0 - y1);
    }

    public void save(Path file) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, "rds-", ".tmp");
        try {
            try (var os = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                os.writeInt(MAGIC);
                os.writeInt(d);
                os.writeInt(g);
                os.writeInt(h1);
                os.writeInt(h2);
                writeMatrix(os, enc);
                writeVector(os, encBias);
                writeMatrix(os, head);
                writeVector(os, headBias);
                writeVector(os, out);
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public static RichDeepSetsNet load(Path file) throws IOException {
        try (var is = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            int magic = is.readInt();
            if (magic != MAGIC) throw new IOException("Invalid RichDeepSetsNet magic: " + Integer.toHexString(magic));
            int d = is.readInt();
            int g = is.readInt();
            int h1 = is.readInt();
            int h2 = is.readInt();
            if (d != RichPositionEncoder.D || g != RichPositionEncoder.G || h1 < 1 || h1 > 256 || h2 < 1 || h2 > 256) {
                throw new IOException("Incompatible RichDeepSetsNet dimensions: d=" + d + " g=" + g + " h1=" + h1 + " h2=" + h2);
            }
            RichDeepSetsNet net = new RichDeepSetsNet(d, g, h1, h2, 0L);
            readMatrix(is, net.enc);
            readVector(is, net.encBias);
            readMatrix(is, net.head);
            readVector(is, net.headBias);
            readVector(is, net.out);
            if (is.read() != -1) throw new IOException("Unexpected trailing bytes in " + file);
            return net;
        }
    }

    private static void writeMatrix(DataOutputStream os, float[][] m) throws IOException {
        for (float[] row : m) writeVector(os, row);
    }

    private static void writeVector(DataOutputStream os, float[] v) throws IOException {
        for (float f : v) os.writeFloat(f);
    }

    private static void readMatrix(DataInputStream is, float[][] m) throws IOException {
        for (float[] row : m) readVector(is, row);
    }

    private static void readVector(DataInputStream is, float[] v) throws IOException {
        for (int i = 0; i < v.length; i++) {
            float f = is.readFloat();
            if (!Float.isFinite(f)) throw new IOException("Non-finite weight");
            v[i] = f;
        }
    }
}
