package com.circus.bot;

import com.circus.Config;
import com.circus.engine.ArenaEngine;
import com.circus.engine.ChanceOracle;
import com.circus.engine.Models;
import com.circus.engine.Models.*;
import com.circus.engine.StatKey;
import java.util.*;

/**
 * AdaptiveStochastic fork. Compare moves under common, independently generated combat
 * scenarios; spend the remaining simulations on increasingly long continuations of
 * the strongest moves. Each simulated game step costs one heuristic node.
 */
public final class AstraBot extends AdaptiveStochasticBot {
    // Cumulative fractions of the per-turn budget. Each stage keeps its best
    // actions for the next horizon. Small budgets need multiple samples per move.
    private record Stage(int horizon, int survivors, double fraction, boolean probeReplies) {}
    private static final Stage[] FULL_SEARCH = {
        new Stage(1, 10, .13, false), new Stage(3, 5, .35, false),
        new Stage(7, 3, .66, true), new Stage(14, 3, 1, true)
    };
    private static final Stage[] SHORT_SEARCH = {
        new Stage(1, 7, .28, false), new Stage(2, 4, .48, false),
        new Stage(4, 2, .72, false), new Stage(8, 2, 1, false)
    };
    private static final int REPLY_WIDTH = 3, REPLY_SAMPLES = 4;

    private final ArenaEngine.SearchScratch scratch = new ArenaEngine.SearchScratch();
    private final boolean useReferenceMode;
    private final boolean debugLog;
    private final AstraPosition position = new AstraPosition();
    private final StratifiedDice dice = new StratifiedDice(32);
    private final StratifiedDice replyDice = new StratifiedDice(REPLY_SAMPLES);
    private int nodes, depth, cacheHits, legalCount;
    private boolean nativeRoot;
    private long deadline;
    private double elapsedMs, score;
    private Action best;
    private List<Map<String, Object>> topCandidates = List.of();

    public AstraBot(BotContext ctx) {
        super(ctx, referenceMode(ctx) || ctx.optionBool("use_deepsets_hybrid", false) ? null : new TacticalPolicy(ctx));
        // Keep the parent's explicit solver/ablation modes available for comparison.
        useReferenceMode = referenceMode(ctx);
        debugLog = Boolean.getBoolean("astra.debug") || ctx.optionBool("debug", false);
    }

    private static boolean referenceMode(BotContext ctx) {
        return ctx.options().containsKey("mode")
                && !"astra".equalsIgnoreCase(ctx.optionString("mode", ""));
    }

    private static final class TacticalPolicy extends CircusSearchBot {
        private final AstraMoveFeatures features = new AstraMoveFeatures();
        private boolean rollout;
        TacticalPolicy(BotContext ctx) { super(ctx); }

        List<ScoredAction> rankRollout(ArenaEngine sim, int side, int width, List<Action> legal) {
            rollout = true;
            try { return orderedCandidates(sim, side, width, null, -1, legal); }
            finally { rollout = false; }
        }

        @Override protected double scoreActionEv(ArenaEngine e, Action a, int side, int threats,
                double danger, boolean dd, boolean corpse) {
            double v = tacticalScore(e, a, side, threats, danger, dd, corpse);
            if (!rollout || "SURRENDER".equals(a.kind)) return v;
            return features.rolloutScore(e, a, v);
        }

        private double tacticalScore(ArenaEngine e, Action a, int side, int threats,
                                    double danger, boolean dd, boolean corpse) {
            double v = super.scoreActionEv(e, a, side, threats, danger, dd, corpse);
            if (!"SKILL".equals(a.kind)) return v;
            UnitState actor = e.findUnit(a.actorUid);
            SkillDef sk = actor.heroDef.getSkill(a.skillId);
            // A once-per-battle setup pays off over the remaining fight, even if it hits softly.
            for (BuffDef buff : sk.selfBuffs) if (buff.duration < 0)
                v += buff.statId == StatKey.DMG_PCT ? 550 * buff.value :
                        buff.statId == StatKey.ACC || buff.statId == StatKey.DODGE ? 7 * buff.value : 0;
            if (!"enemy".equals(sk.targetTeam)) return v;
            for (String uid : a.targetUids) {
                UnitState t = e.findUnit(uid);
                if (t == null || t.isCorpse) continue;
                if (!sk.ignoresGuard && !sk.isAoe && t.guardedByUid != null) {
                    UnitState guard = e.findUnit(t.guardedByUid);
                    if (guard != null && guard.alive && !guard.isCorpse) t = guard;
                }
                double wound = 1.0 - t.hp / (double)t.maxHp;
                if (sk.dmgMod > -1) {
                    double hit = Math.min(1, Math.max(.1, (sk.acc - t.heroDef.dodge + 5) / 100.0));
                    v += hit * (1 + sk.dmgMod) * (145 * wound * wound + (t.markedRounds > 0 ? 55 : 0));
                    if (sk.triggersRiposte() && t.riposteRounds > 0 && !t.stunned) v -= 140;
                }
                if (sk.stunChance > 0 && !t.stunned) {
                    // A stun on an already-activated hero still costs their next activation.
                    v += (t.actedThisRound ? 185 : 100) * Math.max(0, (sk.stunChance - t.heroDef.stunRes) / 100.0);
                    if (t.hp == 0 && !dd) v += 120;
                }
            }
            return v;
        }
    }

    private static final class Candidate {
        final Map<Long, Afterstate> outcomes = new HashMap<>();
        final Action action;
        final double prior;
        double value, rootSum;
        int rootSamples;
        double sampledRoot, sampledGain;
        double previousGain, gainSum;

        void beginStage() {
            previousGain = rootSamples == 0 ? .12 * prior : value - rootSum / rootSamples;
            gainSum = 0;
        }

        void commitSample(int horizon, int samples) {
            rootSum += sampledRoot;
            rootSamples++;
            gainSum += sampledGain;
            // Pool immediate outcomes across depths. A rollout contributes only its
            // change from that same sampled outcome, so a lucky hit isn't counted twice.
            double gain = horizon == 1 ? previousGain : .30 * previousGain + .70 * gainSum / samples;
            value = rootSum / rootSamples + gain;
        }

        Candidate(CircusSearchBot.ScoredAction a) {
            action = a.action();
            prior = Math.max(-600, Math.min(1800, a.score()));
        }
    }

    private static final class Afterstate {
        final double value;
        Action reply;
        Afterstate(double value) { this.value = value; }
    }

    private static final Comparator<Candidate> BY_VALUE = Comparator.comparingDouble((Candidate c) -> c.value).reversed();

    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    @Override public Action chooseAction(Observation obs, ArenaEngine engine) {
        if (useReferenceMode) return super.chooseAction(obs, engine);
        long start = System.nanoTime();
        nodes = depth = cacheHits = 0;
        score = 0;
        topCandidates = List.of();
        List<Action> legal = obs.legalActions;
        legalCount = legal.size();
        best = legal.isEmpty() ? null : legal.get(0);
        long allowance = (long)(Math.max(.001, timeBudgetSec) * 1e9);
        deadline = getNodeBudget() > 0 ? Long.MAX_VALUE : start + allowance - Math.min(3_000_000L, allowance / 20);
        if (legal.size() > 1) {
            List<Candidate> pool = new ArrayList<>();
            for (var a : deepExtender.orderedCandidates(engine, obs.viewerTeam, legal.size(), null, -1, legal)) {
                if (!"SURRENDER".equals(a.action().kind)) pool.add(new Candidate(a));
            }
            if (!pool.isEmpty()) {
                best = pool.get(0).action;
                if (pool.size() > 1) search(engine, obs.viewerTeam, pool, start);
            }
        }
        elapsedMs = (System.nanoTime() - start) / 1e6;
        if (debugLog) {
            long nps = elapsedMs > 0.05 ? Math.round(nodes / (elapsedMs / 1000.0)) : 0L;
            System.err.printf(Locale.ROOT,
                    "[AstraBot %s] R%d T%d -> %s | depth=%d nodes=%d tt_hits=%d nps=%d score=%.1f elapsed=%.1fms budget=%s%n",
                    name, engine.state.roundNum, engine.state.turnCount + 1,
                    best != null ? (best.skillId != null ? best.skillId + " " + best.targetUids : best.kind) : "null",
                    depth, nodes, cacheHits, nps, score, elapsedMs,
                    getNodeBudget() > 0 ? getNodeBudget() + "steps" : Math.round(timeBudgetSec * 1000) + "ms");
        }
        return best;
    }

    private void search(ArenaEngine engine, int team, List<Candidate> pool, long start) {
        nativeRoot = hasAffliction(engine);
        boolean timed = getNodeBudget() == 0;
        int capacity = (timed ? Config.timeBudgetToSteps(timeBudgetSec) : getNodeBudget()) / stepCostPerNode();
        long salt = mix(engine.state.turnCount * 49999L + engine.state.roundNum * 719L);
        if (!timed && capacity < pool.size()) {
            if (capacity < 2) return;
            pool.subList(capacity, pool.size()).clear();
        }
        Stage[] plan = capacity < 800 ? SHORT_SEARCH : FULL_SEARCH;
        if (plan == FULL_SEARCH || timed) replyDice.prepare(REPLY_SAMPLES, mix(salt + 37781));
        for (int i = 0; i < plan.length; i++) {
            Stage stage = plan[i];
            long stageEnd = timed ? start + (long)((deadline - start) * stage.fraction) : Long.MAX_VALUE;
            int limit = (int)(capacity * stage.fraction);
            sampleStage(engine, team, pool, stage, capacity, limit, stageEnd, salt, i);
            if (i + 1 == plan.length || pool.size() == 1) break;
            pool.sort(BY_VALUE);
            if (pool.size() > stage.survivors) pool.subList(stage.survivors, pool.size()).clear();
        }
        if (timed && pool.size() > 1 && System.nanoTime() < deadline) verify(engine, team, pool, salt);
        pool.sort(BY_VALUE);
        List<Map<String, Object>> summary = new ArrayList<>(Math.min(5, pool.size()));
        for (int i = 0; i < Math.min(5, pool.size()); i++) {
            Candidate c = pool.get(i);
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("kind", c.action.kind);
            if (c.action.actorUid != null) cm.put("actor_uid", c.action.actorUid);
            if (c.action.skillId != null) cm.put("skill_id", c.action.skillId);
            if (c.action.targetUids != null) cm.put("target_uids", c.action.targetUids);
            cm.put("value", Math.round(c.value * 10.0) / 10.0);
            cm.put("prior", Math.round(c.prior * 10.0) / 10.0);
            cm.put("samples", c.rootSamples);
            if (c.rootSamples > 0) {
                cm.put("root_avg", Math.round((c.rootSum / c.rootSamples) * 10.0) / 10.0);
            }
            cm.put("afterstates", c.outcomes.size());
            summary.add(cm);
        }
        topCandidates = summary;
    }

    private void verify(ArenaEngine engine, int team, List<Candidate> pool, long salt) {
        Candidate incumbent = Collections.min(pool, BY_VALUE);
        if (incumbent.rootSamples == 0 || !incumbent.action.equals(best)) return;
        int n = pool.size(), samples = 0;
        double[] adjusted = new double[n];
        // Compare each finalist against the same incumbent under the same dice.
        // The running variance is for the paired difference, not for either action alone.
        double[] meanDifference = new double[n], squaredDeviations = new double[n];
        int base = pool.indexOf(incumbent);
        while (System.nanoTime() < deadline) {
            dice.prepare(8, mix(salt + 914717L + samples));
            for (int k = 0; k < 8; k++) {
                dice.sample = k;
                long scenario = mix(salt + (samples + 800017L) * 0x9e3779b97f4a7c15L);
                for (int j = 0; j < n; j++) {
                    if (System.nanoTime() >= deadline) return;
                    Candidate c = pool.get(j);
                    double gain = simulate(engine, team, c, scenario, 28, deadline, true);
                    adjusted[j] = gain + .35 * c.sampledRoot + .65 * (c.rootSum / c.rootSamples);
                }
                if (System.nanoTime() >= deadline) return;
                samples++;
                double bestMargin = 0;
                best = incumbent.action;
                score = incumbent.value;
                for (int j = 0; j < n; j++) {
                    double diff = adjusted[j] - adjusted[base];
                    double delta = diff - meanDifference[j];
                    meanDifference[j] += delta / samples;
                    squaredDeviations[j] += delta * (diff - meanDifference[j]);
                    if (samples < 8) continue;
                    Candidate c = pool.get(j);
                    double standardError = Math.sqrt(squaredDeviations[j] / ((samples - 1.0) * samples));
                    double margin = .35 * (c.value - incumbent.value)
                            + .65 * (meanDifference[j] - 1.5 * standardError);
                    if (margin > bestMargin) {
                        bestMargin = margin;
                        best = c.action;
                        score = incumbent.value + margin;
                    }
                }
            }
        }
    }

    private void sampleStage(ArenaEngine engine, int team, List<Candidate> pool, Stage stage,
                             int capacity, int limit, long stageEnd, long salt, int stageIndex) {
        boolean timed = stageEnd != Long.MAX_VALUE;
        int horizon = stage.horizon;
        boolean probeReplies = stage.probeReplies;
        int batchCost = (horizon + (probeReplies ? REPLY_WIDTH * REPLY_SAMPLES : 0)) * pool.size();
        for (Candidate candidate : pool) candidate.beginStage();
        int samples = 0;
        do {
            // A small block stratifies short timed searches too. Only a complete
            // comparison of every surviving action may replace the incumbent.
            int passes = Math.clamp((limit - nodes) / batchCost, 1, 32);
            if (timed && System.nanoTime() >= stageEnd) return;
            dice.prepare(passes, mix(salt + stageIndex * 71933L + samples));
            for (int k = 0; k < passes; k++) {
                if (!timed && capacity - nodes < batchCost) return;
                dice.sample = k;
                long scenario = mix(salt + 0x9e3779b97f4a7c15L * (1L + samples + stageIndex * 100003L));
                for (Candidate c : pool) {
                    if (timed && System.nanoTime() >= stageEnd) return;
                    c.sampledGain = simulate(engine, team, c, scenario, horizon, stageEnd, probeReplies);
                }
                if (timed && System.nanoTime() >= stageEnd) return;
                samples++;
                for (Candidate c : pool) c.commitSample(horizon, samples);
                Candidate leader = Collections.min(pool, BY_VALUE);
                best = leader.action;
                score = leader.value;
            }
        } while (limit - nodes >= batchCost);
    }

    private double simulate(ArenaEngine root, int team, Candidate candidate, long scenario, int horizon,
                            long stageEnd, boolean probeReplies) {
        ArenaEngine sim = root.cloneForSearch(scratch);
        sim.rng.reseed(scenario);
        sim.chanceOracle = nativeRoot ? null : dice;
        dice.reset();
        sim.stepLegalForSearch(candidate.action);
        sim.chanceOracle = null;
        nodes++;
        depth = Math.max(depth, 1);

        // Native affliction draws are not represented in an oracle trace. Never
        // reuse a reply or a value for a different forced skill, skip, or bark.
        long trace = nativeRoot ? 0 : dice.trace;
        Afterstate after = trace == 0 ? null : candidate.outcomes.get(trace);
        if (after == null) {
            after = new Afterstate(utility(sim, team));
            if (trace != 0) candidate.outcomes.put(trace, after);
        } else {
            assert after.value == utility(sim, team) : "Distinct afterstates shared a trace";
            cacheHits++;
        }
        candidate.sampledRoot = after.value;
        if (horizon == 1 || sim.state.finished) return 0;

        for (int ply = 1; ply < horizon && !sim.state.finished; ply++) {
            if (stageEnd != Long.MAX_VALUE && System.nanoTime() >= stageEnd) return 0;
            int side = sim.state.activeTeam;
            Action action;
            if (ply == 1 && probeReplies && after.reply != null) {
                assert sim.getLegalActions(side).contains(after.reply);
                action = after.reply;
            } else {
                List<Action> legal = sim.getLegalActions(side);
                if (legal.isEmpty()) break;
                if (legal.size() == 1) action = legal.get(0);
                else if (ply == 1 && probeReplies) {
                    action = chooseReply(sim, side, legal, stageEnd);
                    if (action == null) return 0;
                    after.reply = action;
                } else if (side != team && (scenario & 3) == 0) {
                    // One quarter of the opposing continuations use the original tactical
                    // policy, so a plan cannot rely entirely on the student's habits.
                    action = deepExtender.orderedCandidates(sim, side, 1, null, -1, legal).get(0).action();
                } else action = rolloutMoves(sim, side, 1, legal).get(0).action();
            }
            // Pair future rolls by activation, not ply: a hero keeps their scenario
            // when competing plans merely change who acts first in the round.
            long activation = ((long)action.actorUid.hashCode() << 32) ^ (2L * sim.state.roundNum)
                    ^ (sim.state.lockedActorUid == null ? 0L : 1L);
            sim.rng.reseed(mix(scenario + mix(activation)));
            sim.stepLegalForSearch(action);
            nodes++;
            depth = Math.max(depth, ply + 1);
        }
        return utility(sim, team) - after.value;
    }

    // Compare plausible replies from the side that actually moves next, including a
    // free-action continuation. Probe dice are independent of the subsequent rollout.
    private Action chooseReply(ArenaEngine sim, int side, List<Action> legal, long stageEnd) {
        var moves = rolloutMoves(sim, side, REPLY_WIDTH, legal);
        Action bestReply = moves.get(0).action();
        double bestScore = Double.NEGATIVE_INFINITY;
        long seed = mix(sim.state.turnCount * 73939L + sim.state.roundNum);
        boolean nativeReply = hasAffliction(sim);
        for (var move : moves) {
            double total = .09 * REPLY_SAMPLES * move.score();
            for (int i = 0; i < REPLY_SAMPLES; i++) {
                if (stageEnd != Long.MAX_VALUE && System.nanoTime() >= stageEnd) return null;
                ArenaEngine next = sim.cloneForSearch(scratch);
                next.rng.reseed(mix(seed + i));
                replyDice.reset();
                replyDice.sample = i;
                next.chanceOracle = nativeReply ? null : replyDice;
                next.stepLegalForSearch(move.action());
                total += utility(next, side);
                nodes++;
            }
            if (total > bestScore) {
                bestScore = total;
                bestReply = move.action();
            }
        }
        return bestReply;
    }

    List<CircusSearchBot.ScoredAction> rolloutMoves(ArenaEngine sim, int side, int width, List<Action> legal) {
        return deepExtender instanceof TacticalPolicy p ? p.rankRollout(sim, side, width, legal)
                : deepExtender.orderedCandidates(sim, side, width, null, -1, legal);
    }

    private static boolean hasAffliction(ArenaEngine e) {
        for (var team : e.state.teams) for (var u : team)
            if (u.alive && !u.isCorpse && u.isAfflicted) return true;
        return false;
    }

    private double utility(ArenaEngine sim, int team) {
        if (sim.state.finished) return sim.state.winner == null ? 0 : sim.state.winner == team ? 5500 : -5500;
        double v = .45 * deepExtender.evaluateState(sim, team) + strength(sim, team) - strength(sim, 1-team);
        // Saturation makes conversion safer when ahead and a chance of a comeback valuable when behind.
        float[] x = position.encode(sim);
        double logOdds = 0;
        for (int i = 0; i < x.length; i++) logOdds += x[i] * AstraWeights.W[i];
        return .48 * 5100 * Math.tanh(v / 4600)
                + .52 * 5100 * Math.tanh(.5 * (team == 0 ? logOdds : -logOdds));
    }

    private static double strength(ArenaEngine sim, int team) {
        double s = 0, worstExposure = 0;
        for (UnitState u : sim.state.teams[team]) {
            if (!u.alive || u.isCorpse) continue;
            double hp = u.hp, stress = u.stress;
            for (ActiveDot d : u.dots) {
                double remaining = d.amount * (1 + .55 * (Math.min(3, d.roundsLeft) - 1));
                if (d.kind == Models.DOT_HORROR) stress += remaining;
                else hp += d.kind == Models.DOT_REGEN ? remaining : -remaining;
            }
            hp = Math.max(0, Math.min(u.maxHp, hp));
            double frac = hp / u.maxHp;
            // Distinguish a heal to safety from a one-point heal that a pending tick erases.
            double offense = 0, healing = 0, stun = 0;
            for (SkillDef skill : u.equippedSkillDefs) {
                if (skill == null || !sim.canUseSkill(u, skill) || skill.isTransform) continue;
                if ("enemy".equals(skill.targetTeam)) {
                    offense = Math.max(offense, Math.max(0, 1 + skill.dmgMod) * u.heroDef.dmgMax
                            + .35 * skill.stressDmg + .12 * skill.deathblowBonus);
                    stun = Math.max(stun, skill.stunChance);
                } else healing = Math.max(healing, skill.healMax * (skill.isAoe ? 1.6 : 1));
            }
            double power = 25 * offense + 26 * healing + 1.4 * stun;
            double vulnerable = (1 - frac) * (1 - frac);
            if (u.guardedByUid != null || u.stealthRounds > 0 || u.aegisBlocks > 0) vulnerable *= .60;
            worstExposure = Math.max(worstExposure, vulnerable * (480 + .8 * power));
            s += 1400 + power + 520 * frac + 380 * Math.min(1, hp / 14);
            if (u.stunned) s -= .52 * power;
            s -= stress * 2.8 + Math.max(0, stress - 120) * 2.4;
            if (u.atDeathsDoor) s -= 450 + 4 * u.deathblowResPenalty;
            if (u.stunned) s -= 185;
            if (u.riposteRounds > 0) s += 120;
            for (ActiveBuff b : u.buffs) {
                double w = b.roundsLeft < 0 ? 5.0 : Math.min(2.5, .65 * b.roundsLeft);
                if (b.statId == StatKey.DODGE || b.statId == StatKey.ACC) s += 4 * b.value * w;
                else if (b.statId == StatKey.PROT || b.statId == StatKey.DMG_PCT) s += 440 * b.value * w;
                else if (b.statId == StatKey.STRESS_RES || b.statId == StatKey.CRIT) s += 2 * b.value * w;
            }
        }
        return s - worstExposure;
    }

    /** Latin hypercube for the root. Every event dimension has its own permutation;
     * repeated events on AoE targets use separate columns, never the same die. */
    private static final class StratifiedDice implements ChanceOracle {
        static final int KINDS = EventKind.values().length;
        final double[][] table;
        final int[] count = new int[KINDS];
        long salt, trace;
        int sample;
        StratifiedDice(int maxSamples) { table = new double[KINDS * 4][maxSamples]; }
        void prepare(int size, long seed) {
            salt = seed;
            var rng = new SplittableRandom(seed);
            for (double[] row : table) {
                for (int i = 0; i < size; i++) {
                    int j = rng.nextInt(i + 1);
                    row[i] = row[j];
                    row[j] = (i + rng.nextDouble()) / size;
                }
            }
        }
        void reset() { Arrays.fill(count, 0); trace = 1; }

        // Given the same root and action, oracle results determine the entire afterstate.
        // Widths are fixed by preceding results. Zero disables caching on a long trace.
        private int record(int value, int bits) {
            if (trace != 0) trace = trace > (Long.MAX_VALUE >>> bits) ? 0 : (trace << bits) | value;
            return value;
        }
        double roll(EventKind kind) {
            int k = kind.ordinal(), i = count[k]++;
            return i < 4 ? table[4 * k + i][sample] :
                    (mix(salt + sample * 71537L + k * 71L + i * 5119L) >>> 11) * 0x1.0p-53;
        }
        public boolean bernoulliPct(double p, EventKind k) { return record(100 * roll(k) < p ? 1 : 0, 1) != 0; }
        public int uniformIntInclusive(int lo, int hi, EventKind k) { return lo + uniformInt(hi - lo + 1, k); }
        public int uniformInt(int n, EventKind k) { return record((int)(n * roll(k)), 32 - Integer.numberOfLeadingZeros(n - 1)); }
        public int damageRoll(int lo, int hi, double scale, int hp) {
            int damage = Math.max(1, (int)Math.ceil((lo + (hi - lo) * roll(EventKind.DAMAGE_ROLL)) * scale));
            int max = Math.max(1, (int)Math.ceil(hi * scale));
            return record(damage, 32 - Integer.numberOfLeadingZeros(max));
        }
    }

    @Override public Map<String,Object> getLastSearchStats() {
        if (useReferenceMode) return super.getLastSearchStats();
        Map<String,Object> m = new LinkedHashMap<>();
        m.put("bot_class", "Astra_bot"); m.put("bot_name", name);
        m.put("nodes", nodes); m.put("depth", depth); m.put("tt_hits", cacheHits);
        m.put("nps", elapsedMs > 0.05 ? Math.round(nodes / (elapsedMs / 1000.0)) : 0L);
        m.put("best_score", Math.round(score));
        m.put("elapsed_ms", Math.round(elapsedMs * 10.0) / 10.0);
        m.put("budget_ms", Math.round(timeBudgetSec * 1000)); m.put("step_budget", getNodeBudget());
        m.put("step_cost", stepCostPerNode());
        m.put("legal_count", legalCount);
        if (!topCandidates.isEmpty()) {
            m.put("top_candidates", topCandidates);
        }
        if (best != null) {
            m.put("action_kind", best.kind); m.put("actor_uid", best.actorUid);
            m.put("skill_id", best.skillId); m.put("target_uids", best.targetUids);
        }
        return m;
    }
}
