package com.circus.bot;

import com.circus.engine.ArenaEngine;
import com.circus.engine.Models.*;
import com.circus.engine.StatKey;

import java.util.*;

/**
 * AstraBot Next: standalone general-purpose combat bot extracted from GPT 6.2A's
 * Best-First Minimax search and calibrated unit evaluator.
 */
public final class AstraBotNext extends AbstractBot {
    private static final String CR="crusader", HW="highwayman", BH="bounty_hunter",
        HM="houndmaster", MA="man_at_arms", HE="hellion", LE="leper", FL="flagellant",
        SB="shieldbreaker", AB="abomination", GR="grave_robber", JE="jester",
        OC="occultist", PD="plague_doctor", VE="vestal", AR="arbalest", MU="musketeer", AN="antiquarian";

    private final double timeBudgetSec;

    public AstraBotNext(BotContext ctx) {
        super(ctx);
        this.timeBudgetSec = (ctx != null) ? ctx.effectiveTimeBudget(0.25) : 0.25;
    }

    public AstraBotNext() {
        this(null);
    }

    @Override
    public Action chooseAction(Observation obs, ArenaEngine engine) {
        // Scale 135ms / 26000 nodes cleanly from the 0.25s baseline budget
        double scale = Math.max(0.05, timeBudgetSec / 0.25);
        long budgetNanos = Math.max(10_000_000L, Math.round(135_000_000L * scale));
        int nodeLimit = Math.max(2000, (int) Math.round(26000 * scale));
        long deadline = System.nanoTime() + budgetNanos;
        return new Search(engine, deadline, nodeLimit).choose(engine, obs.legalActions);
    }

    static final class Move {
        final Action first, second;
        final double value;
        Move[] replies;
        ArenaEngine position;
        int visits;
        double backed;
        Move(Action a, Action b, double v) { first=a; second=b; value=backed=v; }
    }

    static final class Search {
        static final double INF=100000, DECAY=.937;
        static final int[] WIDTH={12,9,6,5,5,4,4,4,4,4,3,3,3,3,3,3,3,3,3,3,3,3};
        final long until;
        final int limit;
        int nodes, cached;
        boolean stopped;
        final int[] marks=new int[2], area=new int[2];
        final Move root=new Move(null,null,0);

        Search(ArenaEngine e, long until, int limit) {
            this.until=until; this.limit=limit;
            for(int team=0;team<2;team++) for(UnitState u:e.state.teams[team]) {
                if(!u.alive || u.isCorpse) continue;
                for(SkillDef sk:u.equippedSkillDefs) {
                    if(sk.bonusDmgVsMarked>0) marks[team]++;
                    if(sk.isAoe && sk.isAttack && sk.dmgMod> -1) area[team]++;
                }
            }
        }
        boolean stop() {
            return stopped || (stopped=nodes>=limit || System.nanoTime()>=until);
        }

        Action choose(ArenaEngine e,List<Action> legal) {
            Action best=legal.getFirst();
            for(Action a:legal) if("SKILL".equals(a.kind)) {best=a; break;}
            expand(root,e,legal,0);
            Move[] moves=root.replies;
            if(moves[0]==null) return best;
            best=moves[0].first;
            if(moves[1]==null) return best;

            double score=-INF;
            int side=e.state.activeTeam==0?1:-1;
            int idle=0;
            while(idle<48 && !stop()) {
                int before=nodes;
                descend(root,e,0);
                idle=(nodes==before ? idle+1 : 0);
                if(stopped || Math.abs(root.backed)>1100) break;
            }
            for(Move c:moves) {
                if(c==null) break;
                double q=side*c.backed-89/Math.sqrt(c.visits+.12);
                if(q>score) {score=q;best=c.first;}
            }
            return best;
        }

        void descend(Move m,ArenaEngine e,int ply) {
            if(ply>=WIDTH.length || e.state.finished) { m.visits++; return; }
            if(m.replies==null) {
                expand(m,e,e.getLegalActions(e.state.activeTeam),ply);
                if(stopped || m.replies[0]==null) return;
                m.backed=DECAY*m.replies[0].value+(1-DECAY)*m.value;
                m.visits++;
                return;
            }
            if(m.replies[0]==null) return;
            int sign=e.state.activeTeam==0?1:-1;
            double best=-INF;
            Move pick=m.replies[0];
            double explore=21*Math.sqrt(Math.log(2+m.visits));
            for(Move c:m.replies){
                if(c==null)break;
                double q=sign*c.backed+explore/Math.sqrt(.76+c.visits);
                if(q>best){best=q;pick=c;}
            }
            ArenaEngine child=pick.position;
            if(child==null) {
                child=play(e,pick.first,pick.second);
                if(cached<500) { pick.position=child; cached++; }
            }
            descend(pick,child,ply+1);
            if(stopped)return;
            best=-INF;
            for(Move c:m.replies) {
                if(c==null)break;
                best=Math.max(best, sign*c.backed-(c.visits==0?6:0));
            }
            m.backed=DECAY*sign*best+(1-DECAY)*m.value;
            m.visits++;
        }

        void expand(Move m,ArenaEngine e,List<Action> acts,int ply) {
            Move[] top=m.replies=new Move[WIDTH[ply]];
            int sign=e.state.activeTeam==0 ? 1 : -1;
            for(Action a:acts) {
                if("SURRENDER".equals(a.kind)) continue;
                if((nodes&7)==0 && stop()) return;
                if(ply>=2 && acts.size()>5) {
                    if("MOVE".equals(a.kind) && ply>=4 && a.moveDelta<0) continue;
                    if("PASS".equals(a.kind) && !e.findUnit(a.actorUid).stunned) continue;
                }
                ArenaEngine next=play(e,a,null);
                if(next.state.lockedActorUid!=null && !next.state.finished && "transform".equals(a.skillId)) {
                    for(Action b:next.getLegalActions(next.state.activeTeam)) {
                        if((nodes&7)==0 && stop()) return;
                        if(!"SURRENDER".equals(b.kind)) insert(top,a,b,evaluate(play(next,b,null)),sign);
                    }
                } else insert(top,a,null,evaluate(next),sign);
            }
        }
        static void insert(Move[] top, Action a, Action b, double v, int sign) {
            int i=top.length-1;
            if(top[i]!=null && sign*(v-top[i].value)<=0) return;
            while(i>0 && (top[i-1]==null || sign*(v-top[i-1].value)>0)) {
                top[i]=top[i-1]; i--;
            }
            top[i]=new Move(a,b,v);
        }
        ArenaEngine play(ArenaEngine e,Action a,Action b) {
            nodes++;
            ArenaEngine copy=e.cloneForSearch();
            copy.stepLegalForSearch(a);
            if(b!=null) copy.stepLegalForSearch(b);
            return copy;
        }

        double evaluate(ArenaEngine e) {
            var g=e.state;
            if(g.finished) return g.winner==null ? 0 : g.winner==0 ? 2500 : -2500;
            return team(g,0)-team(g,1)+(g.activeTeam==0 ? 16 : -16);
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
                case BH, MA, HW, SB -> r==4 ? -9 : 0;
                case JE -> r<=2 ? 5 : 0;
                default -> 0;
            };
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
            double hp=u.hp-tick-.8*future;
            double value=123+power+2.05*pos;
            value+=Math.min(u.maxHp,Math.max(0,hp))+1.19*Math.min(14,Math.max(0,hp));
            value+=Math.min(0,hp)*.26+Math.max(0,hp-u.maxHp)*.34;
            if(u.atDeathsDoor) value-=40+Math.min(10,u.deathblowResPenalty*.22);
            else if(u.hp<=tick) value-=10;
            else if(u.hp<9) value-=(9-u.hp)*.5;
            double stress=u.stress+horror;
            value-=stress*.063+Math.max(0,stress-139)*.37+Math.max(0,stress-180)*.58;
            if(u.isAfflicted) value-=10;
            else if(u.isVirtuous) value+=22;
            else value-=Math.min(5,Math.max(0,stress-70)*.16);

            if(ready) value+=pos*.66+switch(u.heroId) {
                case VE -> 46;
                case AB, CR, HM, AN -> 42;
                case JE, MA, PD -> 29;
                default -> 34;
            };
            if(u.stunned) value-=u.actedThisRound?39:12;
            if(u.dazed) value-=4;
            if(u.markedRounds>0) value-=Math.min(20,marks[1-u.team]*6.5)*Math.min(1,u.markedRounds*.65);
            if(u.stealthRounds>0) value+=u.atDeathsDoor ? 20 : 9;
            if(u.guardedByUid!=null) value+=u.atDeathsDoor ? 18 : 6;
            if(u.riposteRounds>0) value+=(6+Math.min(10,area[1-u.team]*2.5))*Math.min(1,u.riposteRounds*.65);
            value+=u.aegisBlocks*9;
            if(u.isBeast) value+=9;
            if(u.heroId.equals(BH) && !u.skillUses.containsKey("hook_and_slice")) value+=11;
            if(u.heroId.equals(JE) && !u.skillUses.containsKey("heroic_end")) value+=30+Math.min(13,7*u.finaleBonusPct);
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
