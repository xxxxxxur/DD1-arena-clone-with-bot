package championship_bot;

import com.circus.bot.AbstractBot;
import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBot;
import com.circus.championship.DraftState.Step;
import com.circus.championship.DraftState.DraftSnapshot;
import com.circus.engine.ArenaEngine;
import com.circus.engine.Models;
import com.circus.engine.Models.*;
import com.circus.engine.StatKey;

import java.util.*;

public class GPT_luna_next extends AbstractBot implements ChampionshipBot {
    private static final int HEAL = 1, STUN = 2, MARK = 4, MARK_HIT = 8;
    private static final int STRESS = 16, BUFF = 32, BACK = 64, GUARD = 128;

    // Rank preferences are ordered from the front slot to the back slot.
    // Power and pair bonuses are calibrated against fixed-team league games.
    private record Plan(String id, String skills, String items, int[] ranks, double power, int tags) {}
    private static final Plan[] PLANS = {
        new Plan("crusader", "zealous_accusation stunning_blow bulwark_of_faith battle_heal", "writ_of_execution battle_scarred_helm", new int[]{10,10,2,1}, 9.0, HEAL|STUN|BUFF|STRESS),
        new Plan("highwayman", "wicked_slice pistol_shot duelist_advance point_blank_shot", "grim_bandana eagle_eye_talisman", new int[]{8,10,9,5}, 8.0, BACK),
        new Plan("bounty_hunter", "collect_bounty finish_him come_hither hook_and_slice", "heartseeker eagle_eye_talisman", new int[]{8,10,10,7}, 8.5, MARK|MARK_HIT|STRESS|BACK),
        new Plan("houndmaster", "hounds_rush hounds_harry guard_dog howl", "training_whistle eagle_eye_talisman", new int[]{4,8,10,10}, 11.5, MARK_HIT|STRESS|GUARD|BACK),
        new Plan("man_at_arms", "crush bellow command bolster", "insignia_of_rank protector_kite", new int[]{8,10,10,8}, 9.4, BUFF|STRESS),
        new Plan("hellion", "wicked_hack iron_swan breakthru adrenaline_rush", "executioner_halberd eagle_eye_talisman", new int[]{12,9,5,3}, 8.2, BACK),
        new Plan("leper", "chop hew revenge solemnity", "durable_armlet gladiator_mask", new int[]{11,9,-4,-10}, 8.8, BUFF),
        new Plan("flagellant", "punish rain_of_sorrows reclaim redeem", "crown_of_thorns gauntlet_of_absolution", new int[]{10,10,-2,-6}, 11.0, HEAL|STRESS|BACK),
        new Plan("shieldbreaker", "pierce break_guard adders_kiss serpents_sway", "fang_talisman the_finisher", new int[]{9,11,10,6}, 9.4, BACK|GUARD),
        new Plan("abomination", "transform manacles vomit absolution rake rage slam", "shattered_padlock eagle_eye_talisman", new int[]{9,11,10,-3}, 11.5, STUN|STRESS),
        new Plan("grave_robber", "lunge pick shadow_fade thrown_dagger", "well_balanced_stiletto cloak_and_dagger", new int[]{7,9,11,10}, 8.5, BACK),
        new Plan("jester", "battle_ballad solo heroic_end inspiring_tune", "reaper_shroud well_tuned_lute", new int[]{8,8,11,10}, 8.5, BUFF|STRESS|BACK),
        new Plan("occultist", "weakening_curse disruptive_curse wyrd_reconstruction abyssal_artillery", "calling_saltes bleeding_skull", new int[]{7,8,10,11}, 8.0, HEAL|MARK|STRESS|BACK),
        new Plan("plague_doctor", "noxious_blast plague_grenade battlefield_medicine blinding_gas", "volatile_concoction hazard_mask", new int[]{3,6,10,11}, 9.2, HEAL|STRESS|BACK),
        new Plan("vestal", "dazzling_light divine_grace gods_comfort judgement", "idol_of_purity tome_of_fury", new int[]{4,7,11,12}, 10.8, HEAL|STUN|BACK),
        new Plan("arbalest", "sniper_shot sniper_mark battlefield_bandage flare", "piercing_quarrel stabilizing_tiller", new int[]{2,5,10,12}, 8.0, HEAL|MARK|MARK_HIT|BACK),
        new Plan("musketeer", "aimed_shot call_the_shot patch_up skeet_shot", "minie_ball iron_sights", new int[]{2,5,10,12}, 8.5, HEAL|MARK|MARK_HIT|BUFF|BACK),
        new Plan("antiquarian", "festering_vapours fortifying_vapours invigorating_vapours flashpowder", "impossible_glyph black_diamond_mirror", new int[]{5,8,11,12}, 10.4, HEAL|BUFF|STRESS|BACK)
    };

    private static int index(String id) {
        for (int i = 0; i < PLANS.length; i++) if (PLANS[i].id.equals(id)) return i;
        return -1;
    }

    private static int mask(Collection<String> heroes) {
        int result = 0;
        for (String hero : heroes) {
            int i = index(hero);
            if (i >= 0) result |= 1 << i;
        }
        return result;
    }

    private static final int ACCURACY_SUPPORT = mask(List.of("man_at_arms", "jester", "musketeer"));
    private static final int STRESS_SUPPORT = mask(List.of("houndmaster", "jester", "musketeer", "crusader"));
    private static final int CLEANSE_SUPPORT = mask(List.of("arbalest"));
    private static final int GUARD_BREAKER = mask(List.of("shieldbreaker", "abomination"));
    private static final int STUN_THREATS = mask(List.of("crusader", "abomination", "vestal"));
    private static final int STRESS_THREATS = mask(List.of(
            "houndmaster", "abomination", "flagellant", "plague_doctor", "antiquarian", "occultist"));
    private static final int DODGE_THREAT = mask(List.of("antiquarian", "grave_robber"));
    private static final int GUARD_THREATS = mask(List.of("man_at_arms", "houndmaster"));

    private record Lineup(int mask, double score, int tags) {}

    private static int rearSafety(int hero) {
        return switch (PLANS[hero].id) {
            case "vestal" -> 4;
            case "plague_doctor", "occultist" -> 3;
            case "antiquarian" -> 2;
            case "houndmaster", "arbalest", "musketeer" -> 1;
            default -> 0;
        };
    }

    private static void orderSearch(int[] heroes, int used, int rank, int[] order,
                                    int[] bestOrder, double score, int safety, double[] best) {
        if (rank == 4) {
            if (score > best[0] || (score == best[0] && safety > best[1])) {
                best[0] = score;
                best[1] = safety;
                System.arraycopy(order, 0, bestOrder, 0, 4);
            }
            return;
        }
        for (int j = 0; j < 4; j++) {
            if ((used & (1 << j)) != 0) continue;
            int hero = heroes[j];
            order[rank] = hero;
            orderSearch(heroes, used | (1 << j), rank + 1, order, bestOrder,
                    score + PLANS[hero].ranks[rank], safety + rank * rearSafety(hero), best);
        }
    }

    private static int[] bestOrder(int[] heroes, double[] score) {
        // Pick order must not change the formation when rank scores tie.
        int[] sortedHeroes = heroes.clone();
        Arrays.sort(sortedHeroes);
        int[] result = new int[4];
        double[] best = {-1e9, -1e9};
        orderSearch(sortedHeroes, 0, 0, new int[4], result, 0, 0, best);
        score[0] = best[0];
        return result;
    }

    private static class Lineups {
        static final List<Lineup> ALL = create();
        static List<Lineup> create() {
            List<Lineup> result = new ArrayList<>();
            for (int a = 0; a < PLANS.length; a++)
                for (int b = a + 1; b < PLANS.length; b++)
                    for (int c = b + 1; c < PLANS.length; c++)
                        for (int d = c + 1; d < PLANS.length; d++) {
                            int[] heroes = {a, b, c, d};
                            double[] position = new double[1];
                            bestOrder(heroes, position);
                            int tags = PLANS[a].tags | PLANS[b].tags | PLANS[c].tags | PLANS[d].tags;
                            int heals = 0, stuns = 0, backs = 0, marks = 0, hits = 0, buffs = 0, pressure = 0;
                            double score = position[0] * 0.48;
                            for (int h : heroes) {
                                Plan p = PLANS[h];
                                score += p.power;
                                if ((p.tags & HEAL) != 0) heals++;
                                if ((p.tags & STUN) != 0) stuns++;
                                if ((p.tags & BACK) != 0) backs++;
                                if ((p.tags & MARK) != 0) marks++;
                                if ((p.tags & MARK_HIT) != 0) hits++;
                                if ((p.tags & BUFF) != 0) buffs++;
                                if ((p.tags & STRESS) != 0) pressure++;
                            }
                            score += heals == 0 ? -5 : heals == 1 ? 2 : heals == 2 ? 3.5 : 3;
                            score += Math.min(stuns, 2) * 2.5 + Math.max(0, stuns - 2) * 0.8;
                            score += Math.min(backs, 3) * 0.9;
                            score += pressure == 0 ? 0 : pressure == 1 ? 1 : pressure == 2 ? 3.5 : 4.5;
                            if (heals > 0 && stuns > 0) score += 1.0;
                            score += marks > 0 ? Math.min(hits, 2) : 0;
                            score += Math.min(buffs, 2) * 1.4;
                            int mask = (1 << a) | (1 << b) | (1 << c) | (1 << d);
                            score += pairBonus(mask);
                            result.add(new Lineup(mask, score, tags));
                        }
            result.sort(Comparator.comparingDouble(Lineup::score).reversed());
            return result;
        }
    }

    private static boolean pair(int heroes, String first, String second) {
        int pair = (1 << index(first)) | (1 << index(second));
        return (heroes & pair) == pair;
    }

    private static double pairBonus(int heroes) {
        double score = 0;
        if (pair(heroes, "flagellant", "man_at_arms")) score += 1.5;
        if (pair(heroes, "abomination", "flagellant")) score += 2.0;
        if (pair(heroes, "houndmaster", "vestal")) score += 0.8;
        if (pair(heroes, "crusader", "houndmaster")) score += 0.6;
        if (pair(heroes, "flagellant", "antiquarian")) score += 0.6;
        if (pair(heroes, "abomination", "houndmaster")
                && (heroes & (1 << index("flagellant"))) != 0) score += 0.8;
        if (pair(heroes, "shieldbreaker", "man_at_arms")) score -= 0.9;
        if (pair(heroes, "plague_doctor", "antiquarian")) score -= 0.6;
        if (pair(heroes, "houndmaster", "shieldbreaker")) score -= 0.5;
        return score;
    }

    public GPT_luna_next(BotContext ctx) { super(ctx); }
    public GPT_luna_next() { super("GPT_luna_next", (String) null); }
    @Override public String getChampionshipId() { return getClass().getName(); }
    @Override public String getTier() { return "Custom"; }
    @Override public String getBpStrategy() { return "custom"; }
    @Override public String getLabelZh() { return getName(); }
    @Override public String getLabelEn() { return getName(); }

    private static double matchup(Lineup team, int enemy) {
        double score = team.score;
        if ((enemy & (1 << index("leper"))) != 0 && (team.tags & STUN) != 0) score += 0.7;
        if ((enemy & ((1 << index("shieldbreaker")) | (1 << index("highwayman")))) != 0
                && (team.tags & GUARD) != 0) score -= 0.8;
        if ((enemy & ((1 << index("vestal")) | (1 << index("antiquarian")))) != 0
                && (team.tags & STRESS) != 0) score += 0.6;
        if ((enemy & DODGE_THREAT) != 0)
            score += (team.mask & ACCURACY_SUPPORT) != 0 ? 1.4 : -0.5;
        if ((enemy & STUN_THREATS) != 0 && (team.mask & CLEANSE_SUPPORT) != 0) score += 1.1;
        if ((enemy & GUARD_THREATS) != 0 && (team.mask & GUARD_BREAKER) != 0) score += 0.8;
        int stressThreats = Integer.bitCount(enemy & STRESS_THREATS);
        if (stressThreats > 0 && (team.mask & STRESS_SUPPORT) != 0)
            score += Math.min(2, stressThreats) * 0.8;
        return score;
    }

    private static List<String> firstPick(int legal, int excluded, int enemy) {
        int size = PLANS.length;
        double[][] bestAfterBan = new double[size][size];
        for (double[] row : bestAfterBan) Arrays.fill(row, -1e9);
        for (Lineup team : Lineups.ALL) {
            if ((team.mask & excluded) != 0) continue;
            double score = matchup(team, enemy);
            for (int pick = 0; pick < size; pick++) {
                if ((team.mask & legal & (1 << pick)) == 0) continue;
                for (int ban = 0; ban < size; ban++) {
                    if ((legal & (1 << ban)) == 0 || (team.mask & (1 << ban)) != 0) continue;
                    bestAfterBan[pick][ban] = Math.max(bestAfterBan[pick][ban], score);
                }
            }
        }
        int choice = Integer.numberOfTrailingZeros(legal);
        double best = -1e9;
        for (int pick = 0; pick < size; pick++) {
            if ((legal & (1 << pick)) == 0) continue;
            double worst = 1e9;
            double sum = 0;
            int count = 0;
            for (int ban = 0; ban < size; ban++) {
                if (ban == pick || (legal & (1 << ban)) == 0) continue;
                double score = bestAfterBan[pick][ban];
                worst = Math.min(worst, score);
                sum += score;
                count++;
            }
            if (count == 0) continue;
            double score = 0.65 * worst + 0.35 * sum / count;
            if (score > best) { best = score; choice = pick; }
        }
        return List.of(PLANS[choice].id);
    }

    @Override
    public List<String> chooseDraftAction(DraftSnapshot snapshot, int seat, long seed) {
        int mine = mask(snapshot.myPicks());
        int enemy = mask(snapshot.enemyPicks());
        int legal = mask(snapshot.legalHeroes());
        int excluded = mask(snapshot.effectiveBans()) | mask(snapshot.mySelfLocks());
        int enemyExcluded = mask(snapshot.effectiveBans()) | mask(snapshot.enemySelfLocks());
        if (snapshot.step() == Step.P1 && legal != 0)
            return firstPick(legal, excluded, enemy);
        if (snapshot.step().isBan) {
            double[] enemyBestWithout = new double[PLANS.length];
            double[] ownBestWithout = new double[PLANS.length];
            Arrays.fill(enemyBestWithout, -1e9);
            Arrays.fill(ownBestWithout, -1e9);
            for (Lineup team : Lineups.ALL) {
                boolean enemyPossible = (team.mask & enemy) == enemy && (team.mask & enemyExcluded) == 0;
                boolean ownPossible = (team.mask & mine) == mine && (team.mask & excluded) == 0;
                if (!enemyPossible && !ownPossible) continue;
                for (int i = 0; i < PLANS.length; i++) {
                    if ((team.mask & (1 << i)) != 0) continue;
                    if (enemyPossible) enemyBestWithout[i] = Math.max(enemyBestWithout[i], matchup(team, mine));
                    if (ownPossible) ownBestWithout[i] = Math.max(ownBestWithout[i], matchup(team, enemy));
                }
            }
            String choice = snapshot.legalHeroes().get(0);
            double best = -1e9;
            for (String id : snapshot.legalHeroes()) {
                int i = index(id);
                if (i < 0) continue;
                // When both sides lose the same amount, prefer the ban that
                // actually removes the stronger opposing options.
                double value = ownBestWithout[i] - 1.12 * enemyBestWithout[i];
                if (value > best) { best = value; choice = id; }
            }
            return List.of(choice);
        }

        int need = snapshot.step().requiredCount;
        double best = -1e9;
        int chosenMask = 0;
        for (Lineup team : Lineups.ALL) {
            if ((team.mask & mine) != mine || (team.mask & excluded) != 0) continue;
            int available = team.mask & legal & ~mine;
            if (Integer.bitCount(available) < need) continue;
            double value = matchup(team, enemy);
            if (need == 2) {
                if (Integer.bitCount(available) != 2) continue;
                if (value > best) { best = value; chosenMask = available; }
            } else {
                for (int i = 0; i < PLANS.length; i++) {
                    if ((available & (1 << i)) == 0) continue;
                    double score = value;
                    if (score > best) { best = score; chosenMask = 1 << i; }
                }
            }
        }
        List<String> chosen = new ArrayList<>();
        for (String id : snapshot.legalHeroes()) {
            int i = index(id);
            if (i >= 0 && (chosenMask & (1 << i)) != 0 && chosen.size() < need) chosen.add(id);
        }
        for (String id : snapshot.legalHeroes())
            if (chosen.size() < need && !chosen.contains(id)) chosen.add(id);
        return chosen;
    }

    @Override
    public TeamConfig buildLoadout(List<String> pickedHeroes, DraftSnapshot snapshot, int seat, long seed) {
        int[] heroes = pickedHeroes.stream().mapToInt(GPT_luna_next::index).toArray();
        int team = mask(pickedHeroes);
        double[] score = new double[1];
        int[] order = bestOrder(heroes, score);
        List<HeroLoadout> loadouts = new ArrayList<>();
        for (int rank = 0; rank < 4; rank++) {
            Plan plan = PLANS[order[rank]];
            List<String> skills = skillsFor(plan, rank + 1);
            if ("flagellant".equals(plan.id)
                    && (team & mask(List.of("vestal", "antiquarian", "crusader"))) != 0)
                Collections.replaceAll(skills, "reclaim", "exsanguinate");
            loadouts.add(new HeroLoadout(plan.id, skills,
                    List.of(plan.items.split(" ")), String.valueOf((char)('A' + rank)), ""));
        }
        TeamConfig config = new TeamConfig(getName(), loadouts);
        String error = ArenaEngine.validateTeamConfig(config);
        if (error != null) throw new IllegalStateException(error);
        return config;
    }

    private static List<String> skillsFor(Plan plan, int rank) {
        List<String> skills = new ArrayList<>(List.of(plan.skills.split(" ")));
        if ("crusader".equals(plan.id) && rank >= 3)
            Collections.replaceAll(skills, "zealous_accusation", "holy_lance");
        if ("houndmaster".equals(plan.id) && rank <= 2)
            Collections.replaceAll(skills, "howl", "blackjack");
        if ("man_at_arms".equals(plan.id) && rank >= 3)
            Collections.replaceAll(skills, "crush", "rampart");
        if ("vestal".equals(plan.id) && rank <= 2) {
            Collections.replaceAll(skills, "judgement", "mace_bash");
            if (rank == 1) Collections.replaceAll(skills, "gods_comfort", "gods_hand");
        }
        if ("plague_doctor".equals(plan.id) && rank <= 2) {
            Collections.replaceAll(skills, "blinding_gas", "incision");
            if (rank == 1) Collections.replaceAll(skills, "noxious_blast", "emboldening_vapours");
        }
        if ("arbalest".equals(plan.id) && rank <= 2)
            Collections.replaceAll(skills, "sniper_mark", "bola");
        if ("musketeer".equals(plan.id) && rank <= 2)
            Collections.replaceAll(skills, "call_the_shot", "buckshot");
        return skills;
    }

    private static final long SEARCH_NANOS = 155_000_000L;

    private static long mix(long value) {
        value = (value ^ (value >>> 30)) * 0xbf58476d1ce4e5b9L;
        value = (value ^ (value >>> 27)) * 0x94d049bb133111ebL;
        return value ^ (value >>> 31);
    }

    private static double buffValue(ActiveBuff buff) {
        double v = buff.value;
        double value = switch (buff.statId) {
            case StatKey.DODGE -> v * 0.24;
            case StatKey.PROT -> v * 32;
            case StatKey.ACC -> v * 0.21;
            case StatKey.CRIT -> v * 0.20;
            case StatKey.DMG_PCT -> v * 14;
            case StatKey.DAMAGE_TAKEN_PCT -> -v * 22;
            case StatKey.STRESS_RES -> v * 0.055;
            case StatKey.STRESS_DMG_PCT -> v * 4;
            case StatKey.HEAL_DONE_PCT, StatKey.HEAL_RECV_PCT -> v * 7;
            case StatKey.STUN_RES, StatKey.DEBUFF_RES, StatKey.BLEED_RES, StatKey.BLIGHT_RES -> v * 0.035;
            case StatKey.STUN_CHANCE, StatKey.BLEED_CHANCE, StatKey.BLIGHT_CHANCE -> v * 0.04;
            case StatKey.CRITS_RECEIVED -> -v * 0.12;
            case StatKey.RAKE_DMG_PCT, StatKey.FINALE_DAMAGE -> v * 7;
            case StatKey.FINALE_CRIT -> v * 0.18;
            default -> 0;
        };
        if (buff.roundsLeft > 0) value *= Math.min(1.0, buff.roundsLeft / 2.0);
        return value;
    }

    private static double diminishing(double value, double limit) {
        if (value <= limit) return value;
        return limit + (value - limit) * 0.08;
    }

    private static double positionValue(UnitState unit) {
        double value = 0;
        int attacks = 0;
        for (SkillDef skill : unit.equippedSkillDefs) {
            if (!skill.canLaunchFrom(unit.rank)) continue;
            if ("human".equals(skill.abomForm) && unit.isBeast) continue;
            if ("beast".equals(skill.abomForm) && !unit.isBeast) continue;
            if (skill.isAttack) {
                attacks++;
                value += 0.55;
                if (skill.stunChance > 0) value += 1.5;
                if (skill.stressDmg > 0) value += 0.45;
                if (skill.canTargetRank(4)) value += 0.45;
            } else if (skill.healMin > 0 || skill.healPct > 0 || skill.partyStressHeal > 0) {
                value += 0.9;
            }
        }
        if (attacks == 0) value -= 4;
        return value;
    }

    private static double tacticalOpportunity(UnitState unit) {
        double best = 0;
        double averageDamage = (unit.heroDef.dmgMin + unit.heroDef.dmgMax) * 0.5;
        if (unit.isBeast) averageDamage = (unit.heroDef.beastDmgMin + unit.heroDef.beastDmgMax) * 0.5;
        for (SkillDef skill : unit.equippedSkillDefs) {
            if (!skill.canLaunchFrom(unit.rank)) continue;
            if ("human".equals(skill.abomForm) && unit.isBeast) continue;
            if ("beast".equals(skill.abomForm) && !unit.isBeast) continue;
            double opportunity = 0;
            if (skill.isAttack) {
                opportunity = averageDamage * Math.max(0, 1 + skill.dmgMod) * 0.50;
                opportunity += skill.stressDmg * 0.30 + skill.stunChance * 0.055;
                if (skill.isAoe) opportunity *= 1.5;
                if (skill.canTargetRank(4)) opportunity += 1;
            } else {
                opportunity = (skill.healMin + skill.healMax) * 0.30;
                opportunity += skill.healPct * unit.maxHp * 0.50;
                opportunity += skill.partyStressHeal * 0.25;
                if (skill.partyBuffs.length > 0) opportunity += 4;
                if (skill.guardRounds > 0 || skill.guardMeRounds > 0) opportunity += 3;
            }
            best = Math.max(best, opportunity);
        }
        return Math.min(12, best);
    }

    private static double unitValue(UnitState unit, double enemyDodge) {
        // Corpses can disappear from the formation. Count the value of living
        // heroes instead of assigning value to an empty slot.
        if (unit.isCorpse || !unit.alive) return 0;

        double value = 75 + unit.hp + 0.12 * unit.maxHp + positionValue(unit) + tacticalOpportunity(unit);
        double missingFraction = 1.0 - (double) unit.hp / unit.maxHp;
        value -= 0.12 * unit.maxHp * missingFraction * missingFraction;
        if (unit.atDeathsDoor) value -= 13;
        double stress = unit.stress;
        value -= stress * 0.19;
        if (stress > 75) value -= (stress - 75) * 0.13;
        if (stress > 150) value -= (stress - 150) * 0.35;
        if (unit.isAfflicted) value -= 10;
        if (unit.isVirtuous) value += 8;

        double harm = 0;
        double healing = 0;
        for (ActiveDot dot : unit.dots) {
            double duration = 0;
            double weight = 0.82;
            for (int i = 0; i < Math.min(7, dot.roundsLeft); i++) {
                duration += weight;
                weight *= 0.79;
            }
            double amount = dot.amount * duration;
            if (dot.kind == Models.DOT_REGEN) healing += amount;
            else if (dot.kind == Models.DOT_HORROR) value -= amount * 0.25;
            else harm += amount;
        }
        if (!unit.atDeathsDoor) value -= Math.min(harm, unit.hp + 10);
        value += Math.min(healing, Math.max(0, unit.maxHp - unit.hp));

        if (unit.stunned) value -= unit.actedThisRound ? 11 : 16;
        if (unit.dazed && !unit.actedThisRound) value -= 2;
        if (unit.stealthRounds > 0)
            value += "grave_robber".equals(unit.heroId) ? 12 : 5;
        if (unit.riposteRounds > 0) value += 5 + 3 * Math.min(3, unit.riposteRounds);
        value += 7 * Math.min(2, unit.finaleBonusPct);
        if (unit.guardedByUid != null && !unit.guardedByUid.isEmpty()) value += 3.5;
        value += Math.min(2, unit.aegisBlocks) * 6;
        if (unit.markedRounds > 0) value -= 2.5;

        double staticAcc = 0;
        double extraAcc = 0;
        double staticDodge = unit.heroDef.dodge;
        double extraDodge = 0;
        for (ActiveBuff buff : unit.buffs) {
            boolean item = buff.source != null && buff.source.startsWith("trinket:");
            if (buff.stat != null && buff.stat.contains("@")) {
                // Target-dependent bonuses are not guaranteed to apply.
                if (!item && unit.guardedByUid != null && buff.stat.endsWith("@guarded"))
                    value += buffValue(buff);
                continue;
            }
            double duration = buff.roundsLeft > 0 ? Math.min(1.0, buff.roundsLeft / 2.0) : 1;
            if (buff.statId == StatKey.ACC) {
                if (item) staticAcc += buff.value;
                else extraAcc += buff.value * duration;
            } else if (buff.statId == StatKey.DODGE) {
                if (item) staticDodge += buff.value;
                else extraDodge += buff.value * duration;
            } else if (!item) {
                value += buffValue(buff);
            }
        }
        double usefulAccuracy = Math.max(8, 5 + enemyDodge);
        value += 0.21 * (diminishing(staticAcc + extraAcc, usefulAccuracy) - diminishing(staticAcc, usefulAccuracy));
        value += 0.24 * (diminishing(staticDodge + extraDodge, 90) - diminishing(staticDodge, 90));
        return value;
    }

    private static double averageDodge(List<UnitState> units) {
        double total = 0;
        int count = 0;
        for (UnitState unit : units) {
            if (!unit.alive || unit.isCorpse) continue;
            double dodge = unit.heroDef.dodge;
            for (ActiveBuff buff : unit.buffs) {
                if (buff.statId == StatKey.DODGE && (buff.stat == null || !buff.stat.contains("@")))
                    dodge += buff.value;
            }
            total += Math.max(0, dodge);
            count++;
        }
        return count == 0 ? 0 : total / count;
    }

    private static double evaluate(ArenaEngine sim, int perspective) {
        if (sim.state.finished) {
            if (sim.state.winner == null || sim.state.winner < 0) return 0;
            return sim.state.winner == perspective ? 1000 : -1000;
        }
        double value = 0;
        double myDodge = averageDodge(sim.state.teams[perspective]);
        double enemyDodge = averageDodge(sim.state.teams[1 - perspective]);
        for (UnitState unit : sim.state.teams[perspective]) value += unitValue(unit, enemyDodge);
        for (UnitState unit : sim.state.teams[1 - perspective]) value -= unitValue(unit, myDodge);
        value += markedOpportunity(sim, perspective);
        value -= markedOpportunity(sim, 1 - perspective);
        return value;
    }

    private static double markedOpportunity(ArenaEngine sim, int team) {
        double value = 0;
        for (UnitState target : sim.state.teams[1 - team]) {
            if (!target.alive || target.isCorpse || target.markedRounds <= 0) continue;
            int threats = 0;
            for (UnitState attacker : sim.state.teams[team]) {
                if (!attacker.alive || attacker.isCorpse || attacker.stunned) continue;
                for (SkillDef skill : attacker.equippedSkillDefs) {
                    if (skill.bonusDmgVsMarked > 0 && skill.canLaunchFrom(attacker.rank)
                            && skill.canTargetRank(target.rank)) {
                        threats++;
                        break;
                    }
                }
            }
            value += Math.min(threats, 3) * 2.8;
        }
        return value;
    }
    private static ArenaEngine simulate(ArenaEngine source, Action action, long randomSeed) {
        ArenaEngine sim = source.cloneForSearch();
        sim.rng.reseed(randomSeed);
        sim.stepLegalForSearch(action);
        return sim;
    }

    private static final class Candidate {
        final Action action;
        double immediate;
        double total;
        double deep;
        int samples;
        Candidate(Action action) { this.action = action; }
    }

    private record Reply(Action action, double value) {}

    private static boolean usable(Action action) {
        return !"SURRENDER".equals(action.kind);
    }

    @Override
    public Action chooseAction(Observation obs, ArenaEngine engine) {
        long deadline = System.nanoTime() + SEARCH_NANOS;
        int team = obs.viewerTeam;
        List<Candidate> candidates = new ArrayList<>();
        for (Action action : obs.legalActions) {
            if (usable(action)) candidates.add(new Candidate(action));
        }
        if (candidates.isEmpty()) return obs.legalActions.get(0);
        if (candidates.size() == 1) return candidates.get(0).action;
        long seed = mix(((long) obs.roundNum << 32) ^ engine.state.turnCount ^ (team * 7919L));

        // Common random numbers make comparisons less sensitive to lucky rolls.
        for (int sample = 0; sample < 12; sample++) {
            long roll = mix(seed + sample);
            for (Candidate candidate : candidates) {
                if (System.nanoTime() >= deadline) return bestImmediate(candidates);
                ArenaEngine sim = simulate(engine, candidate.action, roll);
                candidate.immediate += evaluate(sim, team);
                candidate.samples++;
            }
        }
        candidates.sort((a, b) -> Double.compare(b.immediate / b.samples, a.immediate / a.samples));

        // Refine the most promising actions against the opponent's best reply.
        int count = Math.min(10, candidates.size());
        int completedRounds = 0;
        double[] roundValues = new double[count];
        for (int sample = 0; sample < 6; sample++) {
            long roll = mix(seed + 100 + sample);
            for (int i = 0; i < count; i++) {
                Candidate candidate = candidates.get(i);
                if (System.nanoTime() >= deadline) return bestRefined(candidates, count, completedRounds);
                ArenaEngine sim = simulate(engine, candidate.action, roll);
                double immediate = evaluate(sim, team);
                Reply reply = bestReply(sim, team, mix(roll), deadline);
                if (reply == null) return bestRefined(candidates, count, completedRounds);
                roundValues[i] = 0.18 * immediate + 0.82 * reply.value;
            }
            for (int i = 0; i < count; i++) candidates.get(i).total += roundValues[i];
            completedRounds++;
        }

        // A short continuation distinguishes immediate damage from useful setup.
        final int rounds = completedRounds;
        candidates.subList(0, count).sort((a, b) -> Double.compare(
                refinedScore(b, rounds), refinedScore(a, rounds)));
        int finalists = Math.min(3, count);
        int deepRounds = 0;
        for (int sample = 0; sample < 4; sample++) {
            long roll = mix(seed + 300 + sample);
            for (int i = 0; i < finalists; i++) {
                if (System.nanoTime() >= deadline) return bestDeep(candidates, finalists, completedRounds, deepRounds);
                ArenaEngine sim = simulate(engine, candidates.get(i).action, roll);
                roundValues[i] = rolloutValue(sim, team, roll, deadline);
                if (Double.isNaN(roundValues[i]))
                    return bestDeep(candidates, finalists, completedRounds, deepRounds);
            }
            for (int i = 0; i < finalists; i++) candidates.get(i).deep += roundValues[i];
            deepRounds++;
        }
        return bestDeep(candidates, finalists, completedRounds, deepRounds);
    }

    private static Action bestImmediate(List<Candidate> candidates) {
        Candidate best = candidates.get(0);
        double score = -Double.MAX_VALUE;
        for (Candidate candidate : candidates) {
            if (candidate.samples == 0) continue;
            double value = candidate.immediate / candidate.samples;
            if (value > score) { score = value; best = candidate; }
        }
        return best.action;
    }

    private static Action bestRefined(List<Candidate> candidates, int count, int rounds) {
        if (rounds == 0) return candidates.get(0).action;
        Candidate best = candidates.get(0);
        double score = -Double.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            Candidate candidate = candidates.get(i);
            double value = refinedScore(candidate, rounds);
            if (value > score) { score = value; best = candidate; }
        }
        return best.action;
    }

    private static double refinedScore(Candidate candidate, int rounds) {
        return 0.15 * candidate.immediate / candidate.samples + 0.85 * candidate.total / rounds;
    }

    private static Action bestDeep(List<Candidate> candidates, int count, int rounds, int deepRounds) {
        if (deepRounds == 0) return candidates.get(0).action;
        Candidate best = candidates.get(0);
        double score = -Double.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            Candidate candidate = candidates.get(i);
            double value = 0.60 * refinedScore(candidate, rounds) + 0.40 * candidate.deep / deepRounds;
            if (value > score) { score = value; best = candidate; }
        }
        return best.action;
    }

    private static double rolloutValue(ArenaEngine sim, int perspective, long seed, long deadline) {
        double[] weights = {0.15, 0.20, 0.30, 0.35};
        double value = 0;
        for (int depth = 0; depth < weights.length; depth++) {
            Reply reply = bestReply(sim, perspective, mix(seed + 1000L * depth), deadline);
            if (reply == null) return Double.NaN;
            value += weights[depth] * reply.value;
            if (reply.action == null) {
                for (int rest = depth + 1; rest < weights.length; rest++)
                    value += weights[rest] * reply.value;
                break;
            }
            if (depth + 1 < weights.length)
                sim = simulate(sim, reply.action, mix(seed + 1000L * depth + 700));
        }
        return value;
    }

    private static Reply bestReply(ArenaEngine sim, int perspective, long seed, long deadline) {
        double baseline = evaluate(sim, perspective);
        if (sim.state.finished) return new Reply(null, baseline);
        if (System.nanoTime() >= deadline) return null;
        int acting = sim.state.activeTeam;
        List<Action> actions = sim.getLegalActions(acting);
        if (actions.isEmpty()) return new Reply(null, baseline);
        boolean maximize = acting == perspective;
        double best = maximize ? -Double.MAX_VALUE : Double.MAX_VALUE;
        Action bestAction = null;
        for (Action action : actions) {
            if (!usable(action)) continue;
            if (System.nanoTime() >= deadline) return null;
            double value = 0;
            for (int sample = 0; sample < 3; sample++) {
                ArenaEngine child = simulate(sim, action, mix(seed + sample));
                value += evaluate(child, perspective);
            }
            value /= 3;
            if (maximize ? value > best : value < best) {
                best = value;
                bestAction = action;
            }
        }
        if (bestAction == null) return new Reply(null, baseline);
        return new Reply(bestAction, best);
    }
}

