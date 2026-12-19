package championship_bot;

import com.circus.bot.AbstractBot;
import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBot;
import com.circus.championship.DraftState.DraftSnapshot;
import com.circus.engine.ArenaEngine;
import com.circus.engine.GameData;
import com.circus.engine.Models.*;
import com.circus.util.Json;

import java.util.*;

/** Championship bot built around reliable target selection, denial and flexible picks. */
public class GPT_luna extends AbstractBot implements ChampionshipBot {
    private static final long SAFE_BUDGET_NANOS = 210_000_000L;
    private static final double MODEL_SCORE_WEIGHT = 0.70;
    private static final int SEARCH_ROOT_WIDTH = 3;
    private static final double SEARCH_IMMEDIATE_WEIGHT = 0.15;
    private static final double SEARCH_REPLY_WEIGHT = 0.10;

    private static final List<String> HERO_ORDER = List.of(
            "man_at_arms", "abomination", "plague_doctor", "vestal", "hellion",
            "shieldbreaker", "bounty_hunter", "houndmaster", "flagellant", "crusader",
            "musketeer", "arbalest", "highwayman", "jester", "occultist",
            "grave_robber", "leper", "antiquarian");

    private static final Map<String, List<String>> PREFERRED_SKILLS = Map.ofEntries(
            Map.entry("hellion", List.of("iron_swan", "wicked_hack", "bleed_out", "adrenaline_rush")),
            Map.entry("shieldbreaker", List.of("pierce", "single_out", "spearing", "serpents_sway")),
            Map.entry("houndmaster", List.of("hounds_rush", "blackjack", "guard_dog", "lick_wounds")),
            Map.entry("vestal", List.of("judgement", "divine_grace", "gods_comfort", "dazzling_light")),
            Map.entry("bounty_hunter", List.of("finish_him", "collect_bounty", "come_hither", "hook_and_slice")),
            Map.entry("plague_doctor", List.of("blinding_gas", "plague_grenade", "battlefield_medicine", "noxious_blast")),
            Map.entry("flagellant", List.of("punish", "rain_of_sorrows", "redeem", "exsanguinate")),
            Map.entry("highwayman", List.of("wicked_slice", "pistol_shot", "duelist_advance", "opened_vein")),
            Map.entry("crusader", List.of("smite", "stunning_blow", "battle_heal", "holy_lance")),
            Map.entry("jester", List.of("slice_off", "dirk_stab", "battle_ballad", "inspiring_tune")),
            Map.entry("man_at_arms", List.of("crush", "rampart", "defender", "bolster")),
            Map.entry("musketeer", List.of("aimed_shot", "smokescreen", "call_the_shot", "patch_up")),
            Map.entry("arbalest", List.of("sniper_shot", "blindfire", "sniper_mark", "battlefield_bandage")),
            Map.entry("occultist", List.of("abyssal_artillery", "weakening_curse", "wyrd_reconstruction", "daemons_pull")),
            Map.entry("grave_robber", List.of("lunge", "thrown_dagger", "pick", "poison_dart")),
            Map.entry("leper", List.of("chop", "hew", "solemnity", "revenge")),
            Map.entry("antiquarian", List.of("kris_stab", "festering_vapours", "invigorating_vapours", "protect_me")));

    private static final Map<String, List<String>> TRINKET_PREFERENCES = Map.ofEntries(
            Map.entry("hellion", List.of("executioner_halberd", "razor_pin")),
            Map.entry("shieldbreaker", List.of("fang_talisman", "graceful_anklet")),
            Map.entry("houndmaster", List.of("attack_whistle", "training_whistle")),
            Map.entry("vestal", List.of("idol_of_purity", "tome_of_fury")),
            Map.entry("bounty_hunter", List.of("heartseeker", "grappling_mits")),
            Map.entry("plague_doctor", List.of("hazard_mask", "acrid_vial")),
            Map.entry("flagellant", List.of("crown_of_thorns", "confessor_gauntlet")),
            Map.entry("highwayman", List.of("duelist_pistol", "parrying_dagger")),
            Map.entry("crusader", List.of("sacred_blade", "battle_scarred_helm")),
            Map.entry("jester", List.of("reaper_shroud", "harlequin_masque")),
            Map.entry("man_at_arms", List.of("insignia_of_rank", "protector_kite")),
            Map.entry("musketeer", List.of("minie_ball", "medic_fullplate")),
            Map.entry("arbalest", List.of("piercing_quarrel", "medic_fullplate")),
            Map.entry("occultist", List.of("calling_saltes", "sacrificial_kris")),
            Map.entry("grave_robber", List.of("leather_bandolier", "satchel_of_dirty_tricks")),
            Map.entry("leper", List.of("gladiator_mask", "durable_armlet")),
            Map.entry("abomination", List.of("shattered_padlock", "taste_of_grandeur")),
            Map.entry("antiquarian", List.of("ghoul_claw", "impossible_glyph")));

    public GPT_luna(BotContext ctx) { super(ctx); }
    public GPT_luna() { super("GPT_luna", (String) null); }

    @Override public String getChampionshipId() { return getClass().getName(); }
    @Override public String getTier() { return "Custom"; }
    @Override public String getBpStrategy() { return "balanced-denial"; }
    @Override public String getLabelZh() { return getName(); }
    @Override public String getLabelEn() { return getName(); }

    @Override
    public List<String> chooseDraftAction(DraftSnapshot snapshot, int seat, long seed) {
        List<String> legal = new ArrayList<>(snapshot.legalHeroes());
        legal.sort(Comparator.comparingInt(HERO_ORDER::indexOf));
        int need = snapshot.step().requiredCount;
        List<String> chosen = new ArrayList<>(need);

        if (snapshot.step().isBan) {
            String best = null;
            double bestScore = -Double.MAX_VALUE;
            for (String hero : legal) {
                double score = heroValue(hero) + enemySynergy(hero, snapshot.enemyPicks()) * 0.8;
                if (score > bestScore) { bestScore = score; best = hero; }
            }
            if (best != null) chosen.add(best);
            return chosen;
        }

        while (chosen.size() < need && !legal.isEmpty()) {
            String best = null;
            double bestScore = -Double.MAX_VALUE;
            for (String hero : legal) {
                double score = heroValue(hero) + teamSynergy(hero, snapshot.myPicks(), chosen)
                        - enemySynergy(hero, snapshot.enemyPicks()) * 0.22;
                // P1 establishes the best flexible carry; later choices fill missing roles.
                if (snapshot.step().name().equals("P1")) score += 0.25 * carryValue(hero);
                if (score > bestScore) { bestScore = score; best = hero; }
            }
            if (best == null) break;
            chosen.add(best);
            legal.remove(best);
        }
        return chosen;
    }

    private static double heroValue(String hero) {
        int index = HERO_ORDER.indexOf(hero);
        return index < 0 ? 0 : 20.0 - index;
    }

    private static double carryValue(String hero) {
        return switch (hero) {
            case "hellion", "shieldbreaker", "bounty_hunter", "highwayman" -> 3.0;
            case "houndmaster", "flagellant", "plague_doctor" -> 1.5;
            default -> 0;
        };
    }

    private static double teamSynergy(String hero, List<String> picked, List<String> inThisPick) {
        Set<String> team = new HashSet<>(picked);
        team.addAll(inThisPick);
        double bonus = 0;
        if (Set.of("man_at_arms", "abomination", "hellion", "shieldbreaker", "flagellant").contains(hero)
                && !team.stream().anyMatch(h -> Set.of("man_at_arms", "abomination", "hellion", "shieldbreaker", "flagellant").contains(h))) bonus += 2.0;
        if (Set.of("vestal", "plague_doctor", "houndmaster", "crusader").contains(hero)
                && !team.stream().anyMatch(h -> Set.of("vestal", "plague_doctor", "houndmaster", "crusader").contains(h))) bonus += 2.0;
        if (hero.equals("plague_doctor") && team.stream().anyMatch(h -> Set.of("hellion", "flagellant", "jester").contains(h))) bonus += 1.5;
        if (hero.equals("houndmaster") && team.stream().anyMatch(h -> Set.of("bounty_hunter", "arbalest", "musketeer").contains(h))) bonus += 1.5;
        if (hero.equals("bounty_hunter") && team.contains("houndmaster")) bonus += 1.5;
        return bonus;
    }

    private static double enemySynergy(String hero, List<String> enemy) {
        double value = 0;
        if (hero.equals("vestal") || hero.equals("houndmaster") || hero.equals("flagellant")) value += 1.0;
        if (hero.equals("hellion") || hero.equals("shieldbreaker") || hero.equals("bounty_hunter")) value += 1.2;
        if (hero.equals("plague_doctor") && enemy.stream().anyMatch(h -> Set.of("hellion", "leper", "crusader").contains(h))) value += 1.5;
        return value;
    }

    @Override
    public TeamConfig buildLoadout(List<String> pickedHeroes, DraftSnapshot snapshot, int seat, long seed) {
        GameData data = GameData.get();
        List<List<String>> formations = permutations(new ArrayList<>(pickedHeroes));
        List<HeroLoadout> loadouts = null;
        double bestValue = -Double.MAX_VALUE;
        for (List<String> formation : formations) {
            List<HeroLoadout> candidate = new ArrayList<>(formation.size());
            double value = 0;
            for (int i = 0; i < formation.size(); i++) {
                String heroId = formation.get(i);
                HeroDef hero = data.heroes.get(heroId);
                if (hero == null) throw new IllegalArgumentException("Unknown picked hero: " + heroId);
                SkillSelection selection = selectSkills(heroId, hero, i + 1);
                value += selection.value();
                candidate.add(new HeroLoadout(heroId, selection.skills(), selectTrinkets(heroId, data),
                        String.valueOf((char) ('A' + i)), ""));
            }
            if (value > bestValue) {
                bestValue = value;
                loadouts = candidate;
            }
        }
        if (loadouts == null) throw new IllegalArgumentException("No valid formation for picked heroes");
        TeamConfig config = new TeamConfig(getName() + " G" + snapshot.seriesGame(), loadouts);
        String error = ArenaEngine.validateTeamConfig(config);
        if (error != null) throw new IllegalStateException("Invalid loadout: " + error);
        return config;
    }

    private record SkillSelection(List<String> skills, double value) { }
    private record ActionScore(Action action, double score) { }
    private static List<List<String>> permutations(List<String> heroes) {
        List<List<String>> results = new ArrayList<>();
        buildPermutations(heroes, 0, results);
        return results;
    }

    private static void buildPermutations(List<String> heroes, int index, List<List<String>> results) {
        if (index == heroes.size()) {
            results.add(new ArrayList<>(heroes));
            return;
        }
        for (int i = index; i < heroes.size(); i++) {
            Collections.swap(heroes, index, i);
            buildPermutations(heroes, index + 1, results);
            Collections.swap(heroes, index, i);
        }
    }

    private static SkillSelection selectSkills(String heroId, HeroDef hero, int rank) {
        if ("abomination".equals(heroId)) {
            List<String> allSkills = Arrays.stream(hero.skills).map(skill -> skill.id).toList();
            double value = 0;
            for (SkillDef skill : hero.skills) value += skillValue(skill, rank, false);
            return new SkillSelection(allSkills, value);
        }

        List<String> preferred = PREFERRED_SKILLS.getOrDefault(heroId, List.of());
        List<SkillDef> usable = new ArrayList<>();
        for (SkillDef skill : hero.skills) {
            if (skill.canLaunchFrom(rank)) usable.add(skill);
        }
        usable.sort(Comparator.comparingDouble((SkillDef skill) ->
                skillValue(skill, rank, preferred.contains(skill.id))).reversed());

        List<String> selected = new ArrayList<>(4);
        double totalValue = 0;
        for (int i = 0; i < Math.min(4, usable.size()); i++) {
            SkillDef skill = usable.get(i);
            selected.add(skill.id);
            totalValue += skillValue(skill, rank, preferred.contains(skill.id));
        }
        if (selected.size() < 4) {
            Set<String> used = new HashSet<>(selected);
            for (String skillId : hero.defaultSkills) {
                if (selected.size() == 4) break;
                if (used.add(skillId)) selected.add(skillId);
            }
        }
        return new SkillSelection(selected, totalValue);
    }

    private static double skillValue(SkillDef skill, int rank, boolean preferred) {
        double value = skill.canLaunchFrom(rank) ? 0 : -20;
        if (skill.isAttack) {
            value += 4.5 + skill.dmgMod * 10 + (skill.acc - 90) * 0.08 + skill.critMod * 0.12;
            value += Math.min(2.0, skill.targetRanks.length * 0.35);
        }
        if (skill.bleed != null) value += skill.bleed.amount * Math.min(3, skill.bleed.rounds) * skill.bleed.chance / 100.0 * 0.35;
        if (skill.blight != null) value += skill.blight.amount * Math.min(3, skill.blight.rounds) * skill.blight.chance / 100.0 * 0.35;
        value += skill.stunChance * 0.055 + skill.dazeChance * 0.025;
        value += skill.stressDmg * 0.10 + skill.stressHeal * 0.08 + skill.partyStressHeal * 0.10;
        value += (skill.healMin + skill.healMax + skill.selfHealMin + skill.selfHealMax) * 0.13;
        value += (skill.healPct + skill.selfHealPct) * 8;
        value += skill.markRounds > 0 ? 2.0 : 0;
        value += (skill.targetDebuffs == null ? 0 : Math.min(4, skill.targetDebuffs.length));
        value += skill.guardRounds > 0 ? 2 : 0;
        value += skill.aegisBlocks * 1.5;
        value += skill.ignoresGuard || skill.armorPiercing || skill.breaksGuard ? 1.5 : 0;
        value += skill.riposteRounds > 0 ? 2 : 0;
        value += skill.targetBuffs.length * 0.65 + skill.partyBuffs.length * 0.75;
        value += preferred ? 1.5 : 0;
        return value;
    }

    private static List<String> selectTrinkets(String heroId, GameData data) {
        List<String> selected = new ArrayList<>(2);
        for (String id : TRINKET_PREFERENCES.getOrDefault(heroId, List.of())) {
            TrinketDef trinket = data.trinkets.get(id);
            if (trinket != null && (trinket.heroClass == null || trinket.heroClass.isEmpty() || heroId.equals(trinket.heroClass))) selected.add(id);
            if (selected.size() == 2) break;
        }
        for (TrinketDef trinket : data.trinkets.values()) {
            if (selected.size() == 2) break;
            if (selected.contains(trinket.id)) continue;
            if (trinket.heroClass == null || trinket.heroClass.isEmpty() || heroId.equals(trinket.heroClass)) selected.add(trinket.id);
        }
        return selected;
    }

    @Override
    public Action chooseAction(Observation obs, ArenaEngine engine) {
        long deadline = System.nanoTime() + SAFE_BUDGET_NANOS;
        GameData data = GameData.get();
        Action best = obs.legalActions.get(0);
        double bestScore = -Double.MAX_VALUE;
        Map<String, Map<String, Object>> allies = indexUnits(obs.myUnits);
        Map<String, Map<String, Object>> enemies = indexUnits(obs.enemyUnits);
        List<ActionScore> rankedActions = new ArrayList<>(obs.legalActions.size());
        for (Action action : obs.legalActions) {
            if (System.nanoTime() >= deadline) break;
            double score = scoreAction(action, allies, enemies, obs.roundNum, data);
            if (score > bestScore) { bestScore = score; best = action; }
            rankedActions.add(new ActionScore(action, score));
        }
        if (System.nanoTime() >= deadline || rankedActions.size() != obs.legalActions.size()) return best;

        rankedActions.sort(Comparator.comparingDouble(ActionScore::score).reversed());
        double baselineValue = evaluateState(engine, obs.viewerTeam);
        Action bestSearchAction = best;
        double bestSearchScore = -Double.MAX_VALUE;
        int candidatesToSearch = Math.min(SEARCH_ROOT_WIDTH, rankedActions.size());
        for (int index = 0; index < candidatesToSearch; index++) {
            if (System.nanoTime() >= deadline) break;
            ActionScore ranked = rankedActions.get(index);
            if ("SURRENDER".equals(ranked.action().kind)) continue;

            ArenaEngine afterAction = engine.cloneForSearch();
            afterAction.stepLegalForSearch(ranked.action());
            double afterActionValue = evaluateState(afterAction, obs.viewerTeam);
            double immediateDelta = afterActionValue - baselineValue;
            double replyDelta = 0;
            boolean completeSearch = true;

            if (!afterAction.state.finished && afterAction.state.activeTeam != obs.viewerTeam) {
                double worstReplyValue = Double.POSITIVE_INFINITY;
                List<Action> replies = afterAction.getLegalActions(afterAction.state.activeTeam);
                for (Action reply : replies) {
                    if (System.nanoTime() >= deadline) {
                        completeSearch = false;
                        break;
                    }
                    if ("SURRENDER".equals(reply.kind)) continue;
                    ArenaEngine afterReply = afterAction.cloneForSearch();
                    afterReply.stepLegalForSearch(reply);
                    worstReplyValue = Math.min(worstReplyValue, evaluateState(afterReply, obs.viewerTeam));
                }
                if (completeSearch && Double.isFinite(worstReplyValue)) {
                    replyDelta = worstReplyValue - afterActionValue;
                }
            }
            if (!completeSearch) break;

            double score = ranked.score() + SEARCH_IMMEDIATE_WEIGHT * immediateDelta
                    + SEARCH_REPLY_WEIGHT * Math.min(0, replyDelta);
            if (score > bestSearchScore) {
                bestSearchScore = score;
                bestSearchAction = ranked.action();
            }
        }
        return bestSearchScore == -Double.MAX_VALUE ? best : bestSearchAction;
    }

    private static double evaluateState(ArenaEngine engine, int ourTeam) {
        if (engine.state.finished) return Objects.equals(engine.state.winner, ourTeam) ? 1000 : -1000;
        double value = 0;
        for (int team = 0; team < 2; team++) {
            double sign = team == ourTeam ? 1 : -1;
            for (UnitState unit : engine.state.teams[team]) {
                double unitValue;
                if (!unit.alive) {
                    unitValue = -32;
                } else {
                    unitValue = 9 + unit.hp * 0.75;
                    unitValue -= unit.stress * 0.10;
                    if (unit.stress >= 100) unitValue -= 8;
                    if (unit.stress >= 170) unitValue -= 12;
                    if (unit.atDeathsDoor) unitValue -= 15;
                    if (unit.stunned) unitValue -= unit.actedThisRound ? 3 : 8;
                    if (unit.dazed) unitValue -= 3;
                    if (unit.markedRounds > 0) unitValue -= 1.5;
                    if (unit.aegisBlocks > 0) unitValue += Math.min(3, unit.aegisBlocks) * 2;
                    if (unit.riposteRounds > 0) unitValue += 2;
                    for (ActiveDot dot : unit.dots) unitValue -= dot.amount * Math.min(3, dot.roundsLeft) * 0.35;
                    for (ActiveBuff buff : unit.buffs) {
                        if (buff.isDebuff) unitValue -= Math.min(5, Math.abs(buff.value) * 2 + 1);
                    }
                }
                value += unitValue * sign;
            }
        }
        return value;
    }

    private static Map<String, Map<String, Object>> indexUnits(List<Map<String, Object>> units) {
        Map<String, Map<String, Object>> indexed = new HashMap<>();
        for (Map<String, Object> unit : units) indexed.put(Json.str(unit, "uid", ""), unit);
        return indexed;
    }

    private double scoreAction(Action action, Map<String, Map<String, Object>> allies,
                               Map<String, Map<String, Object>> enemies, int round, GameData data) {
        if (!"SKILL".equals(action.kind)) return scoreActionHeuristic(action, allies, enemies, round, false);
        Map<String, Object> actor = allies.get(action.actorUid);
        if (actor == null) return scoreActionHeuristic(action, allies, enemies, round, false);
        String heroId = Json.str(actor, "hero_id", "");
        HeroDef hero = data.heroes.get(heroId);
        SkillDef skill = hero == null ? null : hero.getSkill(action.skillId);
        if (skill == null) return scoreActionHeuristic(action, allies, enemies, round, false);
        double heuristic = scoreActionHeuristic(action, allies, enemies, round, skill.isAttack);
        double modelScore = scoreSkillModel(action, skill, actor, allies, enemies, round);
        return heuristic * (1 - MODEL_SCORE_WEIGHT) + modelScore * MODEL_SCORE_WEIGHT;
    }

    private double scoreActionHeuristic(Action action, Map<String, Map<String, Object>> allies,
                                        Map<String, Map<String, Object>> enemies, int round,
                                        boolean attackSkill) {
        if ("SURRENDER".equals(action.kind)) return -10000;
        if ("PASS".equals(action.kind)) return -1000;
        if ("MOVE".equals(action.kind)) return -8;
        Map<String, Object> actor = allies.get(action.actorUid);
        if (actor == null) return -500;
        String skill = action.skillId == null ? "" : action.skillId;
        double score = 0;
        boolean attack = attackSkill;

        for (String uid : action.targetUids) {
            Map<String, Object> target = enemies.get(uid);
            if (target == null) {
                Map<String, Object> ally = allies.get(uid);
                if (ally != null) score += supportValue(skill, ally, round);
                continue;
            }
            score += attackValue(skill, target, allies, attackSkill);
        }

        score += utilityValue(skill, actor, round);
        if (attack && action.targetUids.isEmpty()) score -= 4;
        return score;
    }

    private double scoreSkillModel(Action action, SkillDef skill, Map<String, Object> actor,
                                          Map<String, Map<String, Object>> allies,
                                          Map<String, Map<String, Object>> enemies, int round) {
        double score = 0;
        for (String uid : action.targetUids) {
            Map<String, Object> target = enemies.get(uid);
            if (target != null) {
                score += scoreEnemyTarget(skill, actor, target, allies, enemies);
                continue;
            }
            target = allies.get(uid);
            if (target != null) score += scoreAllyTarget(skill, target, round);
        }

        double actorHp = number(actor, "hp", 0);
        double actorMaxHp = Math.max(1, number(actor, "max_hp", 1));
        double selfHealing = skill.selfHealMin + skill.selfHealMax;
        selfHealing *= 0.5;
        selfHealing += skill.selfHealPct * actorMaxHp;
        if (selfHealing > 0) score += Math.min(actorMaxHp - actorHp, selfHealing) * 1.2;
        if (Json.boolVal(actor, "at_deaths_door", false) && selfHealing > 0) score += 9;
        if (skill.selfStress > 0) score -= skill.selfStress * 0.12;
        if (skill.partyStressHeal > 0) score += scoreStressHeal(allies, skill.partyStressHeal);
        score += scorePartyBuffs(skill.partyBuffs, allies, round);
        score += scoreBuffs(skill.selfBuffs, actor, round);
        if (skill.riposteRounds > 0 && number(actor, "riposte_rounds", 0) <= 0) score += 4 + Math.min(4, skill.riposteRounds);
        if (skill.aegisBlocks > 0) score += 3.5 * skill.aegisBlocks;
        if (skill.isTransform && round == 1) score += 4;
        return score;
    }

    private double scoreEnemyTarget(SkillDef skill, Map<String, Object> actor, Map<String, Object> target,
                                           Map<String, Map<String, Object>> allies,
                                           Map<String, Map<String, Object>> enemies) {
        double score = 0;
        double hp = number(target, "hp", 0);
        double maxHp = Math.max(1, number(target, "max_hp", 1));
        boolean atDoor = Json.boolVal(target, "at_deaths_door", false);
        if (!Json.boolVal(target, "alive", true)) return 0;

        if (skill.isAttack) {
            double rawDamage = (number(actor, "dmg_min", 0) + number(actor, "dmg_max", 0)) * 0.5;
            double damageMod = skill.dmgMod + stat(actor, "dmg_pct", 0);
            if (number(target, "marked_rounds", 0) > 0) damageMod += skill.bonusDmgVsMarked / 100.0;
            if (hasDotKind(target, "bleed")) damageMod += skill.bonusDmgVsBleed / 100.0;
            if (hasDotKind(target, "blight")) damageMod += skill.bonusDmgVsBlight / 100.0;
            if (Json.boolVal(target, "stunned", false)) damageMod += skill.bonusDmgVsStunned / 100.0;
            double prot = skill.armorPiercing ? 0 : clamp(stat(target, "prot", 0), 0, 0.9);
            double accuracy = clamp((skill.acc + stat(actor, "acc", 0) - stat(target, "dodge", 0) + 5) / 100.0, 0.05, 0.99);
            double expectedDamage = Math.max(0, rawDamage * (1 + damageMod) * (1 - prot) * accuracy);
            if (number(target, "aegis_blocks", 0) > 0) expectedDamage *= 0.55;
            if (!Json.str(target, "guarded_by_uid", "").isEmpty() && !skill.ignoresGuard) expectedDamage *= 0.7;

            if (atDoor) {
                double deathblowResistance = clamp(stat(target, "deathblow_res", 75), 0, 90);
                double deathblowBonus = skill.deathblowBonus + stat(actor, "deathblow_chance", 0);
                double killChance = clamp((100 - deathblowResistance + deathblowBonus) / 100.0, 0.05, 0.95);
                score += 26 * killChance * accuracy;
            } else {
                score += Math.min(hp, expectedDamage) * 1.15;
                if (expectedDamage >= hp) score += 7 * accuracy;
            }

            double critChance = clamp((stat(actor, "crit", 0) + skill.critMod) / 100.0, 0, 0.5);
            score += Math.min(hp, expectedDamage * 0.5) * critChance * 0.75;
        }

        if (skill.bleed != null && !hasDotKind(target, "bleed")) {
            score += dotValue(skill.bleed, actor, target, "bleed");
        }
        if (skill.blight != null && !hasDotKind(target, "blight")) {
            score += dotValue(skill.blight, actor, target, "blight");
        }
        if (skill.stressDmg > 0) {
            double stress = number(target, "stress", 0);
            double stressHit = skill.stressDmg * (1 + stat(actor, "stress_dmg_pct", 0));
            score += stressHit * 0.12;
            if (stress < 100 && stress + stressHit >= 100) score += 6;
            if (stress < 200 && stress + stressHit >= 200) score += atDoor ? 32 : 20;
        }
        if (skill.stunChance > 0 && !Json.boolVal(target, "stunned", false)) {
            double chance = statusChance(skill.stunChance, stat(actor, "stun_chance", 0), stat(target, "stun_res", 0));
            double denialValue = Json.boolVal(target, "acted_this_round", false) ? 4 : 9;
            score += denialValue * chance;
        }
        if (skill.dazeChance > 0 && !Json.boolVal(target, "dazed", false)) {
            score += 4 * statusChance(skill.dazeChance, 0, stat(target, "stun_res", 0));
        }
        if (skill.stressHeal > 0) score += number(target, "stress", 0) * Math.min(0.15, skill.stressHeal * 0.008);
        if (skill.markRounds > 0 && number(target, "marked_rounds", 0) == 0) {
            score += 2 + markFollowupValue(target, allies);
        }
        if (skill.targetDebuffs != null) {
            for (TargetDebuff debuff : skill.targetDebuffs) {
                if (debuff.buff != null && !hasBuffStat(target, debuff.buff.stat)) {
                    double chance = statusChance(debuff.chance, stat(actor, "debuff_chance", 0), 0);
                    score += scoreBuffs(new BuffDef[]{debuff.buff}, target, 1) * chance;
                }
            }
        }
        if (skill.push > 0 || skill.pull > 0 || skill.shuffleTarget) score += 2.5;
        if (skill.clearsCorpses && enemies.values().stream().anyMatch(unit -> Json.boolVal(unit, "is_corpse", false))) score += 3;
        score += scoreBuffs(skill.targetBuffs, target, 1);
        return score;
    }

    private static double scoreAllyTarget(SkillDef skill, Map<String, Object> target, int round) {
        double score = 0;
        double missing = Math.max(0, number(target, "max_hp", 1) - number(target, "hp", 0));
        double heal = (skill.healMin + skill.healMax) * 0.5 + skill.healPct * number(target, "max_hp", 1);
        if (heal > 0) {
            score += Math.min(missing, heal) * (number(target, "hp", 0) / Math.max(1, number(target, "max_hp", 1)) < 0.35 ? 1.5 : 1.0);
            if (Json.boolVal(target, "at_deaths_door", false)) score += 8;
        }
        if (skill.stressHeal > 0) score += number(target, "stress", 0) * Math.min(0.15, skill.stressHeal * 0.008);
        if (skill.curesBleed && hasDotKind(target, "bleed")) score += 3;
        if (skill.curesBlight && hasDotKind(target, "blight")) score += 3;
        if (skill.curesHorror && hasDotKind(target, "horror")) score += 3;
        if (skill.clearsDebuffs && target.get("buffs") instanceof List<?> buffs && !buffs.isEmpty()) score += 3;
        if (skill.guardRounds > 0 || skill.guardMeRounds > 0) {
            score += 5 + (Json.boolVal(target, "at_deaths_door", false) ? 7 : 0);
        }
        if (skill.aegisBlocks > 0) score += 3 * skill.aegisBlocks;
        score += scoreBuffs(skill.targetBuffs, target, round);
        if (skill.regen != null) {
            for (int amount : skill.regen) score += amount * 0.55;
        }
        return score;
    }

    private static double scoreStressHeal(Map<String, Map<String, Object>> allies, int amount) {
        double value = 0;
        for (Map<String, Object> ally : allies.values()) {
            double stress = number(ally, "stress", 0);
            value += Math.min(stress, amount) * 0.12;
            if (stress >= 100 && stress - amount < 100) value += 3;
        }
        return value;
    }

    private static double scorePartyBuffs(BuffDef[] buffs, Map<String, Map<String, Object>> allies, int round) {
        double value = 0;
        for (Map<String, Object> ally : allies.values()) {
            if (Json.boolVal(ally, "alive", true)) value += scoreBuffs(buffs, ally, round);
        }
        return value;
    }

    private static double scoreBuffs(BuffDef[] buffs, Map<String, Object> target, int round) {
        if (buffs == null || buffs.length == 0) return 0;
        double value = 0;
        for (BuffDef buff : buffs) {
            boolean alreadyApplied = hasBuffStat(target, buff.stat);
            if (alreadyApplied) continue;
            double magnitude = Math.abs(buff.value);
            double durationFactor = buff.duration < 0 ? 1.0 : Math.min(1.0, (buff.duration + 1.0) / Math.max(1.0, 5.0 - round * 0.3));
            double statWeight = switch (buff.stat == null ? "" : buff.stat) {
                case "dmg_pct", "acc", "deathblow_chance", "stun_chance", "bleed_chance", "blight_chance" -> 0.09;
                case "dodge", "prot", "deathblow_res", "stun_res" -> 0.06;
                case "stress_dmg_pct", "stress_res", "heal_done_pct", "heal_recv_pct" -> 0.045;
                default -> 0.035;
            };
            value += Math.min(8, magnitude * statWeight * durationFactor + (buff.isDebuff ? 1.0 : 0.5));
        }
        return value;
    }

    private static boolean hasBuffStat(Map<String, Object> unit, String stat) {
        Object value = unit.get("buffs");
        if (!(value instanceof List<?> buffs)) return false;
        for (Object entry : buffs) {
            if (entry instanceof Map<?, ?> buff && Objects.equals(stat, buff.get("stat"))) return true;
        }
        return false;
    }

    private static double dotValue(DotSpec dot, Map<String, Object> actor, Map<String, Object> target, String kind) {
        double resistance = stat(target, kind.equals("bleed") ? "bleed_res" : "blight_res", 0);
        double bonus = stat(actor, kind.equals("bleed") ? "bleed_chance" : "blight_chance", 0);
        double chance = statusChance(dot.chance, bonus, resistance);
        int usefulRounds = Math.min(dot.rounds, 3);
        return dot.amount * usefulRounds * chance * 0.55;
    }

    private static double statusChance(double base, double bonus, double resistance) {
        return clamp((base + bonus - resistance) / 100.0, 0.05, 0.95);
    }

    private static double stat(Map<String, Object> unit, String key, double fallback) {
        Object stats = unit.get("stats");
        if (stats instanceof Map<?, ?> values) {
            Object value = values.get(key);
            if (value instanceof Number number) return number.doubleValue();
        }
        return fallback;
    }

    private static double clamp(double value, double minimum, double maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static double attackValue(String skill, Map<String, Object> target,
                                      Map<String, Map<String, Object>> allies, boolean attackSkill) {
        if (!Json.boolVal(target, "alive", true)) return -30;
        double hp = number(target, "hp", 0), maxHp = Math.max(1, number(target, "max_hp", 1));
        double fraction = hp / maxHp;
        boolean atDoor = Json.boolVal(target, "at_deaths_door", false);
        double damage = switch (skill) {
            case "iron_swan", "wicked_hack", "wicked_slice", "point_blank_shot", "lunge", "finish_him", "collect_bounty", "chop", "smite", "rage", "bleed_out", "pierce", "judgement", "sniper_shot", "aimed_shot", "heroic_end", "bloodlet", "spearing", "single_out" -> 13;
            case "hounds_rush", "pistol_shot", "thrown_dagger", "pick", "crush", "dirk_stab", "incision", "punish", "slam", "kris_stab", "break_guard", "adders_kiss", "mace_bash", "gods_hand", "sidearm" -> 9;
            case "stunning_blow", "rampart", "blackjack", "manacles", "dazzling_light", "hands_from_abyss" -> 5;
            case "poison_dart", "plague_grenade", "noxious_blast", "rain_of_sorrows", "opened_vein", "if_it_bleeds", "harvest" -> 5;
            default -> attackSkill ? 4.0 : 0.0;
        };
        double score = damage * (0.75 + (1.0 - fraction) * 0.65);
        if (Set.of("lunge", "iron_swan", "wicked_hack", "finish_him", "point_blank_shot", "collect_bounty", "chop", "smite", "pierce", "heroic_end").contains(skill)) score += 2;
        if (skill.equals("finish_him") && (Json.boolVal(target, "stunned", false) || Json.boolVal(target, "dazed", false))) score += 5;
        if (skill.equals("collect_bounty") && number(target, "marked_rounds", 0) > 0) score += 6;
        if ((skill.equals("hounds_rush") || skill.equals("pistol_shot") || skill.equals("thrown_dagger")) && number(target, "marked_rounds", 0) > 0) score += 5;
        if (Set.of("poison_dart", "plague_grenade", "noxious_blast", "pierce", "adders_kiss").contains(skill) && !hasDotKind(target, "blight")) score += 3;
        if (Set.of("punish", "rain_of_sorrows", "opened_vein", "if_it_bleeds", "hounds_rush", "bleed_out").contains(skill) && !hasDotKind(target, "bleed")) score += 3;
        if (atDoor) score += 18 + (skill.equals("finish_him") || skill.equals("iron_swan") || skill.equals("wicked_hack") || skill.equals("point_blank_shot") ? 5 : 0);
        if (hp <= damage + 1) score += 9;
        if (number(target, "stress", 0) >= 170) score += 4;
        if (skill.equals("stunning_blow") || skill.equals("blackjack") || skill.equals("rampart") || skill.equals("manacles") || skill.equals("dazzling_light") || skill.equals("hands_from_abyss")) {
            score += Json.boolVal(target, "stunned", false) ? 0 : 7;
        }
        if (skill.equals("target_tag") || skill.equals("whistle") || skill.equals("sniper_mark")) {
            score += number(target, "marked_rounds", 0) > 0 ? 0 : markFollowupValue(target, allies);
        }
        if (skill.equals("come_hither") || skill.equals("eldritch_pull") || skill.equals("disorienting_blast")) score += 3;
        if (!Json.str(target, "guarded_by_uid", "").isEmpty()
                && Set.of("slam", "dirk_stab", "heroic_end").contains(skill)) score += 2;
        return score;
    }

    private static double markFollowupValue(Map<String, Object> target, Map<String, Map<String, Object>> allies) {
        double value = 3;
        String hero = Json.str(target, "hero_id", "");
        for (Map<String, Object> ally : allies.values()) {
            String allyHero = Json.str(ally, "hero_id", "");
            if ("bounty_hunter".equals(allyHero) || "houndmaster".equals(allyHero)
                    || "arbalest".equals(allyHero) || "musketeer".equals(allyHero)) value += 2;
        }
        return value + (hero.equals("vestal") || hero.equals("plague_doctor") ? 1 : 0);
    }

    private static double supportValue(String skill, Map<String, Object> target, int round) {
        double hpMissing = Math.max(0, number(target, "max_hp", 1) - number(target, "hp", 0));
        double hpFrac = number(target, "hp", 0) / Math.max(1, number(target, "max_hp", 1));
        double score = 0;
        if (Set.of("divine_grace", "gods_comfort", "battle_heal", "battlefield_bandage", "patch_up", "lick_wounds", "redeem", "wyrd_reconstruction").contains(skill)) {
            double expectedHeal = switch (skill) {
                case "redeem" -> number(target, "max_hp", 1) * .43;
                case "divine_grace" -> 12;
                case "gods_comfort" -> 4;
                case "battle_heal" -> 5;
                case "lick_wounds" -> 5;
                default -> 7;
            };
            score += Math.min(hpMissing, expectedHeal) * (hpFrac < .35 ? 1.6 : 1.0);
            if (Json.boolVal(target, "at_deaths_door", false)) score += Math.min(expectedHeal, 8) * 1.2;
        }
        if (Set.of("inspiring_tune", "endure", "howl").contains(skill)) score += number(target, "stress", 0) * 0.07;
        if (skill.equals("guard_dog") || skill.equals("defender")) {
            score += hpFrac < .5 ? 8 : 3;
            if (Json.boolVal(target, "at_deaths_door", false)) score += 10;
        }
        if (skill.equals("suffer") && hasDots(target)) score += 5;
        return score;
    }

    private static double utilityValue(String skill, Map<String, Object> actor, int round) {
        double score = 0;
        double actorHp = number(actor, "hp", 0), maxHp = Math.max(1, number(actor, "max_hp", 1));
        if (Set.of("adrenaline_rush", "solemnity", "absolution", "toxin_trickery").contains(skill)) {
            score += Math.max(0, maxHp - actorHp) * (skill.equals("solemnity") ? .75 : .35);
            if (Json.boolVal(actor, "at_deaths_door", false)) score += 10;
            if (number(actor, "stress", 0) > 80 && skill.equals("solemnity")) score += 5;
        }
        if (Set.of("bolster", "battle_ballad", "command", "bulwark_of_faith").contains(skill)) score += round <= 2 ? 9 : 4;
        if (skill.equals("transform") && round == 1) score += 5;
        if (skill.equals("serpents_sway") && actorHp / maxHp < .6) score += 4;
        if (skill.equals("move")) score -= 5;
        return score;
    }

    private static boolean hasDots(Map<String, Object> unit) {
        Object dots = unit.get("dots");
        return dots instanceof List<?> list && !list.isEmpty();
    }

    private static boolean hasDotKind(Map<String, Object> unit, String kind) {
        Object dots = unit.get("dots");
        if (!(dots instanceof List<?> list)) return false;
        for (Object item : list) {
            if (item instanceof Map<?, ?> dot && kind.equals(String.valueOf(dot.get("kind")))) return true;
        }
        return false;
    }

    private static double number(Map<String, Object> map, String key, double fallback) {
        Object value = map.get(key);
        return value instanceof Number n ? n.doubleValue() : fallback;
    }
}
