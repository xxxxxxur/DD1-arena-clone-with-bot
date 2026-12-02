package com.circus.bot;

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
    private final ArenaEngine.SearchScratch scratch = new ArenaEngine.SearchScratch();
    private final boolean useReferenceMode;
    private final AstraPosition position = new AstraPosition();
    private final StratifiedDice dice = new StratifiedDice();
    private int nodes, depth;
    private long deadline;
    private double elapsedMs, score;
    private Action best;

    public AstraBot(BotContext ctx) {
        super(ctx, referenceMode(ctx) || ctx.optionBool("use_deepsets_hybrid", false) ? null : new TacticalPolicy(ctx));
        // Keep the parent's explicit solver/ablation modes available for comparison.
        useReferenceMode = referenceMode(ctx);
    }

    private static boolean referenceMode(BotContext ctx) {
        return ctx.options().containsKey("mode")
                && !"astra".equalsIgnoreCase(ctx.optionString("mode", ""));
    }

    private static final class TacticalPolicy extends CircusSearchBot {
        TacticalPolicy(BotContext ctx) { super(ctx); }

        @Override protected double scoreActionEv(ArenaEngine e, Action a, int side, int threats,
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
                if (!sk.ignoresGuard && !sk.isAoe && t.guardedByUid != null) t = e.findUnit(t.guardedByUid);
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
        final Action action;
        final double prior;
        double value;
        Candidate(CircusSearchBot.ScoredAction a) {
            action = a.action();
            prior = Math.max(-600, Math.min(1800, a.score()));
        }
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
        nodes = depth = 0;
        score = 0;
        List<Action> legal = obs.legalActions;
        best = legal.isEmpty() ? null : legal.get(0);
        deadline = getNodeBudget() > 0 ? Long.MAX_VALUE : start + (long)(Math.max(.001, timeBudgetSec) * 1e9);
        if (legal.size() > 1) {
            List<Candidate> pool = new ArrayList<>();
            for (var a : deepExtender.orderedCandidates(engine, obs.viewerTeam, legal.size(), null, -1, legal)) {
                if (!"SURRENDER".equals(a.action().kind)) pool.add(new Candidate(a));
            }
            if (!pool.isEmpty()) {
                best = pool.get(0).action;
                int capacity = getNodeBudget() > 0 ? getNodeBudget() / stepCostPerNode()
                        : Math.max(400, (int)(timeBudgetSec * 20000));
                long salt = mix(engine.state.turnCount * 49999L + engine.state.roundNum * 719L);
                int[] horizons = {1, 4, 8, 14};
                double[] shares = {.14, .20, .34, .32};
                for (int stage = 0; stage < horizons.length; stage++) {
                    int horizon = horizons[stage];
                    int passes = Math.max(1, Math.min(96, (int)(capacity * shares[stage]) / (horizon * pool.size())));
                    double[] sums = new double[pool.size()];
                    double[] previous = new double[pool.size()];
                    for (int j = 0; j < pool.size(); j++) previous[j] = pool.get(j).value;
                    dice.prepare(passes, mix(salt + stage * 71933L));
                    for (int k = 0; k < passes; k++) {
                        dice.sample = k;
                        // Commit only complete paired batches: a deadline cannot favour the first action.
                        if (getNodeBudget() > 0 && nodes + horizon * pool.size() > capacity) break;
                        long scenario = mix(salt + 0x9e3779b97f4a7c15L * (1L + k + stage * 101L));
                        boolean complete = true;
                        for (int j = 0; j < pool.size(); j++) {
                            if (System.nanoTime() >= deadline) { complete = false; break; }
                            sums[j] += simulate(engine, obs.viewerTeam, pool.get(j).action, scenario, horizon);
                        }
                        if (!complete || System.nanoTime() >= deadline) break;
                        for (int j = 0; j < pool.size(); j++) {
                            Candidate c = pool.get(j);
                            double mean = sums[j] / (k + 1);
                            c.value = stage == 0 ? mean + .055 * c.prior : .22 * previous[j] + .78 * mean;
                        }
                        Candidate leader = Collections.min(pool, BY_VALUE);
                        best = leader.action;
                        score = leader.value;
                    }
                    pool.sort(BY_VALUE);
                    int keep = stage == 0 ? 10 : stage == 1 ? 6 : 3;
                    if (pool.size() > keep) pool.subList(keep, pool.size()).clear();
                    if (System.nanoTime() >= deadline || pool.size() == 1) break;
                }
            }
        }
        elapsedMs = (System.nanoTime() - start) / 1e6;
        return best;
    }

    private double simulate(ArenaEngine root, int team, Action action, long scenario, int horizon) {
        ArenaEngine sim = root.cloneForSearch(scratch);
        // Never consult the live match's RNG stream. Real rules, fresh chance at each ply.
        double halfway = 0;
        for (int ply = 0; ply < horizon && !sim.state.finished; ply++) {
            sim.rng.reseed(mix(scenario + 0x9e3779b97f4a7c15L * ply));
            if (ply > 0) {
                int side = sim.state.activeTeam;
                List<Action> legal = sim.getLegalActions(side);
                if (legal.isEmpty()) break;
                action = deepExtender.orderedCandidates(sim, side, 1, null, -1, legal).get(0).action();
            }
            sim.chanceOracle = ply == 0 ? dice : null;
            if (ply == 0) dice.reset();
            sim.step(action);
            nodes++;
            depth = Math.max(depth, ply + 1);
            if (horizon > 1 && ply + 1 == horizon / 2) halfway = utility(sim, team);
        }
        double end = utility(sim, team);
        return horizon <= 1 || sim.state.finished ? end : .30 * halfway + .70 * end;
    }

    private double utility(ArenaEngine sim, int team) {
        if (sim.state.finished) return sim.state.winner == null ? 0 : sim.state.winner == team ? 5500 : -5500;
        double v = .45 * deepExtender.evaluateState(sim, team) + strength(sim, team) - strength(sim, 1-team);
        // Saturation makes conversion safer when ahead and a chance of a comeback valuable when behind.
        float[] x = position.encode(sim);
        double logOdds = 0;
        for (int i = 0; i < x.length; i++) logOdds += x[i] * AstraWeights.W[i];
        return .27 * 5100 * Math.tanh(v / 5100)
                + .73 * 5100 * Math.tanh(.5 * (team == 0 ? logOdds : -logOdds));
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
                if (skill == null || !skill.canLaunchFrom(u.rank) || skill.isTransform
                    || skill.maxUses > 0 && u.skillUses.getOrDefault(skill.id, 0) >= skill.maxUses) continue;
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
            s += 1000 + power + 420 * frac + 250 * Math.min(1, hp / 14);
            if (u.stunned) s -= .52 * power;
            s -= stress * 2.8 + Math.max(0, stress - 120) * 2.4;
            if (u.atDeathsDoor) s -= 220 + 2 * u.deathblowResPenalty;
            if (u.stunned) s -= 185;
            if (u.riposteRounds > 0) s += 120;
            for (ActiveBuff b : u.buffs) {
                double w = b.roundsLeft < 0 ? 3.0 : Math.min(2.5, .6 * b.roundsLeft);
                if (b.statId == StatKey.DODGE || b.statId == StatKey.ACC) s += 4 * b.value * w;
                else if (b.statId == StatKey.PROT || b.statId == StatKey.DMG_PCT) s += 280 * b.value * w;
            }
        }
        return s - worstExposure;
    }

    /** Latin hypercube for the root. Every event dimension has its own permutation;
     * repeated events on AoE targets use separate columns, never the same die. */
    private static final class StratifiedDice implements ChanceOracle {
        static final int KINDS = EventKind.values().length;
        final double[][] table = new double[KINDS * 4][96];
        final int[] count = new int[KINDS];
        long salt;
        int sample;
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
        void reset() { Arrays.fill(count, 0); }
        double roll(EventKind kind) {
            int k = kind.ordinal(), i = count[k]++;
            return i < 4 ? table[4 * k + i][sample] :
                    (mix(salt + sample * 71537L + k * 71L + i * 5119L) >>> 11) * 0x1.0p-53;
        }
        public boolean bernoulliPct(double p, EventKind k) { return 100 * roll(k) < p; }
        public int uniformIntInclusive(int lo, int hi, EventKind k) { return lo + uniformInt(hi - lo + 1, k); }
        public int uniformInt(int n, EventKind k) { return (int)(n * roll(k)); }
        public int damageRoll(int lo, int hi, double scale, int hp) {
            return Math.max(1, (int)Math.ceil((lo + (hi - lo) * roll(EventKind.DAMAGE_ROLL)) * scale));
        }
    }

    @Override public Map<String,Object> getLastSearchStats() {
        if (useReferenceMode) return super.getLastSearchStats();
        Map<String,Object> m = new LinkedHashMap<>();
        m.put("bot_class", "Astra_bot"); m.put("bot_name", name);
        m.put("nodes", nodes); m.put("depth", depth); m.put("tt_hits", 0);
        m.put("best_score", Math.round(score)); m.put("elapsed_ms", Math.round(elapsedMs));
        m.put("budget_ms", Math.round(timeBudgetSec * 1000)); m.put("step_budget", getNodeBudget());
        m.put("step_cost", stepCostPerNode());
        if (best != null) {
            m.put("action_kind", best.kind); m.put("actor_uid", best.actorUid);
            m.put("skill_id", best.skillId); m.put("target_uids", best.targetUids);
        }
        return m;
    }
}
