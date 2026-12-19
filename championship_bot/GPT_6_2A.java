package championship_bot;

import com.circus.bot.AbstractBot;
import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBot;
import com.circus.championship.DraftState.DraftSnapshot;
import com.circus.engine.ArenaEngine;
import com.circus.engine.GameData;
import com.circus.engine.Models.*;
import com.circus.engine.StatKey;
import java.util.*;

/** 本文件即完整参赛程序。所有对局状态和搜索缓存均局限于一次决策。 */
public class GPT_6_2A extends AbstractBot implements ChampionshipBot {
    public GPT_6_2A(BotContext ctx) { super(ctx); }
    public GPT_6_2A() { super("GPT_6_2A", (String) null); }
    @Override public String getChampionshipId() { return getClass().getName(); }
    @Override public String getTier() { return "Custom"; }
    @Override public String getBpStrategy() { return "custom"; }
    @Override public String getLabelZh() { return getName(); }
    @Override public String getLabelEn() { return getName(); }

    private static final String CR="crusader", HW="highwayman", BH="bounty_hunter",
        HM="houndmaster", MA="man_at_arms", HE="hellion", LE="leper", FL="flagellant",
        SB="shieldbreaker", AB="abomination", GR="grave_robber", JE="jester",
        OC="occultist", PD="plague_doctor", VE="vestal", AR="arbalest", MU="musketeer", AN="antiquarian";

    // 前两手才进入无畏锁。阵容分使用自建阵容互打的相对强度，不是职业单榜。
    private static final List<String> POOL=List.of(AB,CR,BH,VE,HM,JE,AN,LE,AR,HE,GR,SB,HW,FL,MU,OC,MA,PD);
    private static int bit(String id) { return 1<<POOL.indexOf(id); }
    private static int mask(String... ids) {
        int x=0;
        for(String id:ids) x|=bit(id);
        return x;
    }
    // 两个数组均按 POOL 索引：当前对局价值，以及现在自锁的机会成本。
    private static final int[] STRENGTH={65,54,28,24,24,2,10,-64,-32,-44,-45,-3,-48,5,-67,-55,-90,-81};
    private static final int[] RESERVE={116,43,19,74,18,6,28,0,0,0,0,6,0,3,0,0,0,0};
    private static final Map<Integer,Integer> SYNERGY=Map.ofEntries(
        // 补丁下按阵容互打拟合的组合修正；未测组合仍可由基础职业分补全。
        Map.entry(mask(BH,CR,HM,AN),0),
        Map.entry(mask(BH,CR,SB,AN),32),
        Map.entry(mask(AB,CR,HM,AN),46),
        Map.entry(mask(AB,HM,JE,SB),-49),
        Map.entry(mask(BH,CR,AN,VE),-36),
        Map.entry(mask(AB,CR,AN,VE),57),
        Map.entry(mask(AB,BH,CR,VE),61),
        Map.entry(mask(AB,BH,CR,AN),26),
        Map.entry(mask(CR,HM,SB,AN),27),
        Map.entry(mask(AB,BH,HM,VE),26),
        Map.entry(mask(AB,CR,JE,AN),18),
        Map.entry(mask(CR,HM,JE,VE),30),
        Map.entry(mask(AB,BH,AN,VE),17),
        Map.entry(mask(CR,HM,AN,VE),-36),
        Map.entry(mask(BH,CR,HM,VE),15),
        Map.entry(mask(AB,BH,FL,AN),31),
        Map.entry(mask(BH,CR,JE,VE),-12),
        Map.entry(mask(CR,FL,AN,VE),-8),
        Map.entry(mask(CR,FL,HM,AN),29),
        Map.entry(mask(AB,FL,AN,VE),0),
        Map.entry(mask(BH,AR,AN,VE),-60),
        Map.entry(mask(CR,JE,SB,AN),11),
        Map.entry(mask(FL,HM,AN,VE),-36),
        Map.entry(mask(CR,SB,AN,VE),55),
        Map.entry(mask(AB,FL,HM,AN),-16),
        Map.entry(mask(FL,JE,AN,VE),-17),
        Map.entry(mask(AB,BH,AR,VE),13),
        Map.entry(mask(BH,SB,AN,VE),13),
        Map.entry(mask(AB,CR,AR,AN),39),
        Map.entry(mask(BH,CR,FL,VE),-35),
        Map.entry(mask(CR,FL,HM,VE),22),
        Map.entry(mask(JE,SB,AN,VE),-19),
        Map.entry(mask(AB,HM,SB,AN),26),
        Map.entry(mask(BH,HM,SB,VE),57),
        Map.entry(mask(AB,CR,SB,AN),0),
        Map.entry(mask(HM,JE,SB,VE),26),
        Map.entry(mask(HM,JE,AN,VE),-3),
        Map.entry(mask(AB,JE,AN,VE),21),
        Map.entry(mask(AB,JE,SB,AN),-48),
        Map.entry(mask(AB,HM,OC,AN),-4),
        Map.entry(mask(AB,SB,AN,VE),16),
        Map.entry(mask(AB,JE,SB,VE),-17),
        Map.entry(mask(CR,JE,SB,VE),48),
        Map.entry(mask(AB,JE,AR,VE),25),
        Map.entry(mask(HM,SB,AN,VE),-26),
        Map.entry(mask(AB,HM,JE,AN),-4),
        Map.entry(mask(AB,BH,JE,AN),-24),
        Map.entry(mask(AB,HM,AN,VE),26),
        Map.entry(mask(AB,CR,HM,SB),-52),
        Map.entry(mask(AB,HM,JE,VE),-28),
        Map.entry(mask(AB,AR,SB,VE),15),
        Map.entry(mask(AB,BH,CR,SB),-77),
        Map.entry(mask(AB,CR,AR,VE),-60),
        Map.entry(mask(AB,CR,SB,VE),-39),
        Map.entry(mask(AB,BH,SB,AN),-2),
        Map.entry(mask(BH,HM,AN,VE),-29),
        Map.entry(mask(BH,HM,JE,VE),-19),
        Map.entry(mask(BH,HM,AR,VE),-20),
        Map.entry(mask(AB,BH,CR,HM),28),
        Map.entry(mask(CR,JE,AN,VE),33),
        Map.entry(mask(AB,CR,HM,VE),13),
        Map.entry(mask(AB,BH,JE,VE),20)
    );

    private static int lineup(int m, int enemy) {
        int score=SYNERGY.getOrDefault(m,-28);
        for(int x=m;x!=0;x&=x-1) score+=STRENGTH[Integer.numberOfTrailingZeros(x)];
        if((m&mask(CR,VE,AN,AR,FL,OC))==0) score-=12;
        if((m&mask(AB,CR,LE,HE,SB,FL,HW,MA))==0) score-=26;
        if(Integer.bitCount(m&mask(AR,MU,VE,AN,PD))>2) score-=56;
        if((m&bit(LE))!=0 && (enemy&mask(BH,AB,MA,SB,OC))!=0) score-=24;
        if((enemy&mask(AR,MU,OC))!=0 && (m&bit(BH))!=0) score+=14;
        if((enemy&mask(BH,AR,MU))!=0 && (m&bit(CR))!=0) score+=10;
        if((enemy&mask(VE,FL,OC,AN))!=0 && (m&bit(JE))!=0) score+=6;
        return score;
    }

    private record Roster(int heroes, int value) {}
    private static final List<Roster> RESERVES = SYNERGY.keySet().stream()
        .map(heroes -> new Roster(heroes, lineup(heroes,0)))
        .sorted(Comparator.comparingInt(Roster::value).reversed()).toList();

    private static int potential(int core, int blocked) {
        int total = 0, count = 0;
        for (Roster roster : RESERVES) {
            if ((roster.heroes & core) != core || (roster.heroes & blocked) != 0) continue;
            total += roster.value;
            if (++count == 3) break;
        }
        return count == 0 ? -60 : total / count;
    }

    // 给本局 P1/P2 自锁定价时，检查下一局还能应对哪些核心禁用。
    private static int reserveScore(int locked, boolean decider) {
        int total = 0;
        for (String ban : List.of(VE, CR, AN, HM, decider ? BH : AB)) {
            int unavailable = locked | bit(ban);
            for (Roster roster : RESERVES) {
                if ((roster.heroes & unavailable) == 0) { total += roster.value; break; }
            }
        }
        return total / 5;
    }

    @Override public List<String> chooseDraftAction(DraftSnapshot s, int seat, long seed) {
        List<String> legal=s.legalHeroes();
        int mine=0, enemy=0, free=0;
        for(String id:s.myPicks()) mine|=bit(id);
        for(String id:s.enemyPicks()) enemy|=bit(id);
        for(String id:legal) free|=bit(id);
        boolean last=s.seriesGame()==3;
        if(s.step().isBan) {
            int ownLocks = 0, foeLocks = 0;
            for (String id : s.mySelfLocks()) ownLocks |= bit(id);
            for (String id : s.enemySelfLocks()) foeLocks |= bit(id);
            String ban = legal.getFirst();
            double bestMargin = Double.NEGATIVE_INFINITY;
            for (String id : legal) {
                int banned = bit(id);
                if ((foeLocks & banned) != 0) continue;
                double margin = 0;
                for (String other : List.of(AB, VE, CR, HM, JE, AN)) {
                    int otherBan = bit(other);
                    if (((mine | enemy) & otherBan) != 0) otherBan = 0;
                    int unavailable = banned | otherBan;
                    margin += potential(mine, ownLocks | unavailable) - potential(enemy, foeLocks | unavailable);
                }
                // 对称开局时宁可禁自己不会首选的收割手，勿无故拆掉首选体系。
                double baseline = potential(mine, ownLocks | banned);
                margin += baseline * .65;
                if (id.equals(JE)) margin += 8;
                if (margin > bestMargin) {
                    bestMargin = margin;
                    ban = id;
                }
            }
            return List.of(ban);
        }
        if(mine==0) {
            List<String> first = List.of(BH,CR,HM,JE,AN,AB,VE);
            if (last) first = POOL;
            if (s.seriesGame() == 1) {
                // 抢在 B1 前保护咒缚者；其后两局依靠独立自锁池重建控制与续航。
                first = List.of(AB,CR);
            }
            for(String id:first) if(legal.contains(id)) return List.of(id);
        }
        // P2 枚举每一种三人补全方案，给以后还能复用的两人保留价值；P3 重估敌方第二手。
        int locked = mine;
        for (String hero : s.mySelfLocks()) locked |= bit(hero);
        int best=Integer.MIN_VALUE, pick=0;
        boolean two=s.step().requiredCount==2;
        // 第二局禁修女时，优先把古董商人留在 P3：本局能上场，决胜局还可以再用。
        boolean keepRegen=s.seriesGame()==2 && (free&bit(VE))==0 && (free&bit(JE))!=0;
        boolean mustWin=s.seriesGame()==2 && s.seriesScore()[1-seat]==1;
        for(int a=free;a!=0;a&=a-1) {
            int first=Integer.lowestOneBit(a);
            int cost=two||last?0:RESERVE[Integer.numberOfTrailingZeros(first)];
            int rest=(two ? a : free)^first;
            if (!two && !last) {
                int future = reserveScore(locked | first, s.seriesGame() == 2);
                cost = 3 * cost / 4 - future / 2;
            }
            if(!two && keepRegen && first==bit(AN)) cost+=15;
            if (!two && s.seriesGame() == 1 && mine == bit(AB) && (free & bit(BH)) == 0
                    && (free & bit(VE)) != 0 && first == bit(AN)) cost -= 32;
            // 训犬师对位或背水局优先谢幕，避免和对方反复互抬血线。
            if(!two && mine==bit(HM) && first==bit(JE) && (mustWin || enemy==bit(HM))) cost-=17;
            for(int b=rest;b!=0;b&=b-1) {
                int pair=first|Integer.lowestOneBit(b);
                int score=Integer.MIN_VALUE;
                if(two) score=lineup(mine|pair,enemy);
                else for(int c=b&(b-1);c!=0;c&=c-1)
                    score=Math.max(score,lineup(mine|pair|Integer.lowestOneBit(c),enemy)-cost);
                if(score>best) {best=score;pick=two?pair:first;}
            }
        }
        List<String> chosen=new ArrayList<>(2);
        for(String id:legal) if((pick&bit(id))!=0) chosen.add(id);
        return chosen.size()==s.step().requiredCount?chosen:legal.subList(0,s.step().requiredCount);
    }

    private record Kit(String skills, String items) {}
    private static Kit kit(String id) {
        return switch(id) {
            case CR -> new Kit("zealous_accusation stunning_blow holy_lance battle_heal","crushed_hemlock sacred_blade");
            case HW -> new Kit("wicked_slice pistol_shot point_blank_shot duelist_advance","the_finisher parrying_dagger");
            case BH -> new Kit("flashbang come_hither finish_him hook_and_slice","eagle_eye_talisman the_finisher");
            case HM -> new Kit("hounds_rush hounds_harry blackjack lick_wounds","training_whistle the_finisher");
            case MA -> new Kit("crush bellow defender retribution","shield_spike insignia_of_rank");
            case HE -> new Kit("wicked_hack iron_swan breakthru adrenaline_rush","executioner_halberd the_finisher");
            case LE -> new Kit("chop hew solemnity revenge","durable_armlet eagle_eye_talisman");
            case FL -> new Kit("punish rain_of_sorrows exsanguinate redeem","gauntlet_of_absolution spiked_bat");
            case SB -> new Kit("pierce break_guard spearing serpents_sway","graceful_anklet the_finisher");
            case AB -> new Kit("","shattered_padlock clasp_of_the_beast");
            case GR -> new Kit("lunge shadow_fade thrown_dagger poison_dart","cloak_and_dagger well_balanced_stiletto");
            case JE -> new Kit("dirk_stab harvest heroic_end slice_off","reaper_shroud crushed_hemlock");
            case OC -> new Kit("wyrd_reconstruction disruptive_curse stygian_embrace abyssal_artillery","silver_syringe bleeding_skull");
            case PD -> new Kit("noxious_blast plague_grenade incision battlefield_medicine","volatile_concoction the_finisher");
            case VE -> new Kit("judgement dazzling_light divine_grace gods_comfort","tome_of_fury silver_syringe");
            case AR -> new Kit("sniper_shot bola battlefield_bandage flare","piercing_quarrel stabilizing_tiller");
            case MU -> new Kit("aimed_shot buckshot sidearm patch_up","minie_ball iron_sights");
            case AN -> new Kit("festering_vapours cower invigorating_vapours fortifying_vapours","eagle_eye_talisman the_finisher");
            default -> throw new IllegalArgumentException(id);
        };
    }

    private static final List<String> FRONT=List.of(HE,LE,SB,FL,AB,CR,MA,HW,BH,JE,HM,GR,OC,AN,PD,MU,AR,VE);
    @Override public TeamConfig buildLoadout(List<String> heroes, DraftSnapshot s, int seat, long seed) {
        List<String> sorted=new ArrayList<>(heroes);
        sorted.sort(Comparator.comparingInt(FRONT::indexOf));
        // 有修女时破盾者从三号位穿刺，给小丑留谢幕起手位；缺修女时改为二号位。
        if(sorted.containsAll(List.of(SB,AB))) {
            sorted.remove(SB);
            sorted.add(sorted.contains(JE) && sorted.contains(VE) ? 2 : 1,SB);
        }
        if(sorted.containsAll(List.of(AB,CR,AN,VE))) Collections.swap(sorted,2,3);
        if(sorted.containsAll(List.of(AB,HM,JE,VE))) Collections.swap(sorted,1,2);
        if (heroes.containsAll(List.of(AB,BH,HM,VE)) || heroes.containsAll(List.of(CR,JE,AN,VE)))
            Collections.swap(sorted,2,3);
        List<String> foe=s==null ? List.of() : s.enemyPicks();
        boolean pull=foe.contains(BH) || foe.contains(OC) || foe.contains(SB);
        boolean frontStun=foe.contains(HM) && foe.contains(CR);
        boolean disruption=pull || foe.contains(AB) || frontStun;
        // 对方有十字军又缺拉人时，群疗支撑长局；训犬师和古董商人都能收死门。
        boolean attrition=!pull && foe.contains(CR) && sorted.containsAll(List.of(AB,HM,AN,VE));

        boolean armored=foe.contains(CR) || foe.contains(MA) || foe.contains(LE);
        if(sorted.containsAll(List.of(LE,HM,AB,VE))) Collections.swap(sorted,1,2);
        List<HeroLoadout> list=new ArrayList<>();
        for(String id:sorted) {
            Kit k=kit(id);
            // 以阵容实际威胁换装：修女防拉防晕，前排缺收割时给训犬师保留致死率。
            if(id.equals(VE) && pull && foe.contains(HM)) k=new Kit(k.skills, "tome_of_fury exotic_snuff");
            if(id.equals(HM) && !attrition) k=new Kit(k.skills, "training_whistle eagle_eye_talisman");
            if(id.equals(CR) && !armored && !disruption) k=new Kit(k.skills, "writ_of_execution sacred_blade");
            if(id.equals(BH) && !disruption && !armored) k=new Kit(k.skills,"heartseeker the_finisher");
            if(id.equals(AR) && !sorted.contains(VE))
                k=new Kit(k.skills, "piercing_quarrel medic_fullplate");
            List<String> skills=id.equals(AB)
                ? Arrays.stream(GameData.get().heroes.get(id).skills).map(x -> x.id).toList()
                : List.of(k.skills.split(" "));
            list.add(new HeroLoadout(id, skills, List.of(k.items.split(" ")), "ABCD".substring(list.size(),list.size()+1), ""));
        }
        return new TeamConfig("Counterpoint", list);
    }

    @Override public Action chooseAction(Observation observation, ArenaEngine engine) {
        long deadline = System.nanoTime() + 135_000_000L;
        return new Search(engine, deadline, 26000).choose(engine, observation.legalActions);
    }

    private static final class Candidate {
        final Action action;
        double immediate;
        double continuation;
        double score;
        int samples;
        Candidate(Action action) { this.action = action; }
    }

    static final class Search {
        final long until;
        final int limit;
        int nodes;
        final ArenaEngine.SearchScratch evaluationScratch = new ArenaEngine.SearchScratch();
        final ArenaEngine.SearchScratch followScratch = new ArenaEngine.SearchScratch();
        final SplittableRandom sampling = new SplittableRandom();
        final int[] marks = new int[2], area = new int[2];

        Search(ArenaEngine engine, long until, int limit) {
            this.until = until;
            this.limit = limit;
            for (int team = 0; team < 2; team++) {
                for (UnitState unit : engine.state.teams[team]) {
                    if (!unit.alive || unit.isCorpse) continue;
                    for (SkillDef skill : unit.equippedSkillDefs) {
                        if (skill.bonusDmgVsMarked > 0) marks[team]++;
                        if (skill.isAoe && skill.isAttack && skill.dmgMod > -1) area[team]++;
                    }
                }
            }
        }

        boolean expired() {
            return nodes >= limit || System.nanoTime() >= until;
        }

        // 每个场景只用本地生成的骰子。相同种子用于比较不同候选，不读入参的 RNG。
        ArenaEngine sample(ArenaEngine position, Action action, long seed) {
            ArenaEngine world = position.cloneForSearch();
            world.rng.reseed(seed);
            world.stepLegalForSearch(action);
            nodes++;
            return world;
        }

        // 两个工作区分别保存变身与后续出招；只有需要保留到下一步的局面才独立分配。
        ArenaEngine transientSample(ArenaEngine state, Action action, long seed, ArenaEngine.SearchScratch scratch) {
            ArenaEngine copy = state.cloneForSearch(scratch);
            copy.rng.reseed(seed);
            copy.stepLegalForSearch(action);
            nodes++;
            return copy;
        }

        int direction(ArenaEngine state) { return state.state.activeTeam == 0 ? 1 : -1; }

        // 变身不消耗整次行动。只在看到第一段的公开结果后，才比较合法的第二段。
        double immediate(ArenaEngine position, Action action, long seed) {
            ArenaEngine next = transientSample(position, action, seed, evaluationScratch);
            if (!"transform".equals(action.skillId) || next.state.finished || next.state.lockedActorUid == null)
                return evaluate(next);
            int side = direction(next);
            double best = Double.NEGATIVE_INFINITY;
            Action chosen = null;
            long continuationSeed = sampling.nextLong();
            for (Action follow : next.getLegalActions(next.state.activeTeam)) {
                if (expired()) break;
                if ("SURRENDER".equals(follow.kind)) continue;
                double sum = 0;
                for (int i = 0; i < 3; i++)
                    sum += evaluate(transientSample(next, follow, continuationSeed + STRIDE * i, followScratch));
                if (side * sum > best) {
                    best = side * sum;
                    chosen = follow;
                }
            }
            if (chosen == null) return evaluate(next);
            return evaluate(transientSample(next, chosen, sampling.nextLong(), followScratch));
        }

        static final long STRIDE = 0x9e3779b97f4a7c15L;

        // 应手按数个场景的均值选，随后再用独立骰子执行，避免将挑中的好运带入下一层。
        Action reply(ArenaEngine position, long seed) {
            int side = direction(position);
            double best = Double.NEGATIVE_INFINITY;
            Action chosen = null;
            for (Action action : position.getLegalActions(position.state.activeTeam)) {
                if (expired()) break;
                if ("SURRENDER".equals(action.kind)) continue;
                double sum = 0;
                for (int i = 0; i < 4; i++)
                    sum += immediate(position, action, seed + STRIDE * i);
                if (side * sum > best) {
                    chosen = action;
                    best = side * sum;
                }
            }
            return chosen;
        }

        // 执行一个完整行动。变身之后只读已发生的局面，再选第二段，且重新掷骰。
        ArenaEngine sampleTurn(ArenaEngine parent, Action action, long roll,
                               long followPolicySeed, long followRoll) {
            ArenaEngine world = sample(parent, action, roll);
            if (!"transform".equals(action.skillId) || world.state.finished || world.state.lockedActorUid == null)
                return world;
            Action follow = reply(world, followPolicySeed);
            if (follow == null || expired()) return null;
            return sample(world, follow, followRoll);
        }

        Action choose(ArenaEngine engine, List<Action> legal) {
            List<Candidate> candidates = new ArrayList<>();
            for (Action action : legal)
                if (!"SURRENDER".equals(action.kind)) candidates.add(new Candidate(action));
            if (candidates.isEmpty()) return legal.getFirst();
            if (candidates.size() == 1) return candidates.getFirst().action;
            int side = direction(engine);
            Action best = candidates.getFirst().action;
            for (Candidate candidate : candidates)
                if ("SKILL".equals(candidate.action.kind)) { best = candidate.action; break; }

            // 全动作先比较一手期望；各候选只比较完整采样轮次。
            for (int round = 0; round < 16; round++) {
                long seed = sampling.nextLong();
                double highest = Double.NEGATIVE_INFINITY;
                Action leader = best;
                for (Candidate candidate : candidates) {
                    if (expired()) return best;
                    candidate.immediate += side * immediate(engine, candidate.action, seed);
                    candidate.samples++;
                    if (candidate.immediate > highest) {
                        highest = candidate.immediate;
                        leader = candidate.action;
                    }
                }
                best = leader;
            }
            candidates.sort(Comparator.comparingDouble((Candidate c) -> c.immediate).reversed());
            List<Candidate> finalists = candidates.subList(0, Math.min(10, candidates.size()));
            for (int batch = 0; batch < 4; batch++) {
                long seed = sampling.nextLong();
                for (Candidate candidate : finalists) {
                    for (int i = 0; i < 12; i++) {
                        if (expired()) return best;
                        candidate.immediate += side * immediate(engine, candidate.action, seed + STRIDE * i);
                        candidate.samples++;
                    }
                }
                finalists.sort(Comparator.comparingDouble((Candidate c) -> c.immediate).reversed());
                best = finalists.getFirst().action;
                finalists = finalists.subList(0, Math.min(finalists.size(), 8 - batch));
            }
            List<Candidate> shortlist = finalists;
            for (int round = 1; round <= 20; round++) {
                long rootSeed = sampling.nextLong();
                long policySeed = sampling.nextLong();
                long executionSeed = sampling.nextLong();
                double highest = Double.NEGATIVE_INFINITY;
                Action leader = best;
                for (Candidate candidate : shortlist) {
                    ArenaEngine world = sampleTurn(engine, candidate.action, rootSeed,
                            policySeed - STRIDE, executionSeed - STRIDE);
                    if (world == null) return best;
                    // 后续局势只回传相对第一步的变化：第一步本身已用更多样本估值。
                    double afterRoot = evaluate(world);
                    double weighted = 0, weight = 0;
                    for (int ply = 0; ply < 3; ply++) {
                        if (!world.state.finished) {
                            Action next = reply(world, policySeed + STRIDE * ply);
                            if (next == null || expired()) return best;
                            world = sampleTurn(world, next, executionSeed + STRIDE * ply,
                                    ~policySeed + STRIDE * ply, ~executionSeed + STRIDE * ply);
                            if (world == null) return best;
                        }
                        weighted += (ply + 1) * evaluate(world);
                        weight += ply + 1;
                    }
                    candidate.continuation += side * (weighted / weight - afterRoot);
                    double score = candidate.immediate / candidate.samples + .77 * candidate.continuation / (round + 2);
                    candidate.score = score;
                    if (score > highest) { highest = score; leader = candidate.action; }
                }
                best = leader;
                if (round == 4 || round == 8) {
                    shortlist.sort(Comparator.comparingDouble((Candidate c) -> c.score).reversed());
                    shortlist = shortlist.subList(0, Math.min(shortlist.size(), round == 4 ? 3 : 2));
                }
            }
            return best;
        }

        double evaluate(ArenaEngine e) {
            var g=e.state;
            if(g.finished) return g.winner==null ? 0 : g.winner==0 ? 220 : -220;
            double advantage = team(g,0) - team(g,1) + (g.activeTeam == 0 ? 13 : -13);
            // 把局面优势映射成有界效用：领先时不为少量额外伤害冒翻盘风险。
            return 220 * Math.tanh(advantage / 170.0);
        }
        double team(GameState g,int t) {
            double val=0;
            var team=g.teams[t];
            for(int i=0;i<team.size();i++) {
                UnitState u=team.get(i);
                if(!u.alive || u.isCorpse) continue;
                val+=unit(u);
            }
            return val;
        }
        // 本地自博弈校准；同一单位的剩余行动和下回合眩晕分别估值，避免重复扣分。
        static final int HORROR=2, REGEN=3;
        double unit(UnitState u) {
            int r=u.rank;
            boolean ready=!u.actedThisRound && !u.stunned;
            double power=switch(u.heroId) {
                case AB -> 23;
                case HM -> 11;
                case CR, BH, VE -> 8;
                case AN, SB -> 5;
                case JE, LE, PD, MA -> -5;
                default -> 0;
            };
            double pos=switch(u.heroId) {
                case AR, MU -> r<3 ? -12 : 0;
                case VE -> r==1 ? -17 : r==2 ? -5 : r==4 ? 5 : 0;
                case PD -> r==1 ? -15 : r==2 ? -8 : 0;
                case AN -> r<3 ? -5 : 0;
                case CR -> r>2 ? -5 : 0;
                case FL, LE, HE -> r>2 ? -14 : 0;
                case AB -> r==4 ? -12 : r==3 ? -4 : 0;
                case BH -> r==4 ? -14 : 0;
                case HM -> r==1 ? -4 : 0;
                case MA, HW, SB -> r==4 ? -9 : 0;
                case JE -> r<=2 ? 5 : 0;
                default -> 0;
            };
            // 首跳在该英雄行动时结算；后续伤害可能被净化，不能简单看总量。
            double future=0,horror=0;
            int tick=0;
            for(int i=0;i<u.dots.size();i++) {
                ActiveDot d=u.dots.get(i);
                int n=d.roundsLeft;
                double extra=n==1?0:n==2?.66:n==3?1.10:n==4?1.45:n==5?1.72:2.45;
                if(d.kind==HORROR) horror+=d.amount*(1+extra);
                else {
                    int amount=d.kind==REGEN?-d.amount:d.amount;
                    tick+=amount; future+=amount*extra;
                }
            }
            double hp=u.hp-tick-.93*future;
            double value=111+power+2.05*pos;
            value+=Math.min(u.maxHp,Math.max(0,hp))+1.53*Math.min(14,Math.max(0,hp));
            value+=Math.min(0,hp)*.26+Math.max(0,hp-u.maxHp)*.34;
            // 死门后的直伤可能致死；持续伤害只能压低生命，不能直接计为击杀。
            if(u.atDeathsDoor) value-=27+Math.min(10,u.deathblowResPenalty*.22);
            else if(u.hp<=tick) value-=10;
            else if(u.hp<9) value-=(9-u.hp)*.5;
            double stress=u.stress+horror;
            value-=stress*.22+Math.max(0,stress-125)*.51+Math.max(0,stress-180)*.39;
            if(u.isAfflicted) value-=10;
            else if(u.isVirtuous) value+=22;
            else value-=Math.min(5,Math.max(0,stress-70)*.16);

            if(ready) value+=pos*.66-8+switch(u.heroId) {
                case VE -> 46;
                case AB, CR, HM, AN -> 42;
                case JE, MA, PD -> 29;
                default -> 34;
            };
            if(u.stunned) value-=u.actedThisRound?33:6;
            if(u.dazed) value-=10;
            if(u.markedRounds>0) value-=Math.min(20,marks[1-u.team]*6.5)*Math.min(1,u.markedRounds*.65);
            if(u.stealthRounds>0) value+=u.atDeathsDoor ? 20 : 9;
            if(u.guardedByUid!=null) value+=u.atDeathsDoor ? 18 : 6;
            if(u.riposteRounds>0) value+=(6+Math.min(10,area[1-u.team]*2.5))*Math.min(1,u.riposteRounds*.65);
            value+=u.aegisBlocks*15;
            if(u.isBeast) value+=4;
            if(u.heroId.equals(BH) && !u.skillUses.containsKey("hook_and_slice")) value+=11;
            if(u.heroId.equals(JE) && !u.skillUses.containsKey("heroic_end")) value+=20+Math.min(13,7*u.finaleBonusPct);
            for(int i=0;i<u.buffs.size();i++) {
                ActiveBuff b=u.buffs.get(i);
                if(b.source!=null && (b.source.startsWith("trinket:") || b.source.equals("round1_second_dodge"))) continue;
                double w=switch(b.statId) {
                    case StatKey.PROT -> 22;
                    case StatKey.DODGE -> .26;
                    case StatKey.ACC -> .23;
                    case StatKey.CRIT -> .32;
                    case StatKey.DMG_PCT -> 16;
                    case StatKey.STRESS_RES -> .08;
                    case StatKey.DEATHBLOW_RES -> .18;
                    case StatKey.STUN_RES -> .075;
                    case StatKey.HEAL_DONE_PCT -> 8;
                    case StatKey.RAKE_DMG_PCT -> 14;
                    default -> 0;
                };
                value+=.53*w*b.value*(b.roundsLeft<0?1.35:Math.min(1,.37*b.roundsLeft));
            }
            return Math.max(14,value);
        }
    }
}
