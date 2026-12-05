package com.circus.bot;

import com.circus.Config;
import com.circus.bot.neural.ActionFeatureEncoder;
import com.circus.bot.neural.FastSkillPolicyNet;
import com.circus.bot.neural.RichActionPolicyNet;
import com.circus.bot.neural.RichDeepSetsNet;
import com.circus.engine.ArenaEngine;
import com.circus.engine.ChanceOracle;
import com.circus.engine.EffectiveStats;
import com.circus.engine.Models.*;
import com.circus.engine.StatKey;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Full-information CPU Neural Search Bot ({@code neural_rich}) backed by {@link RichDeepSetsNet}.
 *
 * Designed for strict 0.25s CPU-only combat budgets (zero GPU, zero hot-path allocations).
 * Supports two search backends selectable via {@code bot_options.search_mode} or
 * {@code -Dcircus.neural_rich.search=rollout|alphabeta}:
 * <ul>
 *   <li>{@code rollout} (default): Stratified common-random-numbers multi-horizon stochastic rollout
 *       where {@link RichDeepSetsNet} evaluates every sampled afterstate, reply probe, and horizon leaf.</li>
 *   <li>{@code alphabeta}: Iterative-deepening Alpha-Beta + PVS + Quiescence with exact 1-ply
 *       Death's Door expectation and {@link RichDeepSetsNet} leaf evaluation.</li>
 * </ul>
 */
public final class NeuralRichBot extends CircusSearchBot {
    public static final Path DEFAULT_MODEL = Config.BOT_DIR.resolve("neural-rich-v1.bin");
    public static final Path DEFAULT_POLICY = Config.BOT_DIR.resolve("neural-rich-policy-v1.bin");
    public static final Path DEFAULT_FAST_POLICY = Config.BOT_DIR.resolve("neural-rich-fast-policy-v1.bin");

    private record CachedNet(long mtime, long size, RichDeepSetsNet net) {}
    private record CachedPolicy(long mtime, long size, RichActionPolicyNet net) {}
    private record CachedFastPolicy(long mtime, long size, FastSkillPolicyNet net) {}
    private static final ConcurrentHashMap<Path, CachedNet> MODEL_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Path, CachedPolicy> POLICY_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Path, CachedFastPolicy> FAST_POLICY_CACHE = new ConcurrentHashMap<>();

    private record Stage(int horizon, int survivors, double fraction, boolean probeReplies) {}
    private static final Stage[] FULL_STAGES = {
            new Stage(1, 10, 0.13, false),
            new Stage(3, 5, 0.35, false),
            new Stage(7, 3, 0.66, true),
            new Stage(14, 3, 1.00, true)
    };
    private static final Stage[] SHORT_STAGES = {
            new Stage(1, 7, 0.28, false),
            new Stage(2, 4, 0.48, false),
            new Stage(4, 2, 0.72, false),
            new Stage(8, 2, 1.00, false)
    };
    private static final int REPLY_WIDTH = 3;
    private static final int REPLY_SAMPLES = 4;
    private static final int POLICY_ROLLOUT_WIDTH = 4;

    private final RichDeepSetsNet net;
    private final RichDeepSetsNet.Evaluator evaluator;
    private final RichActionPolicyNet policyNet;
    private final FastSkillPolicyNet fastPolicy;
    private final float[] fastFeatBuf = new float[FastSkillPolicyNet.D];
    private boolean inFastRollout;
    private final ActionFeatureEncoder policyEnc;
    private final float[] policyFeatBuf;
    private final float[] policyHiddenBuf;
    private final String searchMode;
    private final double logitTemp;
    private final double tactWeight;
    private final int verifyHorizon;
    private final boolean policyInRollout;
    private final double policySkipMargin;
    private final ArenaEngine.SearchScratch scratch = new ArenaEngine.SearchScratch();
    private final EffectiveStats rootScratchA = new EffectiveStats();
    private final EffectiveStats rootScratchB = new EffectiveStats();
    private final StratifiedDice dice = new StratifiedDice(32);
    private final StratifiedDice replyDice = new StratifiedDice(REPLY_SAMPLES);

    // Telemetry for rollout mode
    private int rollNodes, rollDepth, rollCacheHits, rollLegalCount;
    private double rollElapsedMs, rollScore;
    private Action rollBest;
    private boolean lastUsedRollout;

    public NeuralRichBot(BotContext ctx) {
        this(ctx, resolveModelPath(ctx), resolvePolicyPath(ctx));
    }

    public NeuralRichBot(BotContext ctx, Path modelPath) {
        this(ctx, modelPath, resolvePolicyPath(ctx));
    }

    public NeuralRichBot(BotContext ctx, Path modelPath, Path policyPath) {
        super(ctx);
        this.net = loadCached(modelPath);
        this.evaluator = this.net.newEvaluator();
        this.policyNet = (policyPath != null && Files.exists(policyPath)) ? loadCachedPolicy(policyPath) : null;
        Path fastPath = resolveFastPolicyPath(ctx);
        this.fastPolicy = (fastPath != null && Files.exists(fastPath)) ? loadCachedFastPolicy(fastPath) : null;
        this.policyEnc = this.policyNet != null ? new ActionFeatureEncoder() : null;
        this.policyFeatBuf = this.policyNet != null ? new float[ActionFeatureEncoder.D] : null;
        this.policyHiddenBuf = this.policyNet != null ? new float[this.policyNet.h] : null;
        String propMode = System.getProperty("circus.neural_rich.search");
        this.searchMode = (propMode != null && !propMode.isBlank())
                ? propMode.trim().toLowerCase(Locale.ROOT)
                : ctx.optionString("search_mode", "rollout").trim().toLowerCase(Locale.ROOT);
        String propTemp = System.getProperty("circus.neural_rich.logit_temp");
        this.logitTemp = (propTemp != null && !propTemp.isBlank())
                ? Double.parseDouble(propTemp)
                : ctx.optionDouble("logit_temp", 0.45);
        String propTact = System.getProperty("circus.neural_rich.tact_weight");
        this.tactWeight = (propTact != null && !propTact.isBlank())
                ? Double.parseDouble(propTact)
                : ctx.optionDouble("tact_weight", 0.40);
        String propVh = System.getProperty("circus.neural_rich.verify_horizon");
        this.verifyHorizon = (propVh != null && !propVh.isBlank())
                ? Integer.parseInt(propVh)
                : ctx.optionInt("verify_horizon", 28);
        String propPir = System.getProperty("circus.neural_rich.policy_in_rollout");
        this.policyInRollout = (propPir != null && !propPir.isBlank())
                ? Boolean.parseBoolean(propPir)
                : ctx.optionBool("policy_in_rollout", true);
        String propMargin = System.getProperty("circus.neural_rich.policy_skip_margin");
        this.policySkipMargin = (propMargin != null && !propMargin.isBlank())
                ? Double.parseDouble(propMargin)
                : ctx.optionDouble("policy_skip_margin", 280.0);
    }

    private static Path resolveModelPath(BotContext ctx) {
        String opt = ctx != null ? ctx.optionString("model_path", "") : "";
        if (opt != null && !opt.isBlank()) return Path.of(opt);
        String prop = System.getProperty("circus.neural_rich.model");
        if (prop != null && !prop.isBlank()) return Path.of(prop);
        return DEFAULT_MODEL;
    }

    private static Path resolvePolicyPath(BotContext ctx) {
        String opt = ctx != null ? ctx.optionString("policy_path", "") : "";
        if ("none".equalsIgnoreCase(opt)) return null;
        if (opt != null && !opt.isBlank()) return Path.of(opt);
        String prop = System.getProperty("circus.neural_rich.policy");
        if ("none".equalsIgnoreCase(prop)) return null;
        if (prop != null && !prop.isBlank()) return Path.of(prop);
        return Files.exists(DEFAULT_POLICY) ? DEFAULT_POLICY : null;
    }

    private static Path resolveFastPolicyPath(BotContext ctx) {
        String opt = ctx != null ? ctx.optionString("fast_policy_path", "") : "";
        if ("none".equalsIgnoreCase(opt)) return null;
        if (opt != null && !opt.isBlank()) return Path.of(opt);
        String prop = System.getProperty("circus.neural_rich.fast_policy");
        if ("none".equalsIgnoreCase(prop)) return null;
        if (prop != null && !prop.isBlank()) return Path.of(prop);
        return Files.exists(DEFAULT_FAST_POLICY) ? DEFAULT_FAST_POLICY : null;
    }

    public static FastSkillPolicyNet loadCachedFastPolicy(Path path) {
        Path key = path.toAbsolutePath().normalize();
        try {
            BasicFileAttributes attrs = Files.readAttributes(key, BasicFileAttributes.class);
            long mtime = attrs.lastModifiedTime().toMillis();
            long size = attrs.size();
            CachedFastPolicy c = FAST_POLICY_CACHE.get(key);
            if (c != null && c.mtime == mtime && c.size == size) return c.net;
            FastSkillPolicyNet loaded = FastSkillPolicyNet.load(key);
            FAST_POLICY_CACHE.put(key, new CachedFastPolicy(mtime, size, loaded));
            return loaded;
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to load FastSkillPolicyNet from " + key, ex);
        }
    }

    public static RichActionPolicyNet loadCachedPolicy(Path path) {
        Path key = path.toAbsolutePath().normalize();
        try {
            BasicFileAttributes attrs = Files.readAttributes(key, BasicFileAttributes.class);
            long mtime = attrs.lastModifiedTime().toMillis();
            long size = attrs.size();
            CachedPolicy c = POLICY_CACHE.get(key);
            if (c != null && c.mtime == mtime && c.size == size) return c.net;
            RichActionPolicyNet loaded = RichActionPolicyNet.load(key);
            POLICY_CACHE.put(key, new CachedPolicy(mtime, size, loaded));
            return loaded;
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to load RichActionPolicyNet from " + key, ex);
        }
    }

    public static RichDeepSetsNet loadCached(Path path) {
        Path key = path.toAbsolutePath().normalize();
        try {
            BasicFileAttributes attrs = Files.readAttributes(key, BasicFileAttributes.class);
            long mtime = attrs.lastModifiedTime().toMillis();
            long size = attrs.size();
            CachedNet c = MODEL_CACHE.get(key);
            if (c != null && c.mtime == mtime && c.size == size) return c.net;
            RichDeepSetsNet loaded = RichDeepSetsNet.load(key);
            MODEL_CACHE.put(key, new CachedNet(mtime, size, loaded));
            return loaded;
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to load RichDeepSetsNet from " + key, ex);
        }
    }

    @Override
    public boolean requiresUnitObservations() {
        return false;
    }

    @Override
    public int stepCostPerNode() {
        return "rollout".equals(searchMode) ? 1 : Config.NEURAL_STEP_COST;
    }

    @Override
    public double evaluateState(ArenaEngine engine, int team) {
        if (engine.state.finished) {
            return engine.state.winner == null ? 0.0 : super.evaluateState(engine, team);
        }
        return ArenaValue.SCALE * evaluator.evaluateLogit(engine, team);
    }

    /**
     * Calibrated neural utility anchored with zero-extra-cost inlined micro-tactical precision
     * (computed in the exact same single pass as {@link RichPositionEncoder#encode(ArenaEngine)}).
     */
    private double neuralUtility(ArenaEngine sim, int team) {
        if (sim.state.finished) {
            return sim.state.winner == null ? 0.0 : (sim.state.winner == team ? 5500.0 : -5500.0);
        }
        float logit = evaluator.evaluateLogit(sim, team);
        double clamped = Math.max(-6.0, Math.min(6.0, logit));
        double nnVal = 0.88 * 5100.0 * Math.tanh(logitTemp * logit) + 0.12 * 650.0 * clamped;
        if (tactWeight <= 0.0) return nnVal;
        double tactRaw = team == 0 ? evaluator.encoder.tacticalAnchorDiff : -evaluator.encoder.tacticalAnchorDiff;
        double tactVal = 5100.0 * Math.tanh(tactRaw / 3600.0);
        return (1.0 - tactWeight) * nnVal + tactWeight * tactVal;
    }

    /** Enhanced fast tactical move prior + zero-duplicate-lookup FastSkillPolicyNet scoring. */
    @Override
    protected double scoreActionEv(ArenaEngine e, Action a, int side, int threats, double danger, boolean dd, boolean corpse) {
        double v = super.scoreActionEv(e, a, side, threats, danger, dd, corpse);
        UnitState actor = null;
        SkillDef sk = null;
        UnitState singleTarget = null;
        if ("SKILL".equals(a.kind)) {
            actor = e.findUnit(a.actorUid);
            if (actor != null) {
                sk = actor.heroDef.getSkill(a.skillId);
                if (sk != null) {
                    if (sk.selfBuffs != null) {
                        for (BuffDef b : sk.selfBuffs) {
                            if (b.duration < 0) {
                                v += b.statId == StatKey.DMG_PCT || b.statId == StatKey.PROT ? 540.0 * b.value
                                        : (b.statId == StatKey.ACC || b.statId == StatKey.DODGE ? 7.0 * b.value : 0.0);
                            }
                        }
                    }
                    if (sk.partyBuffs != null) {
                        for (BuffDef b : sk.partyBuffs) {
                            if (b.duration < 0) {
                                v += b.statId == StatKey.DODGE || b.statId == StatKey.STRESS_RES ? 14.0 * b.value : 0.0;
                            }
                        }
                    }
                    int tn = a.targetUids.size();
                    if ("enemy".equals(sk.targetTeam)) {
                        for (int i = 0; i < tn; i++) {
                            UnitState t = e.findUnit(a.targetUids.get(i));
                            if (t == null || t.isCorpse) continue;
                            if (!sk.ignoresGuard && !sk.isAoe && t.guardedByUid != null) {
                                UnitState g = e.findUnit(t.guardedByUid);
                                if (g != null && g.alive && !g.isCorpse) t = g;
                            }
                            if (tn == 1) singleTarget = t;
                            double wound = 1.0 - t.hp / (double) Math.max(1, t.maxHp);
                            if (sk.dmgMod > -1.0) {
                                double hit = Math.min(1.0, Math.max(0.1, (sk.acc - t.heroDef.dodge + 5.0) / 100.0));
                                v += hit * (1.0 + sk.dmgMod) * (150.0 * wound * wound + (t.markedRounds > 0 ? 55.0 : 0.0));
                                if (sk.triggersRiposte() && t.riposteRounds > 0 && !t.stunned) v -= 145.0;
                            }
                            if (sk.stunChance > 0 && !t.stunned) {
                                v += (t.actedThisRound ? 185.0 : 100.0) * Math.max(0.0, (sk.stunChance - t.heroDef.stunRes) / 100.0);
                                if (t.hp == 0 && !dd) v += 120.0;
                            }
                        }
                    } else if (tn == 1) {
                        UnitState t = e.findUnit(a.targetUids.get(0));
                        if (t != null && t.alive && !t.isCorpse) singleTarget = t;
                    }
                }
            }
        }
        if (inFastRollout && fastPolicy != null && !"SURRENDER".equals(a.kind)) {
            return fastPolicy.rolloutScoreResolved(e, a, actor, sk, singleTarget, v, dd, fastFeatBuf);
        }
        return v;
    }

    /** Policy-guided ranking of candidate actions (uses FastSkillPolicy + optional 40-dim MLP at root/reply). */
    private List<ScoredAction> rankWithPolicy(ArenaEngine sim, int side, int preWidth, int outWidth, List<Action> legal) {
        if (fastPolicy != null) {
            inFastRollout = true;
            try {
                return orderedCandidates(sim, side, outWidth, null, -1, legal);
            } finally {
                inFastRollout = false;
            }
        }
        List<ScoredAction> base = orderedCandidates(sim, side, preWidth, null, -1, legal);
        if (policyNet == null || base.size() <= 1) {
            return base.size() <= outWidth ? base : base.subList(0, outWidth);
        }
        policyEnc.beginState(sim, side);
        ArrayList<ScoredAction> reranked = new ArrayList<>(base.size());
        for (int i = 0, n = base.size(); i < n; i++) {
            ScoredAction sa = base.get(i);
            if ("SURRENDER".equals(sa.action().kind)) continue;
            policyEnc.encode(sim, sa.action(), side, sa.score(), policyFeatBuf);
            float pLogit = policyNet.score(policyFeatBuf, policyHiddenBuf);
            double combined = 260.0 * pLogit + 0.15 * sa.score();
            reranked.add(new ScoredAction(combined, sa.action()));
        }
        if (reranked.isEmpty()) return base.size() <= outWidth ? base : base.subList(0, outWidth);
        reranked.sort((a, b) -> Double.compare(b.score(), a.score()));
        return reranked.size() <= outWidth ? reranked : reranked.subList(0, outWidth);
    }

    private Action pickRolloutAction(ArenaEngine sim, int side, List<Action> legal) {
        if (fastPolicy != null && policyInRollout) {
            inFastRollout = true;
            try {
                return orderedCandidates(sim, side, 1, null, -1, legal).get(0).action();
            } finally {
                inFastRollout = false;
            }
        }
        if (policyNet == null || !policyInRollout) {
            return orderedCandidates(sim, side, 1, null, -1, legal).get(0).action();
        }
        List<ScoredAction> top = orderedCandidates(sim, side, 3, null, -1, legal);
        if (top.size() == 1) return top.get(0).action();
        if (policySkipMargin > 0.0 && top.get(0).score() - top.get(1).score() >= policySkipMargin) {
            return top.get(0).action();
        }
        policyEnc.beginStateFast(sim, side);
        Action bestAct = top.get(0).action();
        double bestVal = Double.NEGATIVE_INFINITY;
        for (int i = 0, n = top.size(); i < n; i++) {
            ScoredAction sa = top.get(i);
            if ("SURRENDER".equals(sa.action().kind)) continue;
            policyEnc.encode(sim, sa.action(), side, sa.score(), policyFeatBuf);
            double v = 220.0 * policyNet.score(policyFeatBuf, policyHiddenBuf) + 0.18 * sa.score();
            if (v > bestVal) {
                bestVal = v;
                bestAct = sa.action();
            }
        }
        return bestAct;
    }

    @Override
    public Action chooseAction(Observation obs, ArenaEngine engine) {
        if (!"rollout".equals(searchMode) || engine == null) {
            lastUsedRollout = false;
            return super.chooseAction(obs, engine);
        }
        lastUsedRollout = true;
        return chooseActionRollout(obs, engine);
    }

    // ==================== Mode A: Alpha-Beta root ordering ====================

    private double evaluateRoot1Ply(ArenaEngine engine, int myTeam, Action a, long baseSeed) {
        if ("SKILL".equals(a.kind) && a.targetUids.size() == 1) {
            UnitState actor = engine.findUnit(a.actorUid);
            UnitState rawT = engine.findUnit(a.targetUids.get(0));
            if (actor != null && rawT != null && rawT.alive && !rawT.isCorpse) {
                SkillDef sdef = actor.heroDef.getSkill(a.skillId);
                if (sdef != null && "enemy".equals(sdef.targetTeam) && !sdef.isAoe && !sdef.randomTarget && sdef.dmgMod > -1.0) {
                    UnitState t = rawT;
                    if (!sdef.ignoresGuard && rawT.guardedByUid != null) {
                        UnitState g = engine.findUnit(rawT.guardedByUid);
                        if (g != null && g.alive && !g.isCorpse) t = g;
                    }
                    if (!t.isCorpse && t.aegisBlocks == 0 && t.atDeathsDoor && t.hp <= 0) {
                        EffectiveStats astats = engine.computeEffectiveStats(actor, t, sdef.isRanged ? "ranged" : "melee", rootScratchA);
                        EffectiveStats tstats = engine.computeEffectiveStats(t, null, "", rootScratchB);
                        double pHit = ArenaEngine.computeHitChance(
                                sdef.acc + astats.values[StatKey.ACC],
                                tstats.values[StatKey.DODGE]) / 100.0;
                        double dbBonus = sdef.deathblowBonus + astats.values[StatKey.DEATHBLOW_CHANCE];
                        if (t.markedRounds > 0 && ("aimed_shot".equals(sdef.id) || "sniper_shot".equals(sdef.id))) dbBonus += 30.0;
                        if (t.isAfflicted && "bloodlet".equals(sdef.id)) dbBonus += 40.0;
                        double pDb = ArenaEngine.clamp(100.0 - tstats.values[StatKey.DEATHBLOW_RES] + dbBonus, 5.0, 100.0) / 100.0;
                        double pKill = pHit * pDb;

                        ArenaEngine simK = engine.cloneForSearch(scratch);
                        simK.rng.reseed(baseSeed + (a.hashCode() & 0x7FFFFFFFL));
                        simK.searchOutcomeMode = 1;
                        simK.step(a);
                        double vKill = evaluateState(simK, myTeam);

                        ArenaEngine simS = engine.cloneForSearch(scratch);
                        simS.rng.reseed(baseSeed + (a.hashCode() & 0x7FFFFFFFL) + 7919L);
                        simS.searchOutcomeMode = 2;
                        simS.step(a);
                        double vSurv = evaluateState(simS, myTeam);
                        return pKill * vKill + (1.0 - pKill) * vSurv;
                    }
                }
            }
        }
        ArenaEngine sim = engine.cloneForSearch(scratch);
        sim.rng.reseed(baseSeed + (a.hashCode() & 0x7FFFFFFFL));
        sim.searchOutcomeMode = 4;
        sim.step(a);
        return evaluateState(sim, myTeam);
    }

    @Override
    protected List<ScoredAction> selectRootCandidates(ArenaEngine engine, int myTeam, List<Action> legal) {
        if (legal.size() <= 1) return super.selectRootCandidates(engine, myTeam, legal);
        ArrayList<ScoredAction> neural = new ArrayList<>(legal.size());
        long baseSeed = (engine.state.turnCount + 1L) * 10007L;
        for (int i = 0, n = legal.size(); i < n; i++) {
            Action a = legal.get(i);
            if ("SURRENDER".equals(a.kind) || "PASS".equals(a.kind)) continue;
            neural.add(new ScoredAction(evaluateRoot1Ply(engine, myTeam, a, baseSeed), a));
        }
        if (neural.isEmpty()) return super.selectRootCandidates(engine, myTeam, legal);
        neural.sort((a, b) -> Double.compare(b.score(), a.score()));

        List<ScoredAction> heur = orderedCandidates(engine, myTeam, 6, null, 0, legal);
        LinkedHashMap<Action, Double> merged = new LinkedHashMap<>(16);
        int nKeep = Math.min(8, neural.size());
        for (int i = 0; i < nKeep; i++) {
            ScoredAction sa = neural.get(i);
            merged.put(sa.action(), sa.score());
        }
        for (int i = 0; i < heur.size() && merged.size() < 12; i++) {
            Action a = heur.get(i).action();
            if (!merged.containsKey(a)) {
                double sc = -1e9;
                for (int j = nKeep; j < neural.size(); j++) {
                    if (neural.get(j).action().equals(a)) { sc = neural.get(j).score(); break; }
                }
                merged.put(a, sc);
            }
        }
        ArrayList<ScoredAction> out = new ArrayList<>(merged.size());
        for (var e : merged.entrySet()) out.add(new ScoredAction(e.getValue(), e.getKey()));
        return out;
    }

    @Override
    protected double rootPriorWeight(int depth) {
        return depth == 1 ? 0.05 : 0.0;
    }

    @Override
    protected int nodeBeamWidth(int depth, int ply) {
        return depth >= 3 ? (branchWidth + 1) : (depth == 2 ? Math.max(4, branchWidth) : Math.max(3, branchWidth - 1));
    }

    // ==================== Mode B: Neural Stratified Multi-Horizon Rollout ====================

    private static final class Candidate {
        final Map<Long, Afterstate> outcomes = new HashMap<>();
        final Action action;
        final double prior;
        double value, rootSum;
        int rootSamples;
        double sampledRoot, sampledGain;
        double previousGain, gainSum;

        Candidate(ScoredAction sa) {
            this.action = sa.action();
            this.prior = Math.max(-600.0, Math.min(1800.0, sa.score()));
        }

        void beginStage() {
            previousGain = rootSamples == 0 ? 0.10 * prior : value - rootSum / rootSamples;
            gainSum = 0.0;
        }

        void commitSample(int horizon, int samples) {
            rootSum += sampledRoot;
            rootSamples++;
            gainSum += sampledGain;
            double gain = horizon == 1 ? previousGain : 0.30 * previousGain + 0.70 * gainSum / samples;
            value = rootSum / rootSamples + gain;
        }
    }

    private static final class Afterstate {
        final double value;
        Action reply;
        Afterstate(double value) { this.value = value; }
    }

    private static final Comparator<Candidate> BY_VALUE = Comparator.comparingDouble((Candidate c) -> c.value).reversed();

    private Action chooseActionRollout(Observation obs, ArenaEngine engine) {
        long start = System.nanoTime();
        rollNodes = rollDepth = rollCacheHits = 0;
        rollScore = 0.0;
        List<Action> legal = obs.legalActions;
        rollLegalCount = legal.size();
        rollBest = legal.isEmpty() ? null : legal.get(0);

        int stepBudget = getNodeBudget();
        boolean timed = stepBudget == 0;
        long allowance = (long) (Math.max(0.001, timeBudgetSec) * 1e9);
        long deadline = timed ? start + allowance - Math.min(3_000_000L, allowance / 20) : Long.MAX_VALUE;

        if (legal.size() > 1) {
            List<Candidate> pool = new ArrayList<>();
            for (ScoredAction sa : rankWithPolicy(engine, obs.viewerTeam, legal.size(), legal.size(), legal)) {
                if (!"SURRENDER".equals(sa.action().kind)) pool.add(new Candidate(sa));
            }
            if (!pool.isEmpty()) {
                rollBest = pool.get(0).action;
                if (pool.size() > 1) {
                    runRolloutSearch(engine, obs.viewerTeam, pool, start, deadline, timed, stepBudget);
                }
            }
        }
        rollElapsedMs = (System.nanoTime() - start) / 1e6;
        return rollBest;
    }

    private void runRolloutSearch(
            ArenaEngine engine, int team, List<Candidate> pool,
            long start, long deadline, boolean timed, int stepBudget
    ) {
        boolean nativeRoot = hasAffliction(engine);
        int capacity = timed ? Config.timeBudgetToSteps(timeBudgetSec) : stepBudget;
        long salt = mix(engine.state.turnCount * 49999L + engine.state.roundNum * 719L);
        if (!timed && capacity < pool.size()) {
            if (capacity < 2) return;
            pool.subList(capacity, pool.size()).clear();
        }
        Stage[] plan = capacity < 800 ? SHORT_STAGES : FULL_STAGES;
        if (plan == FULL_STAGES || timed) replyDice.prepare(REPLY_SAMPLES, mix(salt + 37781L));

        for (int i = 0; i < plan.length; i++) {
            Stage stage = plan[i];
            long stageEnd = timed ? start + (long) ((deadline - start) * stage.fraction) : Long.MAX_VALUE;
            int limit = (int) (capacity * stage.fraction);
            sampleStage(engine, team, pool, stage, capacity, limit, stageEnd, salt, i, nativeRoot);
            if (i + 1 == plan.length || pool.size() == 1) break;
            pool.sort(BY_VALUE);
            if (pool.size() > stage.survivors) pool.subList(stage.survivors, pool.size()).clear();
        }

        if (timed && pool.size() > 1 && System.nanoTime() < deadline) {
            verifyRollout(engine, team, pool, salt, deadline, nativeRoot);
        }
    }

    private void sampleStage(
            ArenaEngine engine, int team, List<Candidate> pool, Stage stage,
            int capacity, int limit, long stageEnd, long salt, int stageIndex, boolean nativeRoot
    ) {
        boolean timed = stageEnd != Long.MAX_VALUE;
        int horizon = stage.horizon;
        boolean probeReplies = stage.probeReplies;
        int batchCost = (horizon + (probeReplies ? REPLY_WIDTH * REPLY_SAMPLES : 0)) * pool.size();
        for (Candidate c : pool) c.beginStage();
        int samples = 0;
        do {
            int passes = Math.clamp((limit - rollNodes) / Math.max(1, batchCost), 1, 32);
            if (timed && System.nanoTime() >= stageEnd) return;
            dice.prepare(passes, mix(salt + stageIndex * 71933L + samples));
            for (int k = 0; k < passes; k++) {
                if (!timed && capacity - rollNodes < batchCost) return;
                dice.sample = k;
                long scenario = mix(salt + 0x9e3779b97f4a7c15L * (1L + samples + stageIndex * 100003L));
                for (Candidate c : pool) {
                    if (timed && System.nanoTime() >= stageEnd) return;
                    c.sampledGain = simulate(engine, team, c, scenario, horizon, stageEnd, probeReplies, nativeRoot);
                }
                if (timed && System.nanoTime() >= stageEnd) return;
                samples++;
                for (Candidate c : pool) c.commitSample(horizon, samples);
                Candidate leader = Collections.min(pool, BY_VALUE);
                rollBest = leader.action;
                rollScore = leader.value;
            }
        } while (limit - rollNodes >= batchCost);
    }

    private void verifyRollout(
            ArenaEngine engine, int team, List<Candidate> pool,
            long salt, long deadline, boolean nativeRoot
    ) {
        Candidate incumbent = Collections.min(pool, BY_VALUE);
        if (incumbent.rootSamples == 0 || !incumbent.action.equals(rollBest)) return;
        int n = pool.size(), samples = 0;
        double[] adjusted = new double[n];
        double[] meanDiff = new double[n], m2 = new double[n];
        int base = pool.indexOf(incumbent);
        while (System.nanoTime() < deadline) {
            dice.prepare(8, mix(salt + 914717L + samples));
            for (int k = 0; k < 8; k++) {
                dice.sample = k;
                long scenario = mix(salt + (samples + 800017L) * 0x9e3779b97f4a7c15L);
                for (int j = 0; j < n; j++) {
                    if (System.nanoTime() >= deadline) return;
                    Candidate c = pool.get(j);
                    double gain = simulate(engine, team, c, scenario, verifyHorizon, deadline, true, nativeRoot);
                    adjusted[j] = gain + 0.35 * c.sampledRoot + 0.65 * (c.rootSum / c.rootSamples);
                }
                if (System.nanoTime() >= deadline) return;
                samples++;
                double bestMargin = 0.0;
                rollBest = incumbent.action;
                rollScore = incumbent.value;
                for (int j = 0; j < n; j++) {
                    double diff = adjusted[j] - adjusted[base];
                    double delta = diff - meanDiff[j];
                    meanDiff[j] += delta / samples;
                    m2[j] += delta * (diff - meanDiff[j]);
                    if (samples < 8) continue;
                    Candidate c = pool.get(j);
                    double se = Math.sqrt(m2[j] / ((samples - 1.0) * samples));
                    double margin = 0.35 * (c.value - incumbent.value) + 0.65 * (meanDiff[j] - 1.5 * se);
                    if (margin > bestMargin) {
                        bestMargin = margin;
                        rollBest = c.action;
                        rollScore = incumbent.value + margin;
                    }
                }
            }
        }
    }

    private double simulate(
            ArenaEngine root, int team, Candidate candidate, long scenario, int horizon,
            long stageEnd, boolean probeReplies, boolean nativeRoot
    ) {
        ArenaEngine sim = root.cloneForSearch(scratch);
        sim.rng.reseed(scenario);
        sim.chanceOracle = nativeRoot ? null : dice;
        dice.reset();
        sim.stepLegalForSearch(candidate.action);
        sim.chanceOracle = null;
        rollNodes++;
        rollDepth = Math.max(rollDepth, 1);

        long trace = nativeRoot ? 0L : dice.trace;
        Afterstate after = trace == 0L ? null : candidate.outcomes.get(trace);
        if (after == null) {
            after = new Afterstate(neuralUtility(sim, team));
            if (trace != 0L) candidate.outcomes.put(trace, after);
        } else {
            rollCacheHits++;
        }
        candidate.sampledRoot = after.value;
        if (horizon == 1 || sim.state.finished) return 0.0;

        for (int ply = 1; ply < horizon && !sim.state.finished; ply++) {
            if (stageEnd != Long.MAX_VALUE && System.nanoTime() >= stageEnd) return 0.0;
            int side = sim.state.activeTeam;
            Action action;
            if (ply == 1 && probeReplies && after.reply != null) {
                action = after.reply;
            } else {
                List<Action> legal = sim.getLegalActions(side);
                if (legal.isEmpty()) break;
                if (legal.size() == 1) {
                    action = legal.get(0);
                } else if (ply == 1 && probeReplies) {
                    action = chooseReply(sim, side, legal, stageEnd);
                    if (action == null) return 0.0;
                    after.reply = action;
                } else if (side != team && (scenario & 3) == 0) {
                    // 25% of opposing continuations use baseline heuristic ordering to prevent overfitting to one habit
                    action = orderedCandidates(sim, side, 1, null, -1, legal).get(0).action();
                } else {
                    action = pickRolloutAction(sim, side, legal);
                }
            }
            long activation = ((long) action.actorUid.hashCode() << 32) ^ (2L * sim.state.roundNum)
                    ^ (sim.state.lockedActorUid == null ? 0L : 1L);
            sim.rng.reseed(mix(scenario + mix(activation)));
            sim.stepLegalForSearch(action);
            rollNodes++;
            rollDepth = Math.max(rollDepth, ply + 1);
        }
        return neuralUtility(sim, team) - after.value;
    }

    private Action chooseReply(ArenaEngine sim, int side, List<Action> legal, long stageEnd) {
        List<ScoredAction> moves = rankWithPolicy(sim, side, Math.max(POLICY_ROLLOUT_WIDTH, REPLY_WIDTH), REPLY_WIDTH, legal);
        Action bestReply = moves.get(0).action();
        double bestScore = Double.NEGATIVE_INFINITY;
        long seed = mix(sim.state.turnCount * 73939L + sim.state.roundNum);
        boolean nativeReply = hasAffliction(sim);
        for (ScoredAction move : moves) {
            double total = 0.06 * REPLY_SAMPLES * move.score();
            for (int i = 0; i < REPLY_SAMPLES; i++) {
                if (stageEnd != Long.MAX_VALUE && System.nanoTime() >= stageEnd) return null;
                ArenaEngine next = sim.cloneForSearch(scratch);
                next.rng.reseed(mix(seed + i));
                replyDice.reset();
                replyDice.sample = i;
                next.chanceOracle = nativeReply ? null : replyDice;
                next.stepLegalForSearch(move.action());
                total += neuralUtility(next, side);
                rollNodes++;
            }
            if (total > bestScore) {
                bestScore = total;
                bestReply = move.action();
            }
        }
        return bestReply;
    }

    private static boolean hasAffliction(ArenaEngine e) {
        for (var team : e.state.teams) {
            for (var u : team) if (u.alive && !u.isCorpse && u.isAfflicted) return true;
        }
        return false;
    }

    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    private static final class StratifiedDice implements ChanceOracle {
        static final int KINDS = EventKind.values().length;
        final double[][] table;
        final int[] count = new int[KINDS];
        long salt, trace;
        int sample;

        StratifiedDice(int maxSamples) { table = new double[KINDS * 4][maxSamples]; }

        void prepare(int size, long seed) {
            salt = seed;
            SplittableRandom rng = new SplittableRandom(seed);
            for (double[] row : table) {
                for (int i = 0; i < size; i++) {
                    int j = rng.nextInt(i + 1);
                    row[i] = row[j];
                    row[j] = (i + rng.nextDouble()) / size;
                }
            }
        }

        void reset() { Arrays.fill(count, 0); trace = 1L; }

        private int record(int value, int bits) {
            if (trace != 0L) trace = trace > (Long.MAX_VALUE >>> bits) ? 0L : (trace << bits) | value;
            return value;
        }

        double roll(EventKind kind) {
            int k = kind.ordinal(), i = count[k]++;
            return i < 4 ? table[4 * k + i][sample]
                    : (mix(salt + sample * 71537L + k * 71L + i * 5119L) >>> 11) * 0x1.0p-53;
        }

        @Override public boolean bernoulliPct(double p, EventKind k) { return record(100.0 * roll(k) < p ? 1 : 0, 1) != 0; }
        @Override public int uniformIntInclusive(int lo, int hi, EventKind k) { return lo + uniformInt(hi - lo + 1, k); }
        @Override public int uniformInt(int n, EventKind k) { return record((int) (n * roll(k)), 32 - Integer.numberOfLeadingZeros(n - 1)); }
        @Override public int damageRoll(int lo, int hi, double scale, int hp) {
            int dmg = Math.max(1, (int) Math.ceil((lo + (hi - lo) * roll(EventKind.DAMAGE_ROLL)) * scale));
            int max = Math.max(1, (int) Math.ceil(hi * scale));
            return record(dmg, 32 - Integer.numberOfLeadingZeros(max));
        }
    }

    @Override
    public Map<String, Object> getLastSearchStats() {
        if (!lastUsedRollout) return super.getLastSearchStats();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bot_class", "NeuralRichBot[rollout]");
        m.put("bot_name", name);
        m.put("nodes", rollNodes);
        m.put("depth", rollDepth);
        m.put("tt_hits", rollCacheHits);
        m.put("nps", rollElapsedMs > 0.05 ? Math.round(rollNodes / (rollElapsedMs / 1000.0)) : 0L);
        m.put("best_score", Math.round(rollScore * 10.0) / 10.0);
        m.put("elapsed_ms", Math.round(rollElapsedMs * 10.0) / 10.0);
        m.put("budget_ms", Math.round(timeBudgetSec * 1000.0));
        m.put("step_budget", getNodeBudget());
        m.put("step_cost", stepCostPerNode());
        m.put("legal_count", rollLegalCount);
        if (rollBest != null) {
            m.put("action_kind", rollBest.kind);
            m.put("actor_uid", rollBest.actorUid);
            m.put("skill_id", rollBest.skillId);
            m.put("target_uids", rollBest.targetUids);
        }
        return m;
    }
}
