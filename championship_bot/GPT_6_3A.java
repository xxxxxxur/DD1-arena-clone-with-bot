package championship_bot;

import com.circus.bot.AbstractBot;
import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBot;
import com.circus.championship.DraftState.DraftSnapshot;
import com.circus.engine.ArenaEngine;
import com.circus.engine.ChanceOracle;
import com.circus.engine.ArenaEngine.SearchScratch;
import com.circus.engine.GameData;
import com.circus.engine.Models.*;
import com.circus.engine.StatKey;

import java.util.*;
import static com.circus.engine.Models.DOT_REGEN;
import static com.circus.engine.Models.DOT_HORROR;

/** 选禁和站位共用阵容表；战斗只在引擎提供的搜索副本上推演。 */
public class GPT_6_3A extends AbstractBot implements ChampionshipBot {
    public GPT_6_3A(BotContext ctx) {
        super(ctx);
    }

    public GPT_6_3A() {
        super("GPT_6_3A", (String) null);
    }

    @Override
    public String getChampionshipId() {
        return getClass().getName();
    }

    @Override
    public String getTier() {
        return "Custom";
    }

    @Override
    public String getBpStrategy() {
        return "custom";
    }

    @Override
    public String getLabelZh() {
        return getName();
    }

    @Override
    public String getLabelEn() {
        return getName();
    }

    private static final String CRUSADER = "crusader";
    private static final String HIGHWAYMAN = "highwayman";
    private static final String BOUNTY_HUNTER = "bounty_hunter";
    private static final String HOUNDMASTER = "houndmaster";
    private static final String MAN_AT_ARMS = "man_at_arms";
    private static final String HELLION = "hellion";
    private static final String LEPER = "leper";
    private static final String FLAGELLANT = "flagellant";
    private static final String SHIELDBREAKER = "shieldbreaker";
    private static final String ABOMINATION = "abomination";
    private static final String GRAVE_ROBBER = "grave_robber";
    private static final String JESTER = "jester";
    private static final String OCCULTIST = "occultist";
    private static final String PLAGUE_DOCTOR = "plague_doctor";
    private static final String VESTAL = "vestal";
    private static final String ARBALEST = "arbalest";
    private static final String MUSKETEER = "musketeer";
    private static final String ANTIQUARIAN = "antiquarian";

    private static final List<String> FRONT_TO_BACK = List.of(
            LEPER, HELLION, HIGHWAYMAN, SHIELDBREAKER, FLAGELLANT, CRUSADER,
            BOUNTY_HUNTER, ABOMINATION, HOUNDMASTER, JESTER, MAN_AT_ARMS, GRAVE_ROBBER,
            VESTAL, PLAGUE_DOCTOR, OCCULTIST, MUSKETEER, ARBALEST, ANTIQUARIAN);

    // 阵容用前排到后排的顺序表示。分值为多阵容对打后的相对优先级，
    // 同一套站位既参与选禁估计，也直接用于最终配装。
    private record Lineup(int rating, List<String> order) {
        Lineup(int rating, String... heroes) {
            this(rating, List.of(heroes));
        }

        boolean available(List<String> picks, List<String> pool) {
            if (!order.containsAll(picks)) return false;
            for (String id : order) {
                if (!picks.contains(id) && !pool.contains(id)) return false;
            }
            return true;
        }
    }

    private static final List<Lineup> BOOK = List.of(
            // 十字军 + 赏金：眩晕后接终结，三号位也能钩人。
            new Lineup(97, ABOMINATION, CRUSADER, BOUNTY_HUNTER, ARBALEST),
            new Lineup(91, ABOMINATION, CRUSADER, BOUNTY_HUNTER, VESTAL),
            new Lineup(79, CRUSADER, BOUNTY_HUNTER, JESTER, VESTAL),
            new Lineup(90, CRUSADER, BOUNTY_HUNTER, ARBALEST, VESTAL),
            new Lineup(102, LEPER, CRUSADER, BOUNTY_HUNTER, ARBALEST),
            new Lineup(89, LEPER, CRUSADER, BOUNTY_HUNTER, VESTAL),
            new Lineup(100, LEPER, CRUSADER, BOUNTY_HUNTER, HOUNDMASTER),
            new Lineup(98, LEPER, CRUSADER, BOUNTY_HUNTER, MUSKETEER),
            new Lineup(94, LEPER, CRUSADER, BOUNTY_HUNTER, GRAVE_ROBBER),
            new Lineup(86, CRUSADER, BOUNTY_HUNTER, JESTER, ARBALEST),
            new Lineup(103, ABOMINATION, CRUSADER, BOUNTY_HUNTER, MUSKETEER),
            new Lineup(90, CRUSADER, BOUNTY_HUNTER, HOUNDMASTER, VESTAL),
            new Lineup(84, CRUSADER, BOUNTY_HUNTER, GRAVE_ROBBER, VESTAL),
            new Lineup(88, CRUSADER, BOUNTY_HUNTER, GRAVE_ROBBER, ARBALEST),
            new Lineup(93, CRUSADER, BOUNTY_HUNTER, HOUNDMASTER, ARBALEST),
            new Lineup(79, CRUSADER, BOUNTY_HUNTER, JESTER, MUSKETEER),
            new Lineup(82, CRUSADER, BOUNTY_HUNTER, MUSKETEER, VESTAL),
            new Lineup(84, CRUSADER, BOUNTY_HUNTER, GRAVE_ROBBER, MUSKETEER),
            new Lineup(85, CRUSADER, BOUNTY_HUNTER, HOUNDMASTER, MUSKETEER),
            new Lineup(76, LEPER, CRUSADER, BOUNTY_HUNTER, ANTIQUARIAN),
            new Lineup(72, CRUSADER, BOUNTY_HUNTER, JESTER, GRAVE_ROBBER),
            new Lineup(94, ABOMINATION, CRUSADER, BOUNTY_HUNTER, GRAVE_ROBBER),
            new Lineup(88, ABOMINATION, CRUSADER, BOUNTY_HUNTER, HOUNDMASTER),

            // 缺赏金时，用高伤害或谢幕完成击杀。
            new Lineup(84, ABOMINATION, CRUSADER, JESTER, VESTAL),
            new Lineup(87, CRUSADER, ABOMINATION, ARBALEST, VESTAL),
            new Lineup(88, CRUSADER, JESTER, ABOMINATION, ARBALEST),
            new Lineup(79, CRUSADER, JESTER, ARBALEST, VESTAL),
            new Lineup(79, LEPER, CRUSADER, JESTER, VESTAL),
            new Lineup(74, LEPER, CRUSADER, ABOMINATION, VESTAL),
            new Lineup(80, CRUSADER, ABOMINATION, GRAVE_ROBBER, VESTAL),
            new Lineup(78, LEPER, CRUSADER, ABOMINATION, ARBALEST),
            new Lineup(87, LEPER, CRUSADER, JESTER, ARBALEST),
            new Lineup(76, CRUSADER, HOUNDMASTER, ARBALEST, VESTAL),
            new Lineup(81, CRUSADER, ABOMINATION, GRAVE_ROBBER, ARBALEST),
            new Lineup(78, CRUSADER, ABOMINATION, JESTER, MUSKETEER),
            new Lineup(74, CRUSADER, JESTER, GRAVE_ROBBER, VESTAL),
            new Lineup(74, CRUSADER, JESTER, GRAVE_ROBBER, ARBALEST),
            new Lineup(77, LEPER, CRUSADER, GRAVE_ROBBER, VESTAL),
            new Lineup(70, CRUSADER, JESTER, GRAVE_ROBBER, MUSKETEER),
            new Lineup(72, CRUSADER, ABOMINATION, GRAVE_ROBBER, MUSKETEER),
            new Lineup(89, LEPER, CRUSADER, GRAVE_ROBBER, ARBALEST),
            new Lineup(76, LEPER, CRUSADER, HOUNDMASTER, VESTAL),
            new Lineup(74, CRUSADER, JESTER, HOUNDMASTER, VESTAL),
            new Lineup(73, CRUSADER, HOUNDMASTER, GRAVE_ROBBER, VESTAL),
            new Lineup(78, LEPER, CRUSADER, JESTER, MUSKETEER),
            new Lineup(72, CRUSADER, HOUNDMASTER, JESTER, MUSKETEER),
            new Lineup(77, LEPER, CRUSADER, HOUNDMASTER, MUSKETEER),
            new Lineup(82, LEPER, CRUSADER, GRAVE_ROBBER, MUSKETEER),
            new Lineup(87, ABOMINATION, CRUSADER, HOUNDMASTER, VESTAL),
            new Lineup(82, ABOMINATION, CRUSADER, HOUNDMASTER, ARBALEST),
            new Lineup(79, ABOMINATION, CRUSADER, HOUNDMASTER, MUSKETEER),
            new Lineup(81, LEPER, CRUSADER, HOUNDMASTER, GRAVE_ROBBER),

            // 缺十字军时，后排优先补充救援和解控。
            new Lineup(84, ABOMINATION, BOUNTY_HUNTER, ARBALEST, VESTAL),
            new Lineup(79, ABOMINATION, JESTER, BOUNTY_HUNTER, VESTAL),
            new Lineup(86, ABOMINATION, BOUNTY_HUNTER, GRAVE_ROBBER, VESTAL),
            new Lineup(84, LEPER, BOUNTY_HUNTER, ABOMINATION, ARBALEST),
            new Lineup(83, LEPER, BOUNTY_HUNTER, ABOMINATION, VESTAL),
            new Lineup(79, JESTER, BOUNTY_HUNTER, ABOMINATION, ARBALEST),
            new Lineup(80, LEPER, BOUNTY_HUNTER, JESTER, VESTAL),
            new Lineup(79, ABOMINATION, BOUNTY_HUNTER, MUSKETEER, VESTAL),
            new Lineup(80, ABOMINATION, BOUNTY_HUNTER, GRAVE_ROBBER, ARBALEST),
            new Lineup(76, LEPER, JESTER, BOUNTY_HUNTER, ARBALEST),
            new Lineup(75, BOUNTY_HUNTER, JESTER, ARBALEST, VESTAL),
            new Lineup(80, LEPER, BOUNTY_HUNTER, GRAVE_ROBBER, VESTAL),
            new Lineup(81, LEPER, BOUNTY_HUNTER, GRAVE_ROBBER, ARBALEST),
            new Lineup(77, ABOMINATION, BOUNTY_HUNTER, GRAVE_ROBBER, MUSKETEER),
            new Lineup(71, BOUNTY_HUNTER, JESTER, GRAVE_ROBBER, VESTAL),
            new Lineup(70, BOUNTY_HUNTER, JESTER, GRAVE_ROBBER, ARBALEST),
            new Lineup(68, BOUNTY_HUNTER, JESTER, GRAVE_ROBBER, MUSKETEER),
            new Lineup(67, BOUNTY_HUNTER, HOUNDMASTER, JESTER, MUSKETEER),
            new Lineup(82, LEPER, BOUNTY_HUNTER, HOUNDMASTER, VESTAL),
            new Lineup(90, LEPER, BOUNTY_HUNTER, HOUNDMASTER, ARBALEST),
            new Lineup(85, LEPER, BOUNTY_HUNTER, HOUNDMASTER, MUSKETEER),
            new Lineup(79, LEPER, BOUNTY_HUNTER, GRAVE_ROBBER, MUSKETEER),
            new Lineup(87, ABOMINATION, BOUNTY_HUNTER, HOUNDMASTER, ARBALEST),
            new Lineup(81, ABOMINATION, BOUNTY_HUNTER, HOUNDMASTER, VESTAL),
            new Lineup(79, ABOMINATION, BOUNTY_HUNTER, HOUNDMASTER, MUSKETEER),
            new Lineup(82, LEPER, BOUNTY_HUNTER, MUSKETEER, ARBALEST),

            // 双核都不可用。
            new Lineup(76, ABOMINATION, JESTER, ARBALEST, VESTAL),
            new Lineup(71, LEPER, ABOMINATION, JESTER, VESTAL),
            new Lineup(72, ABOMINATION, JESTER, GRAVE_ROBBER, VESTAL),
            new Lineup(73, LEPER, JESTER, ARBALEST, VESTAL),
            new Lineup(70, LEPER, ABOMINATION, ARBALEST, VESTAL),
            new Lineup(68, ABOMINATION, JESTER, GRAVE_ROBBER, ARBALEST),
            new Lineup(66, LEPER, JESTER, GRAVE_ROBBER, ARBALEST),
            new Lineup(64, LEPER, ABOMINATION, GRAVE_ROBBER, MUSKETEER)
    );

    private static final List<String> PRIORITY = List.of(
            CRUSADER, BOUNTY_HUNTER, LEPER, ABOMINATION, ARBALEST, MUSKETEER,
            VESTAL, GRAVE_ROBBER, HOUNDMASTER, JESTER, SHIELDBREAKER, FLAGELLANT,
            HIGHWAYMAN, HELLION, ANTIQUARIAN, OCCULTIST, PLAGUE_DOCTOR, MAN_AT_ARMS);

    @Override
    public List<String> chooseDraftAction(DraftSnapshot snapshot, int seat, long seed) {
        return switch (snapshot.step()) {
            case P1 -> List.of(opening(snapshot));
            case B1 -> List.of(ban(snapshot));
            case P2, P3 -> complete(snapshot);
            default -> List.of();
        };
    }

    private static String opening(DraftSnapshot draft) {
        List<String> legal = draft.legalHeroes();
        // 前两局各自保住一位能承伤、打乱敌方站位的前排。
        // 把十字军和赏金尽量留到 P3，避免自锁。
        if (draft.seriesGame() < 3) {
            for (String id : List.of(ABOMINATION, LEPER, ARBALEST, MUSKETEER)) {
                if (legal.contains(id)) return id;
            }
        }
        // 少了弩手和修女时，先保住有全站位救援能力的十字军。
        if (legal.contains(CRUSADER) && !legal.contains(VESTAL) && !legal.contains(ARBALEST)) return CRUSADER;
        for (String id : List.of(CRUSADER, BOUNTY_HUNTER)) {
            if (legal.contains(id) && draft.enemySelfLocks().contains(id)) return id;
        }
        for (String id : PRIORITY) {
            if (legal.contains(id)) return id;
        }
        return legal.getFirst();
    }

    private static String ban(DraftSnapshot draft) {
        List<String> enemy = draft.enemyPicks();
        List<Lineup> plans = new ArrayList<>();
        for (Lineup team : BOOK) {
            if (!team.order.containsAll(draft.myPicks())) continue;
            if (Collections.disjoint(team.order, draft.mySelfLocks())) plans.add(team);
        }
        String choice = draft.legalHeroes().getFirst();
        int best = Integer.MIN_VALUE;
        for (String target : draft.legalHeroes()) {
            if (draft.enemySelfLocks().contains(target)) continue;
            int threat = switch (target) {
                case CRUSADER, BOUNTY_HUNTER -> 18;
                case ABOMINATION, LEPER -> 17;
                case ARBALEST -> 14;
                case MUSKETEER, VESTAL -> 12;
                case GRAVE_ROBBER, HOUNDMASTER, JESTER -> 9;
                default -> 3;
            };
            if (ARBALEST.equals(target) && (enemy.contains(BOUNTY_HUNTER) || enemy.contains(MUSKETEER))) threat += 6;
            if (BOUNTY_HUNTER.equals(target) && (enemy.contains(ARBALEST) || enemy.contains(MUSKETEER))) threat += 4;
            if (LEPER.equals(target) && enemy.contains(CRUSADER)) threat += 4;
            if (draft.mySelfLocks().contains(target)) threat += 9;
            // 若对方只剩一名主力远程输出，优先切断标记和后排点杀的组合。
            if (enemy.contains(ABOMINATION) || enemy.contains(LEPER) || enemy.contains(BOUNTY_HUNTER)) {
                if (ARBALEST.equals(target) && draft.enemySelfLocks().contains(MUSKETEER)) threat += 11;
                if (MUSKETEER.equals(target) && draft.enemySelfLocks().contains(ARBALEST)) threat += 11;
            }

            // 禁用对双方生效。在最佳阵容和对手同时再禁一人的最坏结果之间取舍。
            int peak = 0;
            int floor = Integer.MAX_VALUE;
            for (String other : draft.legalHeroes()) {
                int available = 0;
                for (Lineup team : plans) {
                    if (team.rating <= available || team.order.contains(target)) continue;
                    if (!team.order.contains(other)) available = team.rating;
                }
                peak = Math.max(peak, available);
                floor = Math.min(floor, available);
            }
            int score = threat + 2 * peak + floor;
            if (score > best) {
                best = score;
                choice = target;
            }
        }
        return choice;
    }

    private static int counterValue(Lineup team, List<String> enemy) {
        int score = team.rating;
        if (team.order.contains(ARBALEST)) {
            // 照明弹能解控、清标记；优先用来保护前排双核。
            for (String id : enemy) {
                score += switch (id) {
                    case CRUSADER, ABOMINATION, VESTAL, BOUNTY_HUNTER, MAN_AT_ARMS -> 2;
                    case MUSKETEER, ARBALEST, HOUNDMASTER, OCCULTIST, GRAVE_ROBBER -> 1;
                    default -> 0;
                };
            }
        }
        if (team.order.contains(BOUNTY_HUNTER) && (enemy.contains(VESTAL) || enemy.contains(ARBALEST))) score += 4;
        if (team.order.contains(JESTER) && (enemy.contains(FLAGELLANT) || enemy.contains(LEPER))) score += 5;
        if (team.order.contains(VESTAL) && (enemy.contains(HOUNDMASTER) || enemy.contains(ANTIQUARIAN))) score += 5;
        return score;
    }

    // P2 会和 P1 一起自锁。到第二局时，可以直接比较每种选择留给决胜局
    // 的最强阵容，并分别考虑两个前排核心被禁的情况。
    private static int reserve(DraftSnapshot draft, String pick) {
        if (draft.seriesGame() == 3) return 0;
        if (draft.seriesGame() == 1) {
            return switch (pick) {
                case CRUSADER, BOUNTY_HUNTER -> -26;
                case LEPER, ABOMINATION -> -13;
                case ARBALEST -> -3;
                default -> 0;
            };
        }
        int best = 0;
        int noCrusader = 0;
        int noHunter = 0;
        for (Lineup team : BOOK) {
            if (team.order.contains(pick) || !Collections.disjoint(team.order, draft.myPicks())) continue;
            if (!Collections.disjoint(team.order, draft.mySelfLocks())) continue;
            best = Math.max(best, team.rating);
            if (!team.order.contains(CRUSADER)) noCrusader = Math.max(noCrusader, team.rating);
            if (!team.order.contains(BOUNTY_HUNTER)) noHunter = Math.max(noHunter, team.rating);
        }
        return (3 * best + noCrusader + noHunter) / 6;
    }

    private static List<String> complete(DraftSnapshot draft) {
        List<String> legal = draft.legalHeroes();
        int need = draft.step().requiredCount;
        Map<String, Integer> future = new HashMap<>();
        if (need == 1) {
            for (String id : legal) future.put(id, reserve(draft, id));
        }
        int best = Integer.MIN_VALUE;
        List<String> choice = new ArrayList<>(need);
        for (Lineup team : BOOK) {
            if (!team.available(draft.myPicks(), legal)) continue;
            int score = counterValue(team, draft.enemyPicks());
            if (need == 1) {
                for (String id : team.order) {
                    if (!legal.contains(id)) continue;
                    int adjusted = score + future.get(id);
                    if (adjusted > best) {
                        best = adjusted;
                        choice.clear();
                        choice.add(id);
                    }
                }
            } else if (score > best) {
                best = score;
                choice.clear();
                for (String id : team.order) {
                    if (legal.contains(id)) choice.add(id);
                }
            }
        }
        for (String id : PRIORITY) {
            if (choice.size() >= need) break;
            if (legal.contains(id) && !choice.contains(id)) choice.add(id);
        }
        return choice;
    }

    @Override
    public TeamConfig buildLoadout(List<String> pickedHeroes, DraftSnapshot snapshot, int seat, long seed) {
        List<String> order = formation(pickedHeroes);
        List<HeroLoadout> roster = new ArrayList<>();
        for (String id : order) {
            roster.add(equip(id, roster.size() + 1, snapshot.enemyPicks()));
        }
        return new TeamConfig(getName() + " G" + snapshot.seriesGame(), roster);
    }

    private static List<String> formation(List<String> picks) {
        for (Lineup team : BOOK) {
            if (team.order.containsAll(picks)) return team.order;
        }
        List<String> order = new ArrayList<>(picks);
        order.sort(Comparator.comparingInt(FRONT_TO_BACK::indexOf));
        return order;
    }

    private static HeroLoadout equip(String id, int rank, List<String> enemy) {
        String variant = "ABCD".substring(rank - 1, rank);
        return switch (id) {
            case LEPER -> kit(id, variant, "gladiator_mask", "eagle_eye_talisman",
                    "chop", "hew", "focus", "solemnity");
            case HELLION -> kit(id, variant, "executioner_halberd", "eagle_eye_talisman",
                    "wicked_hack", "iron_swan", "breakthru", "adrenaline_rush");
            case HIGHWAYMAN -> kit(id, variant, "parrying_dagger", "the_finisher",
                    "wicked_slice", "pistol_shot", "point_blank_shot", "duelist_advance");
            case SHIELDBREAKER -> kit(id, variant, "graceful_anklet", "the_finisher",
                    "pierce", "break_guard", "single_out", "serpents_sway");
            case FLAGELLANT -> kit(id, variant, "gauntlet_of_absolution", "last_breath_collar",
                    "punish", "rain_of_sorrows", "exsanguinate", "redeem");
            case CRUSADER -> kit(id, variant, "sacred_blade", "monkey_paw",
                    "zealous_accusation", "stunning_blow", "holy_lance", "battle_heal");
            case BOUNTY_HUNTER -> kit(id, variant, "grappling_mits", "the_finisher",
                    rank <= 2 ? "uppercut" : "collect_bounty", "come_hither", "finish_him", "hook_and_slice");
            case ABOMINATION -> {
                SkillDef[] all = GameData.get().heroes.get(id).skills;
                List<String> skills = Arrays.stream(all).map(skill -> skill.id).toList();
                yield new HeroLoadout(id, skills, List.of("shattered_padlock", "gladiator_helmet"), variant, "");
            }
            case HOUNDMASTER -> kit(id, variant, "training_whistle", "monkey_paw",
                    "hounds_rush", "hounds_harry", "lick_wounds", "guard_dog");
            case JESTER -> kit(id, variant, "reaper_shroud", "eagle_eye_talisman",
                    "heroic_end", "dirk_stab", "harvest", "slice_off");
            case MAN_AT_ARMS -> kit(id, variant, "shield_spike", "insignia_of_rank",
                    "bellow", "defender", "bolster", "retribution");
            case GRAVE_ROBBER -> kit(id, variant, "cloak_and_dagger", "the_finisher",
                    "pick", "lunge", "shadow_fade", "flashing_daggers");
            case VESTAL -> {
                // 对能连续打乱后排的组合留位移抗性；否则强化群体回复。
                boolean pull = enemy.contains(SHIELDBREAKER) || enemy.contains(OCCULTIST);
                String item = pull ? "exotic_snuff" : "idol_of_purity";
                yield kit(id, variant, "silver_syringe", item,
                        "judgement", "dazzling_light", "divine_grace", "gods_comfort");
            }
            case PLAGUE_DOCTOR -> kit(id, variant, "volatile_concoction", "acrid_vial",
                    "noxious_blast", "plague_grenade", "battlefield_medicine", "disorienting_blast");
            case OCCULTIST -> kit(id, variant, "fleshbound_grimoire", "hand_of_glory",
                    "disruptive_curse", "abyssal_artillery", "stygian_embrace", "wyrd_reconstruction");
            case MUSKETEER -> kit(id, variant, "minie_ball", "the_finisher",
                    "aimed_shot", "buckshot", "patch_up", "sidearm");
            case ARBALEST -> kit(id, variant, "piercing_quarrel", "the_finisher",
                    "sniper_shot", "bola", "battlefield_bandage", "flare");
            case ANTIQUARIAN -> kit(id, variant, "materia_pestis", "black_diamond_mirror",
                    "festering_vapours", "cower", "fortifying_vapours", "invigorating_vapours");
            default -> throw new IllegalArgumentException(id);
        };
    }

    private static HeroLoadout kit(String id, String variant, String firstItem, String secondItem,
                                   String... skills) {
        return new HeroLoadout(id, List.of(skills), List.of(firstItem, secondItem), variant, "");
    }

    // 标尺由自建阵容对局校准。除了存活人数，还要算本轮剩余行动数：
    // 一个未行动的英雄被击杀或被晕，与其打完以后再动手并不等价。
    private static double evaluate(GameState state, int ownTeam) {
        if (state.finished) {
            if (state.winner == null) return 0;
            return state.winner == ownTeam ? 254 : -254;
        }
        double score = state.activeTeam == ownTeam ? 6 : -6;
        int lead = 0;
        for (int team = 0; team < 2; team++) {
            int sign = team == ownTeam ? 1 : -1;
            List<UnitState> heroes = state.teams[team];
            for (int i = 0; i < heroes.size(); i++) {
                UnitState unit = heroes.get(i);
                if (!unit.alive || unit.isCorpse) continue;
                lead += sign;
                score += sign * value(unit);
            }
        }
        // 第一次形成多打少时，回合末往往能连动，且对方治疗和输出不能兼顾。
        score += 30 * Integer.signum(lead);
        // 已有大优势时，防止一次小概率的暴击收益掩盖丢人的风险。
        return score / (1 + Math.abs(score) / 390);
    }

    private static double value(UnitState unit) {
        boolean ready = !unit.actedThisRound && !unit.stunned;
        double score = switch (unit.heroId) {
            case CRUSADER -> 58;
            case VESTAL -> 50;
            case BOUNTY_HUNTER -> 52;
            case ARBALEST -> 47;
            case ABOMINATION, HOUNDMASTER, MUSKETEER, GRAVE_ROBBER -> 43;
            case LEPER -> 49;
            case ANTIQUARIAN, SHIELDBREAKER, FLAGELLANT -> 32;
            case MAN_AT_ARMS, PLAGUE_DOCTOR, OCCULTIST -> 21;
            case JESTER -> {
                boolean hasFinale = unit.equippedSkills.contains("heroic_end")
                        && unit.skillUses.getOrDefault("heroic_end", 0) == 0;
                if (!hasFinale) yield 22;
                double charge = Math.min(1.6, unit.finaleBonusPct);
                yield 42 + 12 * charge + (unit.rank <= 2 ? 6 : 0);
            }
            default -> 30;
        };
        int formation = positionValue(unit);
        score += formation;
        if (!unit.actedThisRound) score += 19;
        // 即便已行动，眩晕也会占用下一次出手；晕眩只延迟出手。
        if (unit.stunned) score -= 21;
        if (unit.dazed) score -= 5;
        if (ready) {
            score += switch (unit.heroId) {
                case ABOMINATION, CRUSADER, VESTAL -> 5;
                case BOUNTY_HUNTER -> 4;
                default -> 0;
            };
            if (formation < -6) score -= 4;
        }
        if (FLAGELLANT.equals(unit.heroId) && unit.hp < 0.4 * unit.maxHp) score += 10;

        double later = 0;
        int tick = 0;
        double stress = unit.stress;
        for (int i = 0; i < unit.dots.size(); i++) {
            ActiveDot dot = unit.dots.get(i);
            if (dot.kind == DOT_HORROR) {
                stress += dot.amount * Math.min(2, dot.roundsLeft);
            } else {
                int amount = dot.kind == DOT_REGEN ? dot.amount : -dot.amount;
                tick += amount;
                later += amount * Math.min(3, dot.roundsLeft - 1);
            }
        }
        // DoT 在行动时结算，只能压到死门，不能直接致死。
        double hp = unit.hp + tick + 0.46 * later;
        hp = Math.max(0, Math.min(unit.maxHp, hp));
        score += 0.72 * hp + 0.65 * Math.min(20, hp);
        if (unit.atDeathsDoor) {
            score -= 25 + 0.48 * unit.deathblowResPenalty;
            if (tick > 0) score += 7;
            if (unit.stunned) score -= 4;
            if (unit.rank == 4) score += 5;
        } else if (unit.hp + tick <= 0) {
            score -= unit.actedThisRound ? 4 : 9;
        }
        if (unit.isAfflicted) score -= 5;
        if (unit.isVirtuous) score += 9;
        score -= 0.032 * stress + 0.24 * Math.max(0, stress - 95);
        if (stress > 170) score -= 0.32 * (stress - 170);
        score += 7 * unit.aegisBlocks;
        if (unit.riposteRounds > 0) score += 4 + 2 * unit.riposteRounds;
        if (unit.markedRounds > 0) score -= 4 + Math.min(3, unit.markedRounds);
        if (unit.guardedByUid != null) score += hp < 10 ? 13 : 4;
        if (unit.stealthRounds > 0) score += hp < 10 ? 13 : 5;

        // 饰品的固定加成已经反映在配装与行动结果里，只计战斗中新加的效果。
        for (int i = unit.buffs.size() - 1; i >= 0; i--) {
            ActiveBuff buff = unit.buffs.get(i);
            if (buff.roundsLeft < 0 && buff.source != null && buff.source.startsWith("trinket:")) break;
            if (buff.condBit == StatKey.COND_GUARDED && unit.guardedByUid == null) continue;
            if (buff.condBit == StatKey.COND_STEALTHED && unit.stealthRounds == 0) continue;
            double weight = switch (buff.statId) {
                case StatKey.DMG_PCT -> 17;
                case StatKey.CRIT -> 0.22;
                case StatKey.ACC -> 0.12;
                case StatKey.DODGE -> 0.19;
                case StatKey.PROT -> 17;
                case StatKey.DEATHBLOW_RES -> 0.24;
                case StatKey.DEATHBLOW_CHANCE -> 0.20;
                case StatKey.STRESS_RES -> 0.05;
                case StatKey.STUN_RES -> 0.04;
                case StatKey.HEAL_DONE_PCT -> 7;
                case StatKey.RAKE_DMG_PCT -> 14;
                default -> 0;
            };
            double scale = buff.roundsLeft < 0 ? 1.2 : Math.min(1, buff.roundsLeft * 0.4);
            score += weight * buff.value * scale;
        }
        return Math.max(2, score);
    }

    private static int positionValue(UnitState unit) {
        int rank = unit.rank;
        return switch (unit.heroId) {
            case LEPER -> rank <= 2 ? 0 : -17;
            case MUSKETEER, ARBALEST -> rank >= 3 ? 0 : -13;
            case VESTAL -> switch (rank) {
                case 1 -> -22;
                case 2 -> -10;
                default -> 0;
            };
            case BOUNTY_HUNTER -> switch (rank) {
                case 1 -> -4;
                case 4 -> -14;
                default -> 0;
            };
            case ABOMINATION -> rank == 4 ? -15 : 0;
            case CRUSADER -> rank > 2 ? -6 : 0;
            case GRAVE_ROBBER -> rank >= 3 ? 5 : 0;
            case HOUNDMASTER -> rank == 1 ? -5 : 0;
            case FLAGELLANT -> rank > 2 ? -10 : 0;
            case HELLION -> switch (rank) {
                case 1 -> 2;
                case 2 -> 0;
                default -> -6;
            };
            case PLAGUE_DOCTOR, OCCULTIST, ANTIQUARIAN -> rank < 3 ? -7 : 0;
            default -> 0;
        };
    }

    // 将 [0,1) 按事件的实际概率分段，落入某段后在段内重新归一化。
    // 命中、眩晕和致死共用主分段；伤害骰和次要效果单独采样，避免稀释关键检定。
    private static final class Rolls implements ChanceOracle {
        private static final int MAIN = 0;
        private static final int POWER = 1;
        private static final int EFFECT = 2;
        private final double[] points = new double[3];
        boolean variable;

        void reset(double outcome, double damage, double effect) {
            points[MAIN] = outcome;
            points[POWER] = damage;
            points[EFFECT] = effect;
            variable = false;
        }

        @Override
        public boolean bernoulliPct(double percent, EventKind kind) {
            if (percent >= 100) return true;
            if (percent <= 0) return false;
            variable = true;
            double probability = percent * 0.01;
            int lane = switch (kind) {
                case HIT, DEATHBLOW, STUN, MOVE, DAZE -> MAIN;
                case CRIT -> POWER;
                default -> EFFECT;
            };
            double point = points[lane];
            boolean success = point < probability;
            points[lane] = success ? point / probability : (point - probability) / (1 - probability);
            return success;
        }

        @Override
        public int uniformInt(int limit, EventKind kind) {
            if (limit <= 1) return 0;
            variable = true;
            boolean damage = kind == EventKind.DAMAGE_ROLL || kind == EventKind.HEAL_ROLL;
            int lane = damage ? POWER : EFFECT;
            double scaled = points[lane] * limit;
            int result = Math.min(limit - 1, (int) scaled);
            points[lane] = scaled - result;
            return result;
        }

        @Override
        public int uniformIntInclusive(int low, int high, EventKind kind) {
            return low + uniformInt(high - low + 1, kind);
        }

        @Override
        public int damageRoll(int low, int high, double scale, int hp) {
            int raw = uniformIntInclusive(low, high, EventKind.DAMAGE_ROLL);
            return Math.max(1, (int) Math.ceil(raw * scale));
        }
    }

    // 每 16 次推演检查墙钟。冷启动、调度和裁判校验保留约 100ms 余量。
    private static final int NODE_LIMIT = 72_000;
    private static final long THINK_NANOS = 148_000_000L;

    @Override
    public Action chooseAction(Observation obs, ArenaEngine engine) {
        long deadline = System.nanoTime() + THINK_NANOS;
        return new Search(obs.viewerTeam, deadline).choose(engine, obs.legalActions);
    }

    private static final class Option {
        final Action action;
        final double immediate;
        double total;
        double score;

        Option(Action action, double immediate) {
            this.action = action;
            this.immediate = immediate;
            score = immediate;
        }
    }

    private static final class Search {
        private static final int HORIZON = 9;
        private static final int ROOT_SAMPLES = 31;
        private static final int REPLY_SAMPLES = 3;
        private static final Comparator<Option> BEST_FIRST =
                Comparator.comparingDouble((Option option) -> option.score).reversed();
        private static final double DISCOUNT = 0.89;
        private final SearchScratch[] scratch = new SearchScratch[HORIZON + 1];
        private final Rolls rolls = new Rolls();

        // 每轮给所有候选动作相同的一组情景，只用于比较，不使用实战随机数。
        private final SplittableRandom worlds = new SplittableRandom(76243);
        private final double[] outcomes = new double[HORIZON];
        private final double[] damage = new double[HORIZON];
        private final double[] effects = new double[HORIZON];
        private final long deadline;
        private final int ownTeam;
        private int nodes;
        private boolean stopped;

        Search(int ownTeam, long deadline) {
            this.ownTeam = ownTeam;
            this.deadline = deadline;
        }

        private ArenaEngine play(ArenaEngine engine, int ply, Action action) {
            if (scratch[ply] == null) scratch[ply] = new SearchScratch();
            ArenaEngine sim = engine.cloneForSearch(scratch[ply]);
            sim.chanceOracle = rolls;
            sim.stepLegalForSearch(action);
            if ((++nodes & 15) == 0 && (nodes >= NODE_LIMIT || System.nanoTime() >= deadline
                    || Thread.currentThread().isInterrupted())) {
                stopped = true;
            }
            return sim;
        }

        private static double fraction(double x) {
            return x - Math.floor(x);
        }

        private double expected(ArenaEngine engine, int ply, Action action, double offset) {
            // 根节点细分概率，后续双方用相同的三点近似择招。步长与样本数互质，
            // 让伤害骰和次要效果都能遍历各自的分位区间。
            int samples = ply == 0 ? ROOT_SAMPLES : REPLY_SAMPLES;
            int stride = ply == 0 ? 12 : 1;
            int effectStride = ply == 0 ? 7 : 2;
            double sum = 0;
            for (int i = 0; i < samples; i++) {
                double quantile = (i + 0.5) / samples;
                double damagePoint = fraction((i * stride + offset) / samples);
                rolls.reset(quantile, damagePoint, fraction(quantile * effectStride + 0.19));
                ArenaEngine sim = play(engine, ply, action);
                double value = evaluate(sim.state, ownTeam);
                if (i == 0 && !rolls.variable) return value;
                sum += value;
                if (stopped) return sum / (i + 1);
            }
            return sum / samples;
        }

        private boolean skip(ArenaEngine engine, Action action) {
            if ("SURRENDER".equals(action.kind)) return true;
            if ("MOVE".equals(action.kind)) return positionValue(engine.findUnit(action.actorUid)) >= 0;
            return false;
        }

        // 每手先按多个结果的均值选招，再独立抽一个后继局面推进。
        // 用期望增量而非这一次抽样的伤害记分，降低暴击和死门骰子的噪声。
        private double future(ArenaEngine engine, Action action, int sample) {
            double accumulated = 0;
            double weight = 1;
            for (int ply = 0; ply < HORIZON; ply++) {
                rolls.reset(outcomes[ply], damage[ply], effects[ply]);
                ArenaEngine next = play(engine, ply, action);
                if (stopped || next.state.finished) break;
                int sign = next.state.activeTeam == ownTeam ? 1 : -1;
                double current = evaluate(next.state, ownTeam);
                double best = -Double.MAX_VALUE;
                action = null;
                double offset = fraction(0.5 + sample * 0.381966 + ply * 0.715);
                for (Action reply : next.getLegalActions()) {
                    if (skip(next, reply)) continue;
                    double score = sign * expected(next, ply + 1, reply, offset);
                    if (stopped) return 0;
                    if (score > best) {
                        best = score;
                        action = reply;
                    }
                }
                if (action == null) break;
                weight *= DISCOUNT;
                accumulated += weight * (sign * best - current);
                engine = next;
            }
            return accumulated;
        }

        Action choose(ArenaEngine engine, List<Action> legal) {
            if (legal.size() == 1) return legal.getFirst();
            List<Option> options = new ArrayList<>();
            for (Action action : legal) {
                if (skip(engine, action)) continue;
                double mean = expected(engine, 0, action, 0.5);
                if (stopped && !options.isEmpty()) break;
                options.add(new Option(action, mean));
            }
            if (options.isEmpty()) return legal.getFirst();
            options.sort(BEST_FIRST);
            int count = Math.min(7, options.size());
            while (count > 3 && options.get(count - 1).score < options.getFirst().score - 25) {
                count--;
            }
            int sample = 0;
            // 只在所有候选都完成相同数量的推演后更新排序，中断时用上轮的结果。
            while (count > 1 && sample < 80 && !stopped) {
                // 无理数步长依次覆盖首手的三个概率区间，深层再抽独立样本。
                outcomes[0] = fraction(0.43 + sample * 0.618033989);
                damage[0] = fraction(0.69 + sample * 0.414213562);
                effects[0] = fraction(0.78 + sample * 0.732050808);
                for (int ply = 1; ply < HORIZON; ply++) {
                    outcomes[ply] = worlds.nextDouble();
                    damage[ply] = worlds.nextDouble();
                    effects[ply] = worlds.nextDouble();
                }
                for (int i = 0; i < count; i++) {
                    Option option = options.get(i);
                    option.total += future(engine, option.action, sample);
                    if (stopped) return options.getFirst().action;
                }
                sample++;
                // 给即时均值留一个样本的权重，逐轮减半，集中计算领先的方案。
                for (int i = 0; i < count; i++) {
                    Option option = options.get(i);
                    option.score = option.immediate + option.total / (sample + 1.0);
                }
                options.subList(0, count).sort(BEST_FIRST);
                if (sample == 5 || sample == 13) {
                    count = Math.max(2, (count + 1) / 2);
                }
            }
            return options.getFirst().action;
        }
    }
}
