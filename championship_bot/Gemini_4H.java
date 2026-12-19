package championship_bot;

import com.circus.bot.AbstractBot;
import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBot;
import com.circus.championship.DraftState.DraftSnapshot;
import com.circus.engine.ArenaEngine;
import com.circus.engine.ChanceOracle;
import com.circus.engine.GameData;
import com.circus.engine.Models;
import com.circus.engine.Models.*;
import com.circus.engine.StatKey;

import java.util.*;

/**
 * 冠军赛 Bot（Gemini_4H）。
 * v4:
 *  - BO3 Fearless-Aware Dynamic BP (3 disjoint S+/S cores + 9 backup pivots + opponent-aware counter-bans)
 *  - Empirically Validated Adaptive Loadout & Optimal 24-Permutation Rank Solver
 *  - Stratified Van-der-Corput QMC ChanceOracle + Depth 3/4/5/6 Adaptive Minimax Search (TO=0)
 */
public class Gemini_4H extends AbstractBot implements ChampionshipBot {
    private static final long SOFT_BUDGET_NANOS = 172_000_000L; // 172ms soft stop
    private static final long HARD_BUDGET_NANOS = 195_000_000L; // 195ms hard stop (55ms safety margin)
    private static final double INF = 1e9;
    private static final double WIN_SCORE = 100_000.0;

    private static final double[] IRRATIONALS = {
        0.6180339887498949,
        0.7548776662466927,
        0.5698402909980532,
        0.4142135623730951,
        0.7320508075688772,
        0.2360679774997897,
        0.6457513110645906,
        0.3166247903553998,
        0.6055512754639893,
        0.1231056256176606,
        0.3588989435406735,
        0.7958315233127195,
        0.3851648071345040,
        0.5677643628300219,
        0.0827625302982197,
        0.4031242374328487,
        0.5574385243020007,
        0.8556546004010441,
    };

    private long hardDeadline;
    private int nodeCounter;
    private boolean timeUp;
    private final QmcOracle[] plyOracles = new QmcOracle[12];

    public Gemini_4H(BotContext ctx) {
        super(ctx);
        initOracles();
    }

    public Gemini_4H() {
        super("Gemini_4H", (String) null);
        initOracles();
    }

    private void initOracles() {
        for (int i = 0; i < plyOracles.length; i++) {
            plyOracles[i] = new QmcOracle();
        }
    }

    @Override
    public String getChampionshipId() {
        return getClass().getName();
    }

    @Override
    public String getTier() {
        return "Championship";
    }

    @Override
    public String getBpStrategy() {
        return "fearless_meta_adaptive";
    }

    @Override
    public String getLabelZh() {
        return getName();
    }

    @Override
    public String getLabelEn() {
        return getName();
    }

    // ==================== EMPIRICAL CHAMPIONSHIP BLUEPRINTS & META DATA ====================

    private record HeroSpec(String heroId, List<String> skills, List<String> trinkets) {}

    private record Blueprint(
        String id,
        double baseScore,
        String archetype, // "dance", "dodge_horror", "sb_mark", "stress", "burst"
        String p1,
        String p2,
        List<String> rankOrder, // R1..R4
        Map<String, HeroSpec> overrides // optional comp-specific overrides
    ) {
        Set<String> heroSet() {
            return new HashSet<>(rankOrder);
        }
    }

    private static final List<Blueprint> BLUEPRINTS = buildBlueprints();
    private static final Map<String, HeroSpec> DEFAULT_HERO_SPECS = buildDefaultHeroSpecs();
    private static final Map<String, Double> HERO_POWER = buildHeroPower();
    private static final Map<String, List<String>> COUNTER_BANS = buildCounterBans();

    private static List<Blueprint> buildBlueprints() {
        List<Blueprint> list = new ArrayList<>();

        // #1 S++ (11-1 = 91.7% in BO3, 70% vs @strong!): Super Dodge Horror v2
        // P1=abomination, P2=antiquarian, P3=[man_at_arms, plague_doctor] -> MAA & PD stay UNLOCKED for G2 & G3!
        list.add(new Blueprint(
            "super_dodge_v2", 106.0, "dodge_horror",
            "abomination", "antiquarian",
            List.of("man_at_arms", "abomination", "plague_doctor", "antiquarian"),
            Map.of(
                "man_at_arms", new HeroSpec("man_at_arms", List.of("bellow", "bolster", "defender", "rampart"), List.of("pitfighter_helm", "survivor_eyepatch")),
                "abomination", new HeroSpec("abomination", List.of("transform", "manacles", "vomit", "absolution", "rake", "rage", "slam"), List.of("wretch_cloak", "clasp_of_the_beast")),
                "plague_doctor", new HeroSpec("plague_doctor", List.of("blinding_gas", "plague_grenade", "disorienting_blast", "battlefield_medicine"), List.of("acrid_vial", "volatile_concoction")),
                "antiquarian", new HeroSpec("antiquarian", List.of("festering_vapours", "invigorating_vapours", "fortifying_vapours", "protect_me"), List.of("tears_of_the_lost", "black_diamond_mirror"))
            )
        ));

        // #2 S++ (8-0 = 100% with R2 Turn-1 Bulwark!): MAA + Crusader(R2!) + Abom(R3!) + PD(R4)
        // R2 Crusader casts Turn-1 Bulwark (+20% perm PROT!); R3 Abom casts Transform + Manacles/Vomit/Slam(fwd 1)!
        list.add(new Blueprint(
            "abom_crusader_maa_pd", 104.0, "dodge_horror",
            "abomination", "crusader",
            List.of("man_at_arms", "crusader", "abomination", "plague_doctor"),
            Map.of(
                "man_at_arms", new HeroSpec("man_at_arms", List.of("bellow", "bolster", "defender", "rampart"), List.of("pitfighter_helm", "survivor_eyepatch")),
                "crusader", new HeroSpec("crusader", List.of("bulwark_of_faith", "stunning_blow", "battle_heal", "holy_lance"), List.of("sacred_blade", "battle_scarred_helm")),
                "abomination", new HeroSpec("abomination", List.of("transform", "manacles", "vomit", "absolution", "rake", "rage", "slam"), List.of("wretch_cloak", "clasp_of_the_beast")),
                "plague_doctor", new HeroSpec("plague_doctor", List.of("blinding_gas", "plague_grenade", "disorienting_blast", "battlefield_medicine"), List.of("acrid_vial", "volatile_concoction"))
            )
        ));

        // #3 S++ Game-2 Core (8-2 = 80.0% in BO3!): HM MAA Occ PD — ZERO overlap with G1 {Abom, Antiq} & G3 {HWM, Crus}!
        // Picks P1=occultist, P2=houndmaster so P3=[man_at_arms, plague_doctor] NEVER get self-locked!
        list.add(new Blueprint(
            "g2_hm_maa_occ_pd", 103.5, "stress",
            "occultist", "houndmaster",
            List.of("man_at_arms", "houndmaster", "plague_doctor", "occultist"),
            Map.of(
                "man_at_arms", new HeroSpec("man_at_arms", List.of("bellow", "bolster", "defender", "rampart"), List.of("pitfighter_helm", "survivor_eyepatch")),
                "houndmaster", new HeroSpec("houndmaster", List.of("hounds_harry", "hounds_rush", "guard_dog", "whistle"), List.of("crimson_hook", "attack_whistle")),
                "plague_doctor", new HeroSpec("plague_doctor", List.of("blinding_gas", "plague_grenade", "disorienting_blast", "battlefield_medicine"), List.of("acrid_vial", "volatile_concoction")),
                "occultist", new HeroSpec("occultist", List.of("abyssal_artillery", "weakening_curse", "daemons_pull", "wyrd_reconstruction"), List.of("fleshbound_grimoire", "hand_of_glory"))
            )
        ));

        // #4 S++ Game-3 Core (72-79% meta WR, 12-4 vs Dodge Horror!): Dance Finisher — ZERO overlap with G1 & G2!
        list.add(new Blueprint(
            "dance_finisher", 102.5, "dance",
            "highwayman", "crusader",
            List.of("highwayman", "shieldbreaker", "crusader", "grave_robber"),
            Map.of(
                "highwayman", new HeroSpec("highwayman", List.of("point_blank_shot", "duelist_advance", "wicked_slice", "pistol_shot"), List.of("duelist_pistol", "the_finisher")),
                "shieldbreaker", new HeroSpec("shieldbreaker", List.of("pierce", "break_guard", "expose", "serpents_sway"), List.of("fang_talisman", "eagle_eye_talisman")),
                "crusader", new HeroSpec("crusader", List.of("holy_lance", "stunning_blow", "bulwark_of_faith", "battle_heal"), List.of("sacred_blade", "writ_of_execution")),
                "grave_robber", new HeroSpec("grave_robber", List.of("lunge", "shadow_fade", "thrown_dagger", "pick"), List.of("cloak_and_dagger", "well_balanced_stiletto"))
            )
        ));

        // #4b Pivot if PD banned in G2 (3-1 = 75% in BO3!): Crus HM MAA Occ!
        list.add(new Blueprint(
            "g2_crus_hm_maa_occ", 99.5, "stress",
            "occultist", "houndmaster",
            List.of("crusader", "man_at_arms", "houndmaster", "occultist"),
            Map.of(
                "crusader", new HeroSpec("crusader", List.of("bulwark_of_faith", "stunning_blow", "battle_heal", "holy_lance"), List.of("sacred_blade", "battle_scarred_helm")),
                "man_at_arms", new HeroSpec("man_at_arms", List.of("bellow", "bolster", "defender", "rampart"), List.of("pitfighter_helm", "survivor_eyepatch")),
                "houndmaster", new HeroSpec("houndmaster", List.of("hounds_harry", "hounds_rush", "guard_dog", "whistle"), List.of("crimson_hook", "attack_whistle")),
                "occultist", new HeroSpec("occultist", List.of("abyssal_artillery", "weakening_curse", "daemons_pull", "wyrd_reconstruction"), List.of("fleshbound_grimoire", "hand_of_glory"))
            )
        ));

        // #4c Pivot if HM banned in G2: Crus MAA PD Occ!
        list.add(new Blueprint(
            "g2_crus_maa_pd_occ", 99.0, "stress",
            "occultist", "man_at_arms",
            List.of("crusader", "man_at_arms", "plague_doctor", "occultist"),
            Map.of(
                "crusader", new HeroSpec("crusader", List.of("bulwark_of_faith", "stunning_blow", "battle_heal", "holy_lance"), List.of("sacred_blade", "battle_scarred_helm")),
                "man_at_arms", new HeroSpec("man_at_arms", List.of("bellow", "bolster", "defender", "rampart"), List.of("pitfighter_helm", "survivor_eyepatch")),
                "plague_doctor", new HeroSpec("plague_doctor", List.of("blinding_gas", "plague_grenade", "disorienting_blast", "battlefield_medicine"), List.of("acrid_vial", "volatile_concoction")),
                "occultist", new HeroSpec("occultist", List.of("abyssal_artillery", "weakening_curse", "daemons_pull", "wyrd_reconstruction"), List.of("fleshbound_grimoire", "hand_of_glory"))
            )
        ));

        // #5 S+ Pivot if SB banned in Dance (6-1 = 85.7% in BO3!): HWM Crus MAA HM (Bulwark + Bolster + Double Guard + Riposte!)
        list.add(new Blueprint(
            "hwm_crusader_hm_maa", 98.5, "dance",
            "highwayman", "crusader",
            List.of("highwayman", "crusader", "man_at_arms", "houndmaster"),
            Map.of(
                "highwayman", new HeroSpec("highwayman", List.of("point_blank_shot", "duelist_advance", "wicked_slice", "pistol_shot"), List.of("duelist_pistol", "the_finisher")),
                "crusader", new HeroSpec("crusader", List.of("bulwark_of_faith", "holy_lance", "stunning_blow", "battle_heal"), List.of("sacred_blade", "battle_scarred_helm")),
                "man_at_arms", new HeroSpec("man_at_arms", List.of("bellow", "bolster", "defender", "rampart"), List.of("pitfighter_helm", "survivor_eyepatch")),
                "houndmaster", new HeroSpec("houndmaster", List.of("hounds_harry", "hounds_rush", "guard_dog", "whistle"), List.of("crimson_hook", "attack_whistle"))
            )
        ));

        // #5b S+ Game-3 Core #2 (75% in BO3, 65% vs @strong!): Super SB Mark — 100% disjoint from G1 & G2!
        list.add(new Blueprint(
            "super_sb_mark", 97.8, "sb_mark",
            "shieldbreaker", "occultist",
            List.of("shieldbreaker", "bounty_hunter", "occultist", "arbalest"),
            Map.of(
                "shieldbreaker", new HeroSpec("shieldbreaker", List.of("pierce", "break_guard", "expose", "serpents_sway"), List.of("fang_talisman", "the_finisher")),
                "bounty_hunter", new HeroSpec("bounty_hunter", List.of("collect_bounty", "finish_him", "target_tag", "uppercut"), List.of("heartseeker", "bounty_notice")),
                "occultist", new HeroSpec("occultist", List.of("disruptive_curse", "weakening_curse", "wyrd_reconstruction", "abyssal_artillery"), List.of("fleshbound_grimoire", "bleeding_skull")),
                "arbalest", new HeroSpec("arbalest", List.of("sniper_shot", "sniper_mark", "battlefield_bandage", "bola"), List.of("stabilizing_tiller", "piercing_quarrel"))
            )
        ));

        // #6 Pivot if Antiquarian survived into G2/G3 (e.g. banned in G1): SB MAA PD Antiquarian!
        list.add(new Blueprint(
            "g3_sb_dodge_antiq", 97.5, "dodge_horror",
            "shieldbreaker", "antiquarian",
            List.of("shieldbreaker", "man_at_arms", "plague_doctor", "antiquarian"),
            Map.of(
                "shieldbreaker", new HeroSpec("shieldbreaker", List.of("pierce", "break_guard", "expose", "serpents_sway"), List.of("fang_talisman", "the_finisher")),
                "man_at_arms", new HeroSpec("man_at_arms", List.of("bellow", "bolster", "defender", "rampart"), List.of("pitfighter_helm", "survivor_eyepatch")),
                "plague_doctor", new HeroSpec("plague_doctor", List.of("blinding_gas", "plague_grenade", "disorienting_blast", "battlefield_medicine"), List.of("acrid_vial", "volatile_concoction")),
                "antiquarian", new HeroSpec("antiquarian", List.of("festering_vapours", "invigorating_vapours", "fortifying_vapours", "protect_me"), List.of("tears_of_the_lost", "black_diamond_mirror"))
            )
        ));

        // #7 Pivot if SB banned in Dance (replaces weak 0-4 bulwark!): Crus HWM MAA PD (Bulwark + Bolster + Blinding Gas!)
        list.add(new Blueprint(
            "hwm_crusader_maa_pd", 96.0, "dance",
            "highwayman", "crusader",
            List.of("highwayman", "crusader", "man_at_arms", "plague_doctor"),
            Map.of(
                "highwayman", new HeroSpec("highwayman", List.of("point_blank_shot", "duelist_advance", "wicked_slice", "pistol_shot"), List.of("duelist_pistol", "the_finisher")),
                "crusader", new HeroSpec("crusader", List.of("bulwark_of_faith", "holy_lance", "stunning_blow", "battle_heal"), List.of("sacred_blade", "battle_scarred_helm")),
                "man_at_arms", new HeroSpec("man_at_arms", List.of("bellow", "bolster", "defender", "rampart"), List.of("pitfighter_helm", "survivor_eyepatch")),
                "plague_doctor", new HeroSpec("plague_doctor", List.of("blinding_gas", "plague_grenade", "disorienting_blast", "battlefield_medicine"), List.of("acrid_vial", "volatile_concoction"))
            )
        ));

        // #8 Pivot if Crusader banned in Dance: Super Riposte Dodge
        list.add(new Blueprint(
            "super_riposte_dodge", 95.0, "dance",
            "highwayman", "antiquarian",
            List.of("highwayman", "shieldbreaker", "grave_robber", "antiquarian"),
            Map.of(
                "highwayman", new HeroSpec("highwayman", List.of("point_blank_shot", "duelist_advance", "wicked_slice", "pistol_shot"), List.of("parrying_dagger", "the_finisher")),
                "shieldbreaker", new HeroSpec("shieldbreaker", List.of("pierce", "break_guard", "expose", "serpents_sway"), List.of("fang_talisman", "eagle_eye_talisman")),
                "grave_robber", new HeroSpec("grave_robber", List.of("lunge", "shadow_fade", "thrown_dagger", "pick"), List.of("cloak_and_dagger", "well_balanced_stiletto")),
                "antiquarian", new HeroSpec("antiquarian", List.of("protect_me", "invigorating_vapours", "fortifying_vapours", "festering_vapours"), List.of("tears_of_the_lost", "black_diamond_mirror"))
            )
        ));

        // #9 Pivot if GR banned in Dance (7-5 in BO3!): Dance Arbalest
        list.add(new Blueprint(
            "dance_arbalest", 94.5, "dance",
            "highwayman", "crusader",
            List.of("highwayman", "shieldbreaker", "crusader", "arbalest"),
            Map.of(
                "highwayman", new HeroSpec("highwayman", List.of("point_blank_shot", "duelist_advance", "wicked_slice", "pistol_shot"), List.of("duelist_pistol", "the_finisher")),
                "shieldbreaker", new HeroSpec("shieldbreaker", List.of("pierce", "break_guard", "expose", "serpents_sway"), List.of("fang_talisman", "eagle_eye_talisman")),
                "crusader", new HeroSpec("crusader", List.of("holy_lance", "stunning_blow", "bulwark_of_faith", "battle_heal"), List.of("sacred_blade", "writ_of_execution")),
                "arbalest", new HeroSpec("arbalest", List.of("sniper_shot", "sniper_mark", "battlefield_bandage", "bola"), List.of("stabilizing_tiller", "piercing_quarrel"))
            )
        ));

        // #10 Pivot if PD banned in Dodge Horror: Dodge Occultist
        list.add(new Blueprint(
            "dodge_occultist", 94.0, "dodge_horror",
            "abomination", "antiquarian",
            List.of("man_at_arms", "abomination", "occultist", "antiquarian"),
            Map.of(
                "man_at_arms", new HeroSpec("man_at_arms", List.of("bellow", "bolster", "defender", "rampart"), List.of("pitfighter_helm", "survivor_eyepatch")),
                "abomination", new HeroSpec("abomination", List.of("transform", "manacles", "vomit", "absolution", "rake", "rage", "slam"), List.of("wretch_cloak", "clasp_of_the_beast")),
                "occultist", new HeroSpec("occultist", List.of("abyssal_artillery", "weakening_curse", "daemons_pull", "wyrd_reconstruction"), List.of("fleshbound_grimoire", "hand_of_glory")),
                "antiquarian", new HeroSpec("antiquarian", List.of("festering_vapours", "invigorating_vapours", "fortifying_vapours", "protect_me"), List.of("tears_of_the_lost", "black_diamond_mirror"))
            )
        ));

        // #11 Pivot if MAA banned in Dodge Horror: Abom Crusader PD Antiquarian
        list.add(new Blueprint(
            "abom_crusader_pd_antiq", 93.5, "dodge_horror",
            "abomination", "antiquarian",
            List.of("crusader", "abomination", "plague_doctor", "antiquarian"),
            Map.of(
                "crusader", new HeroSpec("crusader", List.of("bulwark_of_faith", "stunning_blow", "battle_heal", "holy_lance"), List.of("sacred_blade", "battle_scarred_helm")),
                "abomination", new HeroSpec("abomination", List.of("transform", "manacles", "vomit", "absolution", "rake", "rage", "slam"), List.of("wretch_cloak", "clasp_of_the_beast")),
                "plague_doctor", new HeroSpec("plague_doctor", List.of("blinding_gas", "plague_grenade", "disorienting_blast", "battlefield_medicine"), List.of("acrid_vial", "volatile_concoction")),
                "antiquarian", new HeroSpec("antiquarian", List.of("festering_vapours", "invigorating_vapours", "fortifying_vapours", "protect_me"), List.of("tears_of_the_lost", "black_diamond_mirror"))
            )
        ));

        // #12 Pivot if Crusader & Antiq unavailable for HWM (3-0 = 100% in BO3!): BH HWM HM Occ
        list.add(new Blueprint(
            "bh_hwm_hm_occ", 92.5, "sb_mark",
            "highwayman", "occultist",
            List.of("bounty_hunter", "highwayman", "houndmaster", "occultist"),
            Map.of(
                "bounty_hunter", new HeroSpec("bounty_hunter", List.of("collect_bounty", "finish_him", "target_tag", "uppercut"), List.of("heartseeker", "the_finisher")),
                "highwayman", new HeroSpec("highwayman", List.of("duelist_advance", "point_blank_shot", "wicked_slice", "pistol_shot"), List.of("duelist_pistol", "the_finisher")),
                "houndmaster", new HeroSpec("houndmaster", List.of("hounds_harry", "hounds_rush", "guard_dog", "whistle"), List.of("crimson_hook", "attack_whistle")),
                "occultist", new HeroSpec("occultist", List.of("abyssal_artillery", "weakening_curse", "disruptive_curse", "wyrd_reconstruction"), List.of("fleshbound_grimoire", "bleeding_skull"))
            )
        ));

        // #13 Pivot if Crusader unavailable with HWM+SB (6-2 = 75% in BO3!): HWM SB HM Arb
        list.add(new Blueprint(
            "hwm_sb_hm_arb", 93.0, "dance",
            "highwayman", "shieldbreaker",
            List.of("highwayman", "shieldbreaker", "houndmaster", "arbalest"),
            Map.of(
                "highwayman", new HeroSpec("highwayman", List.of("point_blank_shot", "duelist_advance", "wicked_slice", "pistol_shot"), List.of("duelist_pistol", "the_finisher")),
                "shieldbreaker", new HeroSpec("shieldbreaker", List.of("pierce", "break_guard", "expose", "serpents_sway"), List.of("fang_talisman", "eagle_eye_talisman")),
                "houndmaster", new HeroSpec("houndmaster", List.of("hounds_harry", "hounds_rush", "guard_dog", "whistle"), List.of("crimson_hook", "attack_whistle")),
                "arbalest", new HeroSpec("arbalest", List.of("sniper_shot", "sniper_mark", "battlefield_bandage", "bola"), List.of("stabilizing_tiller", "piercing_quarrel"))
            )
        ));

        // #14 Pivot if Occultist banned in G3: G3 Blinding Stealth
        list.add(new Blueprint(
            "g3_blinding_stealth", 91.0, "dodge_horror",
            "shieldbreaker", "man_at_arms",
            List.of("shieldbreaker", "man_at_arms", "plague_doctor", "grave_robber"),
            Map.of(
                "shieldbreaker", new HeroSpec("shieldbreaker", List.of("pierce", "break_guard", "expose", "serpents_sway"), List.of("fang_talisman", "the_finisher")),
                "man_at_arms", new HeroSpec("man_at_arms", List.of("bellow", "bolster", "defender", "rampart"), List.of("pitfighter_helm", "survivor_eyepatch")),
                "plague_doctor", new HeroSpec("plague_doctor", List.of("blinding_gas", "plague_grenade", "disorienting_blast", "battlefield_medicine"), List.of("acrid_vial", "volatile_concoction")),
                "grave_robber", new HeroSpec("grave_robber", List.of("lunge", "shadow_fade", "thrown_dagger", "poison_dart"), List.of("cloak_and_dagger", "well_balanced_stiletto"))
            )
        ));

        // #15 Pivot if Crusader unavailable with HWM+SB: HWM SB MAA PD
        list.add(new Blueprint(
            "hwm_sb_maa_pd", 90.5, "dance",
            "highwayman", "shieldbreaker",
            List.of("highwayman", "shieldbreaker", "man_at_arms", "plague_doctor"),
            Map.of()
        ));

        // #16 Pivot (if Abom & Antiq banned/locked): Stress Horror
        list.add(new Blueprint(
            "stress_horror", 89.5, "stress",
            "abomination", "occultist",
            List.of("man_at_arms", "abomination", "houndmaster", "occultist"),
            Map.of()
        ));

        return list;
    }

    private static Map<String, HeroSpec> buildDefaultHeroSpecs() {
        Map<String, HeroSpec> m = new HashMap<>();
        m.put("highwayman", new HeroSpec("highwayman", List.of("point_blank_shot", "duelist_advance", "wicked_slice", "pistol_shot"), List.of("duelist_pistol", "the_finisher")));
        m.put("shieldbreaker", new HeroSpec("shieldbreaker", List.of("pierce", "break_guard", "expose", "serpents_sway"), List.of("fang_talisman", "eagle_eye_talisman")));
        m.put("crusader", new HeroSpec("crusader", List.of("holy_lance", "stunning_blow", "bulwark_of_faith", "battle_heal"), List.of("sacred_blade", "battle_scarred_helm")));
        m.put("grave_robber", new HeroSpec("grave_robber", List.of("lunge", "shadow_fade", "thrown_dagger", "pick"), List.of("cloak_and_dagger", "well_balanced_stiletto")));
        m.put("man_at_arms", new HeroSpec("man_at_arms", List.of("bellow", "bolster", "defender", "rampart"), List.of("pitfighter_helm", "survivor_eyepatch")));
        m.put("abomination", new HeroSpec("abomination", List.of("transform", "manacles", "vomit", "absolution", "rake", "rage", "slam"), List.of("wretch_cloak", "clasp_of_the_beast")));
        m.put("plague_doctor", new HeroSpec("plague_doctor", List.of("blinding_gas", "plague_grenade", "disorienting_blast", "battlefield_medicine"), List.of("acrid_vial", "volatile_concoction")));
        m.put("antiquarian", new HeroSpec("antiquarian", List.of("festering_vapours", "invigorating_vapours", "fortifying_vapours", "protect_me"), List.of("tears_of_the_lost", "black_diamond_mirror")));
        m.put("bounty_hunter", new HeroSpec("bounty_hunter", List.of("collect_bounty", "finish_him", "target_tag", "uppercut"), List.of("heartseeker", "the_finisher")));
        m.put("occultist", new HeroSpec("occultist", List.of("abyssal_artillery", "weakening_curse", "disruptive_curse", "wyrd_reconstruction"), List.of("fleshbound_grimoire", "bleeding_skull")));
        m.put("arbalest", new HeroSpec("arbalest", List.of("sniper_shot", "sniper_mark", "battlefield_bandage", "bola"), List.of("stabilizing_tiller", "piercing_quarrel")));
        m.put("musketeer", new HeroSpec("musketeer", List.of("aimed_shot", "call_the_shot", "patch_up", "buckshot"), List.of("iron_sights", "minie_ball")));
        m.put("houndmaster", new HeroSpec("houndmaster", List.of("hounds_harry", "hounds_rush", "guard_dog", "whistle"), List.of("crimson_hook", "attack_whistle")));
        m.put("flagellant", new HeroSpec("flagellant", List.of("punish", "rain_of_sorrows", "exsanguinate", "redeem"), List.of("last_breath_collar", "crimson_hook")));
        m.put("hellion", new HeroSpec("hellion", List.of("wicked_hack", "iron_swan", "bleed_out", "adrenaline_rush"), List.of("executioner_halberd", "the_finisher")));
        m.put("jester", new HeroSpec("jester", List.of("battle_ballad", "harvest", "dirk_stab", "inspiring_tune"), List.of("well_tuned_lute", "reaper_shroud")));
        m.put("leper", new HeroSpec("leper", List.of("chop", "revenge", "solemnity", "intimidate"), List.of("durable_armlet", "gladiator_mask")));
        m.put("vestal", new HeroSpec("vestal", List.of("divine_grace", "gods_comfort", "dazzling_light", "judgement"), List.of("idol_of_purity", "silver_syringe")));
        return m;
    }

    private static Map<String, Double> buildHeroPower() {
        Map<String, Double> m = new HashMap<>();
        m.put("shieldbreaker", 10.0);
        m.put("highwayman", 9.8);
        m.put("abomination", 9.7);
        m.put("antiquarian", 9.6);
        m.put("man_at_arms", 9.5);
        m.put("grave_robber", 9.4);
        m.put("crusader", 9.3);
        m.put("plague_doctor", 9.1);
        m.put("occultist", 9.0);
        m.put("bounty_hunter", 8.9);
        m.put("arbalest", 8.6);
        m.put("houndmaster", 8.0);
        m.put("musketeer", 7.8);
        m.put("flagellant", 7.6);
        m.put("hellion", 7.5);
        m.put("jester", 7.2);
        m.put("vestal", 7.0);
        m.put("leper", 6.8);
        return m;
    }

    private static Map<String, List<String>> buildCounterBans() {
        Map<String, List<String>> m = new HashMap<>();
        // Prioritize shattering the 95% WR MAA+PD engine & SB/Antiquarian/Crusader synergies!
        m.put("abomination", List.of("plague_doctor", "antiquarian", "man_at_arms", "crusader", "occultist"));
        m.put("antiquarian", List.of("plague_doctor", "man_at_arms", "abomination", "shieldbreaker", "highwayman"));
        m.put("highwayman", List.of("shieldbreaker", "crusader", "plague_doctor", "grave_robber", "antiquarian"));
        m.put("crusader", List.of("shieldbreaker", "highwayman", "plague_doctor", "man_at_arms", "abomination"));
        m.put("shieldbreaker", List.of("plague_doctor", "crusader", "grave_robber", "highwayman", "antiquarian"));
        m.put("grave_robber", List.of("shieldbreaker", "crusader", "highwayman", "plague_doctor", "antiquarian"));
        m.put("man_at_arms", List.of("plague_doctor", "antiquarian", "abomination", "occultist", "crusader"));
        m.put("occultist", List.of("plague_doctor", "man_at_arms", "abomination", "shieldbreaker", "houndmaster"));
        m.put("plague_doctor", List.of("man_at_arms", "abomination", "antiquarian", "occultist", "crusader"));
        m.put("bounty_hunter", List.of("arbalest", "shieldbreaker", "occultist", "plague_doctor", "highwayman"));
        m.put("arbalest", List.of("shieldbreaker", "bounty_hunter", "occultist", "plague_doctor", "houndmaster"));
        m.put("musketeer", List.of("shieldbreaker", "bounty_hunter", "occultist", "plague_doctor", "arbalest"));
        m.put("houndmaster", List.of("plague_doctor", "man_at_arms", "abomination", "occultist", "bounty_hunter"));
        m.put("flagellant", List.of("plague_doctor", "man_at_arms", "occultist", "abomination", "antiquarian"));
        m.put("hellion", List.of("shieldbreaker", "bounty_hunter", "plague_doctor", "grave_robber", "highwayman"));
        m.put("vestal", List.of("man_at_arms", "crusader", "plague_doctor", "antiquarian", "abomination"));
        m.put("jester", List.of("plague_doctor", "crusader", "man_at_arms", "abomination", "leper"));
        m.put("leper", List.of("crusader", "plague_doctor", "man_at_arms", "jester", "vestal"));
        return m;
    }

    // ==================== BO3 FEARLESS BP LOGIC ====================

    @Override
    public List<String> chooseDraftAction(DraftSnapshot snapshot, int seat, long seed) {
        List<String> legal = snapshot.legalHeroes();
        Set<String> legalSet = new HashSet<>(legal);
        int need = snapshot.step().requiredCount;

        if (legal.size() <= need) {
            return new ArrayList<>(legal);
        }

        List<String> myPicks = snapshot.myPicks();
        List<String> enemyPicks = snapshot.enemyPicks();
        Set<String> enemyLocks = new HashSet<>(snapshot.enemySelfLocks());
        int game = snapshot.seriesGame();

        if (snapshot.step().isBan) {
            return List.of(chooseBan(legal, legalSet, myPicks, enemyPicks, enemyLocks));
        }

        if (need == 1 && myPicks.isEmpty()) {
            // P1: Choose the opening P1 of our highest-scoring fully-available blueprint (fearless-aware!)
            return List.of(chooseP1(legal, legalSet, game, enemyLocks));
        }

        if (need == 1) {
            // P2: Lock in the best second hero given our P1, effective bans, and enemy P1!
            return List.of(chooseP2(legal, legalSet, myPicks, enemyPicks, game));
        }

        // P3: Pick final 2 heroes to complete the strongest synergy + counter-adapted 4-hero comp!
        return chooseP3(legal, legalSet, myPicks, enemyPicks);
    }

    private String chooseP1(List<String> legal, Set<String> legalSet, int game, Set<String> enemyLocks) {
        Blueprint bestBp = null;
        double bestScore = -1e9;

        for (Blueprint bp : BLUEPRINTS) {
            if (!legalSet.containsAll(bp.rankOrder)) continue;
            double sc = bp.baseScore;
            // Fearless ordering: G1 Super Dodge Horror (82% WR) -> G2 HM MAA Occ PD (80% WR) -> G3 Dance Finisher (75%+)!
            if (game == 1 && "super_dodge_v2".equals(bp.id)) sc += 6.0;
            if (game == 2 && "g2_hm_maa_occ_pd".equals(bp.id)) sc += 6.0;
            if (game == 3 && "dance_finisher".equals(bp.id)) sc += 6.0;
            if (game == 3 && "g3_sb_dodge_antiq".equals(bp.id)) sc += 5.0;
            // Bonus if opponent has locked away natural counters
            if ("dodge_horror".equals(bp.archetype) && (enemyLocks.contains("occultist") || enemyLocks.contains("abomination"))) {
                sc += 4.0;
            }
            if ("dance".equals(bp.archetype) && (enemyLocks.contains("antiquarian") || enemyLocks.contains("man_at_arms"))) {
                sc += 4.0;
            }
            if (sc > bestScore) {
                bestScore = sc;
                bestBp = bp;
            }
        }
        if (bestBp != null && legalSet.contains(bestBp.p1)) {
            return bestBp.p1;
        }
        // Fallback: highest-rated legal hero
        return legal.stream()
                .max(Comparator.comparingDouble(h -> HERO_POWER.getOrDefault(h, 5.0)))
                .orElse(legal.get(0));
    }

    private String chooseBan(List<String> legal, Set<String> legalSet,
                             List<String> myPicks, List<String> enemyPicks, Set<String> enemyLocks) {
        // Protect heroes needed for our primary & secondary blueprints matching our P1!
        Set<String> protectedHeroes = new HashSet<>();
        if (!myPicks.isEmpty()) {
            String myP1 = myPicks.get(0);
            int addedBps = 0;
            for (Blueprint bp : BLUEPRINTS) {
                if (bp.heroSet().contains(myP1) && isCompatible(bp, myPicks, legalSet)) {
                    protectedHeroes.addAll(bp.rankOrder);
                    if (++addedBps >= 2) break;
                }
            }
        }

        // Priority 1: Targeted hard-counter ban when running Guard/Dodge/Stress P1!
        // Against BH/Arbalest mark openers, ban Arbalest/BH (breaks Ignore-Guard mark sniping!);
        // Against Dance/Burst openers (HWM/Crusader/GR/Hellion), ban Shieldbreaker (breaks Guard-Break + Armor-Pierce!).
        if (!myPicks.isEmpty() && !enemyPicks.isEmpty()) {
            String myP1 = myPicks.get(0);
            String ep1 = enemyPicks.get(0);
            boolean weAreGuardDodge = "abomination".equals(myP1) || "occultist".equals(myP1)
                    || "antiquarian".equals(myP1) || "man_at_arms".equals(myP1);
            if (weAreGuardDodge) {
                if ("bounty_hunter".equals(ep1) && !protectedHeroes.contains("arbalest")
                        && legalSet.contains("arbalest") && !enemyLocks.contains("arbalest")) {
                    return "arbalest";
                }
                if (("highwayman".equals(ep1) || "crusader".equals(ep1) || "grave_robber".equals(ep1) || "hellion".equals(ep1))
                        && !protectedHeroes.contains("shieldbreaker")
                        && legalSet.contains("shieldbreaker") && !enemyLocks.contains("shieldbreaker")) {
                    return "shieldbreaker";
                }
            }
        }

        // Priority 2: Targeted counter-ban against enemy's P1 synergy partners (skip heroes enemy already self-locked!)
        if (!enemyPicks.isEmpty()) {
            String enemyP1 = enemyPicks.get(0);
            List<String> targets = COUNTER_BANS.getOrDefault(enemyP1, List.of());
            for (String cand : targets) {
                if (legalSet.contains(cand) && !protectedHeroes.contains(cand) && !enemyLocks.contains(cand)) {
                    return cand;
                }
            }
        }

        // Priority 3: Universal S-tier ban (not protected for us, not already enemy-self-locked)
        List<String> universal = List.of(
            "shieldbreaker", "antiquarian", "plague_doctor", "abomination", "man_at_arms", "grave_robber",
            "occultist", "crusader", "highwayman", "bounty_hunter", "arbalest"
        );
        for (String cand : universal) {
            if (legalSet.contains(cand) && !protectedHeroes.contains(cand) && !enemyLocks.contains(cand)) {
                return cand;
            }
        }
        // Priority 3: Any legal non-protected hero
        for (String cand : universal) {
            if (legalSet.contains(cand) && !protectedHeroes.contains(cand)) {
                return cand;
            }
        }
        return legal.get(0);
    }

    private String chooseP2(List<String> legal, Set<String> legalSet,
                            List<String> myPicks, List<String> enemyPicks, int game) {
        Blueprint bestBp = null;
        double bestScore = -1e9;

        for (Blueprint bp : BLUEPRINTS) {
            if (!isCompatible(bp, myPicks, legalSet)) continue;
            double sc = bp.baseScore + matchupBonus(bp.archetype, enemyPicks);
            if (game == 1 && "super_dodge_v2".equals(bp.id)) sc += 3.5;
            if (game == 2 && "g2_hm_maa_occ_pd".equals(bp.id)) sc += 3.5;
            if (game == 3 && "dance_finisher".equals(bp.id)) sc += 3.5;
            if (sc > bestScore) {
                bestScore = sc;
                bestBp = bp;
            }
        }

        if (bestBp != null) {
            // Pick designated P2 if legal & not already picked (keeps versatile P3 heroes unlocked for G2/G3!)
            if (legalSet.contains(bestBp.p2) && !myPicks.contains(bestBp.p2)) {
                return bestBp.p2;
            }
            if (legalSet.contains(bestBp.p1) && !myPicks.contains(bestBp.p1)) {
                return bestBp.p1;
            }
            for (String h : bestBp.rankOrder) {
                if (legalSet.contains(h) && !myPicks.contains(h)) return h;
            }
        }

        // Fallback: best synergistic legal hero for our P1
        String p1 = myPicks.isEmpty() ? "" : myPicks.get(0);
        return legal.stream()
                .max(Comparator.comparingDouble(h -> HERO_POWER.getOrDefault(h, 5.0) + pairSynergy(p1, h)))
                .orElse(legal.get(0));
    }

    private List<String> chooseP3(List<String> legal, Set<String> legalSet,
                                  List<String> myPicks, List<String> enemyPicks) {
        // Check if any complete proven blueprint fits myPicks + 2 from legal
        Blueprint bestBp = null;
        double bestBpScore = -1e9;
        for (Blueprint bp : BLUEPRINTS) {
            if (!isCompatible(bp, myPicks, legalSet)) continue;
            double sc = bp.baseScore + matchupBonus(bp.archetype, enemyPicks);
            if (sc > bestBpScore) {
                bestBpScore = sc;
                bestBp = bp;
            }
        }

        if (bestBp != null) {
            List<String> rem = new ArrayList<>(2);
            for (String h : bestBp.rankOrder) {
                if (!myPicks.contains(h) && legalSet.contains(h)) {
                    rem.add(h);
                }
            }
            if (rem.size() == 2) {
                return rem;
            }
        }

        // Dynamic fallback: search all pairs (h3, h4) in legal to maximize 4-hero comp synergy + enemy counter score!
        int n = legal.size();
        double bestPairScore = -1e9;
        String bestA = legal.get(0), bestB = legal.get(1);

        for (int i = 0; i < n; i++) {
            String h3 = legal.get(i);
            for (int j = i + 1; j < n; j++) {
                String h4 = legal.get(j);
                List<String> quad = new ArrayList<>(4);
                quad.addAll(myPicks);
                quad.add(h3);
                quad.add(h4);
                double sc = scoreCustomQuad(quad, enemyPicks);
                if (sc > bestPairScore) {
                    bestPairScore = sc;
                    bestA = h3;
                    bestB = h4;
                }
            }
        }
        return List.of(bestA, bestB);
    }

    private boolean isCompatible(Blueprint bp, List<String> myPicks, Set<String> legalSet) {
        Set<String> set = bp.heroSet();
        for (String p : myPicks) {
            if (!set.contains(p)) return false;
        }
        for (String h : bp.rankOrder) {
            if (!myPicks.contains(h) && !legalSet.contains(h)) return false;
        }
        return true;
    }

    private double matchupBonus(String archetype, List<String> enemyPicks) {
        if (enemyPicks == null || enemyPicks.isEmpty()) return 0.0;
        int enemyStress = 0, enemyBurst = 0, enemyGuard = 0, enemyStealth = 0;
        for (String e : enemyPicks) {
            if ("occultist".equals(e) || "abomination".equals(e) || "plague_doctor".equals(e) || "houndmaster".equals(e)) enemyStress++;
            if ("highwayman".equals(e) || "bounty_hunter".equals(e) || "grave_robber".equals(e) || "arbalest".equals(e) || "hellion".equals(e) || "crusader".equals(e)) enemyBurst++;
            if ("man_at_arms".equals(e) || "antiquarian".equals(e) || "houndmaster".equals(e)) enemyGuard++;
            if ("grave_robber".equals(e) || "antiquarian".equals(e)) enemyStealth++;
        }
        double bonus = 0.0;
        if ("dance".equals(archetype) || "burst".equals(archetype)) {
            bonus += enemyStress * 4.5 + enemyGuard * 2.5 + enemyStealth * 2.0;
        } else if ("dodge_horror".equals(archetype)) {
            bonus += enemyBurst * 4.5 - enemyStress * 2.0;
        } else if ("sb_mark".equals(archetype)) {
            bonus += enemyGuard * 4.0 + enemyStealth * 3.0 + enemyStress * 1.5;
        }
        return bonus;
    }

    private double pairSynergy(String a, String b) {
        if (a.equals(b)) return -100.0;
        String k1 = a.compareTo(b) < 0 ? a + "+" + b : b + "+" + a;
        return switch (k1) {
            case "crusader+highwayman", "grave_robber+shieldbreaker", "antiquarian+man_at_arms",
                 "abomination+antiquarian", "abomination+plague_doctor", "antiquarian+plague_doctor",
                 "arbalest+bounty_hunter", "arbalest+occultist", "bounty_hunter+occultist",
                 "antiquarian+highwayman", "highwayman+shieldbreaker", "crusader+grave_robber" -> 6.0;
            case "abomination+man_at_arms", "abomination+occultist", "man_at_arms+plague_doctor",
                 "bounty_hunter+shieldbreaker", "occultist+shieldbreaker", "bounty_hunter+highwayman",
                 "crusader+shieldbreaker", "grave_robber+highwayman", "man_at_arms+occultist" -> 4.0;
            default -> 0.0;
        };
    }

    private double scoreCustomQuad(List<String> quad, List<String> enemyPicks) {
        double sc = 0.0;
        int front = 0, back = 0, sustain = 0;
        for (int i = 0; i < quad.size(); i++) {
            String h = quad.get(i);
            sc += HERO_POWER.getOrDefault(h, 6.0) * 3.0;
            if (isFrontliner(h)) front++;
            if (isBackliner(h)) back++;
            if (isSustainer(h)) sustain++;
            for (int j = i + 1; j < quad.size(); j++) {
                sc += pairSynergy(h, quad.get(j));
            }
        }
        if (front >= 2) sc += 10.0;
        else if (front == 0) sc -= 20.0;
        if (back >= 2) sc += 10.0;
        else if (back == 0) sc -= 15.0;
        if (sustain >= 1) sc += 8.0;

        // Counter-pick bonus against enemy picks
        for (String e : enemyPicks) {
            if (("man_at_arms".equals(e) || "antiquarian".equals(e) || "houndmaster".equals(e)) && quad.contains("shieldbreaker")) sc += 7.0;
            if (("grave_robber".equals(e) || "antiquarian".equals(e)) && (quad.contains("shieldbreaker") || quad.contains("arbalest") || quad.contains("plague_doctor"))) sc += 5.0;
        }
        return sc;
    }

    private static boolean isFrontliner(String h) {
        return "highwayman".equals(h) || "shieldbreaker".equals(h) || "crusader".equals(h)
                || "man_at_arms".equals(h) || "abomination".equals(h) || "bounty_hunter".equals(h)
                || "flagellant".equals(h) || "hellion".equals(h) || "leper".equals(h);
    }

    private static boolean isBackliner(String h) {
        return "grave_robber".equals(h) || "plague_doctor".equals(h) || "antiquarian".equals(h)
                || "occultist".equals(h) || "arbalest".equals(h) || "musketeer".equals(h)
                || "houndmaster".equals(h) || "jester".equals(h) || "vestal".equals(h);
    }

    private static boolean isSustainer(String h) {
        return "antiquarian".equals(h) || "occultist".equals(h) || "crusader".equals(h)
                || "plague_doctor".equals(h) || "arbalest".equals(h) || "vestal".equals(h)
                || "flagellant".equals(h) || "musketeer".equals(h);
    }

    // ==================== ADAPTIVE LOADOUT & OPTIMAL RANK SOLVER ====================

    @Override
    public TeamConfig buildLoadout(List<String> pickedHeroes, DraftSnapshot snapshot, int seat, long seed) {
        GameData gd = GameData.get();
        Set<String> pickedSet = new HashSet<>(pickedHeroes);

        // 1. Check exact match with any empirically proven blueprint
        Blueprint matched = null;
        for (Blueprint bp : BLUEPRINTS) {
            if (bp.heroSet().equals(pickedSet)) {
                matched = bp;
                break;
            }
        }

        List<String> orderedHeroes;
        Map<String, HeroSpec> specMap = new HashMap<>(DEFAULT_HERO_SPECS);

        if (matched != null) {
            orderedHeroes = matched.rankOrder;
            specMap.putAll(matched.overrides);
        } else {
            // Solve exact best rank permutation among all 24 permutations (maximizing usable skills & preferred ranks!)
            orderedHeroes = solveOptimalRankOrder(pickedHeroes, specMap, gd);
        }

        // 2. Opponent-aware counter-adaptations (safe, strictly validated!)
        List<String> enemyPicks = snapshot.enemyPicks();
        boolean enemyHasStealth = enemyPicks.contains("grave_robber") || enemyPicks.contains("antiquarian");
        boolean enemyHeavyStress = countMatching(enemyPicks, "abomination", "occultist", "plague_doctor", "houndmaster", "flagellant") >= 2;

        List<HeroLoadout> loadouts = new ArrayList<>(4);
        String[] variants = {"A", "B", "C", "D"};

        for (int i = 0; i < orderedHeroes.size(); i++) {
            String hid = orderedHeroes.get(i);
            HeroDef def = gd.heroes.get(hid);
            if (def == null) continue;

            HeroSpec sp = specMap.get(hid);
            List<String> skills = (sp != null) ? new ArrayList<>(sp.skills) : defaultLegalSkills(def);
            List<String> trinkets = (sp != null) ? new ArrayList<>(sp.trinkets) : defaultLegalTrinkets(gd, hid);

            // Targeted counter-tweaks ONLY when strictly advantageous and non-disruptive:
            if (enemyHeavyStress && "crusader".equals(hid) && matched == null) {
                if (!skills.contains("inspiring_cry") && skills.contains("smite")) {
                    skills.set(skills.indexOf("smite"), "inspiring_cry");
                }
            }
            if (enemyHasStealth && "arbalest".equals(hid) && !enemyPicks.contains("bounty_hunter") && !enemyPicks.contains("occultist")) {
                // If enemy has Stealth AND no Puller (no BH/Occ), swap bola -> flare for global de-stealth + cleanse!
                if (skills.contains("bola") && !skills.contains("flare")) {
                    skills.set(skills.indexOf("bola"), "flare");
                }
            }

            // Guarantee Abomination has all 7 skills
            if ("abomination".equals(hid)) {
                skills = Arrays.stream(def.skills).map(s -> s.id).toList();
            }

            loadouts.add(new HeroLoadout(hid, skills, trinkets, variants[i % 4], ""));
        }

        TeamConfig cfg = new TeamConfig(getName() + " G" + snapshot.seriesGame(), loadouts);
        String err = ArenaEngine.validateTeamConfig(cfg);
        if (err != null) {
            // Bulletproof guaranteed-legal fallback
            return buildFallbackLoadout(pickedHeroes, snapshot, gd);
        }
        return cfg;
    }

    private List<String> solveOptimalRankOrder(List<String> heroes, Map<String, HeroSpec> specMap, GameData gd) {
        if (heroes.size() != 4) return new ArrayList<>(heroes);
        List<List<String>> perms = new ArrayList<>(24);
        permute(new ArrayList<>(heroes), 0, perms);

        List<String> best = perms.get(0);
        double bestScore = -1e9;

        for (List<String> p : perms) {
            double sc = 0.0;
            for (int r = 0; r < 4; r++) {
                int rank = r + 1; // 1..4
                String hid = p.get(r);
                HeroDef def = gd.heroes.get(hid);
                HeroSpec sp = specMap.get(hid);
                if (def == null) continue;
                List<String> sks = (sp != null) ? sp.skills : defaultLegalSkills(def);

                int usable = 0;
                for (String sid : sks) {
                    for (SkillDef sd : def.skills) {
                        if (sd.id.equals(sid) && !sd.isTransform && sd.canLaunchFrom(rank)) {
                            usable++;
                            break;
                        }
                    }
                }
                sc += usable * 10.0;
                if (usable <= 1) sc -= 35.0;
                sc += preferredRankBonus(hid, rank);
            }
            if (sc > bestScore) {
                bestScore = sc;
                best = p;
            }
        }
        return best;
    }

    private static double preferredRankBonus(String hid, int rank) {
        return switch (hid) {
            case "hellion", "leper" -> rank == 1 ? 18.0 : (rank == 2 ? 6.0 : -25.0);
            case "highwayman" -> rank == 1 ? 14.0 : (rank == 2 ? 12.0 : (rank == 3 ? 6.0 : -12.0));
            case "bounty_hunter", "flagellant" -> rank <= 2 ? 14.0 : (rank == 3 ? 2.0 : -20.0);
            case "shieldbreaker" -> rank == 1 ? 13.0 : (rank == 2 ? 14.0 : (rank == 3 ? 5.0 : -18.0));
            case "man_at_arms" -> rank == 1 ? 12.0 : (rank == 2 ? 11.0 : (rank == 3 ? 8.0 : -8.0));
            case "abomination" -> rank == 2 ? 16.0 : (rank == 1 ? 10.0 : (rank == 3 ? 6.0 : -15.0));
            case "crusader" -> rank == 2 ? 12.0 : (rank == 3 ? 11.0 : (rank == 1 ? 8.0 : -8.0));
            case "houndmaster" -> rank == 3 ? 12.0 : (rank == 2 ? 11.0 : (rank == 4 ? 9.0 : -8.0));
            case "plague_doctor", "occultist", "vestal", "jester" -> rank >= 3 ? 14.0 : (rank == 2 ? 2.0 : -20.0);
            case "grave_robber" -> rank == 4 ? 16.0 : (rank == 3 ? 12.0 : -10.0);
            case "antiquarian" -> rank == 4 ? 15.0 : (rank == 3 ? 12.0 : -6.0);
            case "arbalest", "musketeer" -> rank == 4 ? 18.0 : (rank == 3 ? 14.0 : -25.0);
            default -> 0.0;
        };
    }

    private static void permute(List<String> arr, int k, List<List<String>> out) {
        if (k == arr.size()) {
            out.add(new ArrayList<>(arr));
            return;
        }
        for (int i = k; i < arr.size(); i++) {
            Collections.swap(arr, i, k);
            permute(arr, k + 1, out);
            Collections.swap(arr, i, k);
        }
    }

    private static int countMatching(List<String> list, String... targets) {
        int c = 0;
        for (String s : list) {
            for (String t : targets) {
                if (t.equals(s)) { c++; break; }
            }
        }
        return c;
    }

    private static List<String> defaultLegalSkills(HeroDef def) {
        if ("abomination".equals(def.id)) {
            return Arrays.stream(def.skills).map(s -> s.id).toList();
        }
        return Arrays.asList(def.defaultSkills);
    }

    private static List<String> defaultLegalTrinkets(GameData gd, String hid) {
        List<String> t = new ArrayList<>(2);
        for (TrinketDef td : gd.trinkets.values()) {
            if (hid.equals(td.heroClass) || td.heroClass == null || td.heroClass.isEmpty()) {
                if (!t.contains(td.id)) t.add(td.id);
                if (t.size() == 2) break;
            }
        }
        return t;
    }

    private TeamConfig buildFallbackLoadout(List<String> pickedHeroes, DraftSnapshot snapshot, GameData gd) {
        List<HeroLoadout> loadouts = new ArrayList<>(pickedHeroes.size());
        String[] variants = {"A", "B", "C", "D"};
        for (int i = 0; i < pickedHeroes.size(); i++) {
            String hid = pickedHeroes.get(i);
            HeroDef def = gd.heroes.get(hid);
            if (def == null) continue;
            loadouts.add(new HeroLoadout(hid, defaultLegalSkills(def), defaultLegalTrinkets(gd, hid), variants[i % 4], ""));
        }
        return new TeamConfig(getName() + " G" + snapshot.seriesGame(), loadouts);
    }

    // ==================== QMC CHANCE ORACLE ====================

    private static final class QmcOracle implements ChanceOracle {
        private int scenarioIdx;
        private int ply;
        private double baseShift;
        private final int[] kindCounts = new int[20];

        void reset(int scenarioIdx, int ply, double baseShift) {
            this.scenarioIdx = scenarioIdx;
            this.ply = ply;
            this.baseShift = baseShift;
            Arrays.fill(kindCounts, 0);
        }

        private double nextQuantile(EventKind kind) {
            int ord = kind.ordinal();
            int callIdx = kindCounts[ord]++;
            double q;
            if (ply == 0 && ord == 0) {
                q = vanDerCorput(scenarioIdx + 1) + baseShift;
            } else {
                double mult = IRRATIONALS[(ord + ply * 7) % IRRATIONALS.length];
                double shift = baseShift + ply * 0.17320508 + ord * 0.291357;
                q = (scenarioIdx + 0.5) * mult + shift;
            }
            if (callIdx > 0) {
                q += callIdx * 0.3819660112501051;
            }
            q -= Math.floor(q);
            return q;
        }

        @Override
        public boolean bernoulliPct(double pct, EventKind kind) {
            if (pct <= 0.0) return false;
            if (pct >= 100.0) return true;
            return nextQuantile(kind) * 100.0 < pct;
        }

        @Override
        public int damageRoll(int dmgMin, int dmgMax, double dmgMult, int targetHp) {
            double u = nextQuantile(EventKind.DAMAGE_ROLL);
            double raw = dmgMin + u * (dmgMax - dmgMin);
            int val = ArenaEngine.pyRound(raw * dmgMult);
            return Math.max(1, val);
        }

        @Override
        public int uniformInt(int bound, EventKind kind) {
            if (bound <= 1) return 0;
            int idx = (int) (nextQuantile(kind) * bound);
            return Math.min(bound - 1, Math.max(0, idx));
        }

        @Override
        public int uniformIntInclusive(int lo, int hi, EventKind kind) {
            if (hi <= lo) return lo;
            int span = hi - lo + 1;
            int idx = (int) (nextQuantile(kind) * span);
            return lo + Math.min(span - 1, Math.max(0, idx));
        }

        @Override
        public boolean shouldFoldAoeTarget(UnitState attacker, SkillDef skill, UnitState target, int targetIndex, int totalTargets) {
            return false;
        }

        @Override
        public void onFoldedAoeTarget(UnitState attacker, SkillDef skill, UnitState target,
                                      double a, double b, double c, int d, double e, double f) {
        }
    }

    private static double vanDerCorput(int n) {
        double vdc = 0.0;
        double denom = 2.0;
        while (n > 0) {
            if ((n & 1) != 0) vdc += 1.0 / denom;
            n >>>= 1;
            denom *= 2.0;
        }
        return vdc;
    }

    // ==================== COMBAT ENGINE (v4) ====================

    @Override
    public Action chooseAction(Observation obs, ArenaEngine engine) {
        long startNanos = System.nanoTime();
        long softDeadline = startNanos + SOFT_BUDGET_NANOS;
        this.hardDeadline = startNanos + HARD_BUDGET_NANOS;
        this.nodeCounter = 0;
        this.timeUp = false;

        List<Action> rawLegal = obs.legalActions;
        if (rawLegal == null || rawLegal.isEmpty()) {
            return engine.getLegalActions().get(0);
        }
        if (rawLegal.size() == 1) {
            return rawLegal.get(0);
        }

        int myTeam = obs.viewerTeam;
        List<Action> candidates = filterActions(engine, rawLegal, myTeam, true);
        if (candidates.size() == 1) {
            return candidates.get(0);
        }

        int nCand = candidates.size();
        double[] priors = new double[nCand];
        for (int i = 0; i < nCand; i++) {
            priors[i] = quickActionScore(engine, candidates.get(i), myTeam);
        }

        Integer[] order = new Integer[nCand];
        for (int i = 0; i < nCand; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Double.compare(priors[b], priors[a]));

        List<Action> ordered = new ArrayList<>(nCand);
        for (int i = 0; i < nCand; i++) {
            ordered.add(candidates.get(order[i]));
        }

        Action bestAction = ordered.get(0);

        long stateHash = engine.computeStateHash() ^ (engine.state.turnCount * 0x9E3779B97F4A7C15L);
        double shiftBase = ((mix64(stateHash) >>> 11) * 0x1.0p-53);

        int totalLiving = engine.countLivingHeroes(0) + engine.countLivingHeroes(1);

        int rootLimit;
        List<Action> topRoot;
        if (nCand <= 22) {
            rootLimit = nCand;
            topRoot = ordered;
        } else {
            double[] p0 = new double[nCand];
            QmcOracle o0 = plyOracles[0];
            for (int s = 0; s < 4; s++) {
                for (int i = 0; i < nCand; i++) {
                    ArenaEngine sim = engine.cloneForSearch();
                    o0.reset(s, 0, shiftBase);
                    sim.chanceOracle = o0;
                    sim.stepLegalForSearch(ordered.get(i));
                    p0[i] += sim.state.finished ? terminalScore(sim, myTeam) : evaluate(sim, myTeam);
                }
            }
            boolean[] picked = new boolean[nCand];
            topRoot = new ArrayList<>(24);
            // Guarantee hero-diverse root protection: top 3 moves of EVERY unacted hero!
            Map<String, Integer> perHero = new HashMap<>(8);
            for (int i = 0; i < nCand && topRoot.size() < 16; i++) {
                String uid = ordered.get(i).actorUid;
                int cnt = perHero.getOrDefault(uid, 0);
                if (cnt < 3) {
                    perHero.put(uid, cnt + 1);
                    picked[i] = true;
                    topRoot.add(ordered.get(i));
                }
            }
            // Add top overall by prior
            for (int i = 0; i < nCand && topRoot.size() < 18; i++) {
                if (!picked[i]) {
                    picked[i] = true;
                    topRoot.add(ordered.get(i));
                }
            }
            // Rescue any sneaky strong action from 1-ply QMC check
            Integer[] p0Ord = new Integer[nCand];
            for (int i = 0; i < nCand; i++) p0Ord[i] = i;
            Arrays.sort(p0Ord, (a, b) -> Double.compare(p0[b], p0[a]));
            for (int i = 0; i < nCand && topRoot.size() < 24; i++) {
                int idx = p0Ord[i];
                if (!picked[idx]) {
                    picked[idx] = true;
                    topRoot.add(ordered.get(idx));
                }
            }
            rootLimit = topRoot.size();
        }

        if (System.nanoTime() >= softDeadline) {
            return bestAction;
        }

        // ==================== PASS 1: DEPTH-3 QMC MINIMAX (My1 -> Opp1 -> My2) ====================
        int p1Scenarios = 10;
        int p1B1 = totalLiving <= 4 ? 7 : 6;
        int p1B2 = totalLiving <= 4 ? 6 : 5;
        double[] p1Sum = new double[rootLimit];
        int p1Done = 0;

        for (int s = 0; s < p1Scenarios; s++) {
            if (System.nanoTime() >= softDeadline) break;
            double[] tmp = new double[rootLimit];
            boolean ok = true;
            for (int i = 0; i < rootLimit; i++) {
                if (checkTimeUp()) { ok = false; break; }
                ArenaEngine sim = engine.cloneForSearch();
                QmcOracle o0 = plyOracles[0];
                o0.reset(s, 0, shiftBase);
                sim.chanceOracle = o0;
                sim.stepLegalForSearch(topRoot.get(i));
                if (sim.state.finished) {
                    tmp[i] = terminalScore(sim, myTeam);
                } else {
                    int remDepth = (sim.state.activeTeam == myTeam) ? 3 : 2;
                    tmp[i] = alphaBetaQmc(sim, remDepth, 1, s, shiftBase, -INF, INF, myTeam, p1B1, p1B2, 4);
                }
                if (timeUp) { ok = false; break; }
            }
            if (!ok) break;
            for (int i = 0; i < rootLimit; i++) p1Sum[i] += tmp[i];
            p1Done++;
        }

        if (p1Done > 0) {
            bestAction = topRoot.get(argMax(p1Sum, rootLimit));
        }

        if (System.nanoTime() >= softDeadline || timeUp) {
            return bestAction;
        }

        Integer[] p1Ord = new Integer[rootLimit];
        for (int i = 0; i < rootLimit; i++) p1Ord[i] = i;
        if (p1Done > 0) {
            Arrays.sort(p1Ord, (a, b) -> Double.compare(p1Sum[b], p1Sum[a]));
        }

        // ==================== PASS 2: SYMMETRIC DEPTH-4 QMC MINIMAX ====================
        int r2 = Math.min(totalLiving <= 4 ? 10 : 10, rootLimit);
        List<Action> top2 = new ArrayList<>(r2);
        for (int i = 0; i < r2; i++) top2.add(topRoot.get(p1Ord[i]));

        long pass2Deadline = startNanos + 112_000_000L;
        int p2MaxScenarios = 24;
        int p2B1 = totalLiving <= 4 ? 8 : 7;
        int p2B2 = totalLiving <= 4 ? 6 : 5;
        int p2B3 = 4;
        double[] p2Sum = new double[r2];
        Action[] killerPly1 = new Action[r2];
        int p2Done = 0;

        for (int s = 0; s < p2MaxScenarios; s++) {
            if (System.nanoTime() >= pass2Deadline || System.nanoTime() >= softDeadline) break;
            double[] tmp = new double[r2];
            boolean ok = true;
            for (int i = 0; i < r2; i++) {
                if (checkTimeUp()) { ok = false; break; }
                ArenaEngine sim = engine.cloneForSearch();
                QmcOracle o0 = plyOracles[0];
                o0.reset(s, 0, shiftBase);
                sim.chanceOracle = o0;
                sim.stepLegalForSearch(top2.get(i));
                if (sim.state.finished) {
                    tmp[i] = terminalScore(sim, myTeam);
                } else {
                    int remDepth = (sim.state.activeTeam == myTeam) ? 4 : 3;
                    tmp[i] = alphaBetaQmc(sim, remDepth, 1, s, shiftBase, -INF, INF, myTeam, p2B1, p2B2, p2B3, killerPly1, i);
                }
                if (timeUp) { ok = false; break; }
            }
            if (!ok) break;
            for (int i = 0; i < r2; i++) p2Sum[i] += tmp[i];
            p2Done++;
        }

        if (p2Done >= 4) {
            bestAction = top2.get(argMax(p2Sum, r2));
        }

        if (System.nanoTime() >= softDeadline || timeUp) {
            return bestAction;
        }

        // ==================== PASS 3: STRICTLY EVEN-PLY DEEP REFINEMENT (DEPTH 4 OR ENDGAME DEPTH 6) ====================
        Integer[] p2Ord = new Integer[r2];
        for (int i = 0; i < r2; i++) p2Ord[i] = i;
        if (p2Done > 0) {
            Arrays.sort(p2Ord, (a, b) -> Double.compare(p2Sum[b], p2Sum[a]));
        }

        int r3 = Math.min(4, r2);
        List<Action> top3 = new ArrayList<>(r3);
        Action[] killer3 = new Action[r3];
        double[] p3Sum = new double[r3];
        int p3Done;

        // ALWAYS keep EVEN total plies (4 or 6) to eliminate odd-ply horizon bias!
        boolean deepenTo6 = (totalLiving <= 3);
        int p3Depth = deepenTo6 ? 5 : 3; // 6-ply total in 2v1/1v1, 4-ply total (seamlessly extending Pass 2!) otherwise
        boolean reuseP2 = !deepenTo6 && (p2Done > 0);

        int startS;
        if (reuseP2) {
            for (int i = 0; i < r3; i++) {
                int orig = p2Ord[i];
                top3.add(top2.get(orig));
                killer3[i] = killerPly1[orig];
                p3Sum[i] = p2Sum[orig];
            }
            p3Done = p2Done;
            startS = p2Done;
        } else {
            for (int i = 0; i < r3; i++) {
                int orig = p2Ord[i];
                top3.add(top2.get(orig));
                killer3[i] = killerPly1[orig];
            }
            p3Done = 0;
            startS = 0;
        }

        int maxP3Extra = 128;
        for (int s = startS; s < startS + maxP3Extra; s++) {
            if (System.nanoTime() >= softDeadline) break;
            double[] tmp = new double[r3];
            boolean ok = true;
            for (int i = 0; i < r3; i++) {
                if (checkTimeUp()) { ok = false; break; }
                ArenaEngine sim = engine.cloneForSearch();
                QmcOracle o0 = plyOracles[0];
                o0.reset(s, 0, shiftBase);
                sim.chanceOracle = o0;
                sim.stepLegalForSearch(top3.get(i));
                if (sim.state.finished) {
                    tmp[i] = terminalScore(sim, myTeam);
                } else {
                    int remDepth = (sim.state.activeTeam == myTeam) ? p3Depth + 1 : p3Depth;
                    tmp[i] = alphaBetaQmc(sim, remDepth, 1, s, shiftBase, -INF, INF, myTeam, p2B1, p2B2, p2B3, killer3, i);
                }
                if (timeUp) { ok = false; break; }
            }
            if (!ok) break;
            for (int i = 0; i < r3; i++) p3Sum[i] += tmp[i];
            p3Done++;
        }

        if (p3Done >= 8) {
            bestAction = top3.get(argMax(p3Sum, r3));
        }

        return bestAction;
    }

    private double alphaBetaQmc(ArenaEngine sim, int depth, int ply, int scenarioIdx, double shiftBase,
                                double alpha, double beta, int myTeam, int beam1, int beam2, int beam3) {
        return alphaBetaQmc(sim, depth, ply, scenarioIdx, shiftBase, alpha, beta, myTeam, beam1, beam2, beam3, null, -1);
    }

    private double alphaBetaQmc(ArenaEngine sim, int depth, int ply, int scenarioIdx, double shiftBase,
                                double alpha, double beta, int myTeam, int beam1, int beam2, int beam3,
                                Action[] killerPly1, int rootSlot) {
        if (sim.state.finished) {
            return terminalScore(sim, myTeam);
        }
        if (depth <= 0 || checkTimeUp()) {
            return evaluate(sim, myTeam);
        }

        int active = sim.state.activeTeam;
        boolean maximizing = (active == myTeam);

        List<Action> rawLegal = sim.getLegalActions();
        if (rawLegal.isEmpty()) {
            return evaluate(sim, myTeam);
        }

        List<Action> filtered = filterActions(sim, rawLegal, active, false);
        int beam = (depth >= 3) ? beam1 : (depth == 2 ? beam2 : beam3);
        List<Action> actions = (filtered.size() > beam)
                ? selectTopK(sim, filtered, active, beam)
                : orderSmallList(sim, filtered, active);

        // Cross-scenario killer move promotion at ply 1 for tighter Alpha-Beta cutoffs!
        if (ply == 1 && killerPly1 != null && rootSlot >= 0) {
            Action killer = killerPly1[rootSlot];
            if (killer != null) {
                int kIdx = actions.indexOf(killer);
                if (kIdx > 0) {
                    actions.remove(kIdx);
                    actions.add(0, killer);
                }
            }
        }

        QmcOracle oracle = plyOracles[Math.min(ply, plyOracles.length - 1)];
        Action bestActHere = null;

        if (maximizing) {
            double best = -INF;
            for (int i = 0; i < actions.size(); i++) {
                if (timeUp) break;
                Action a = actions.get(i);
                ArenaEngine child = sim.cloneForSearch();
                oracle.reset(scenarioIdx, ply, shiftBase);
                child.chanceOracle = oracle;
                child.stepLegalForSearch(a);
                int nextDepth = (child.state.activeTeam == active && !child.state.finished) ? depth : depth - 1;
                double v = alphaBetaQmc(child, nextDepth, ply + 1, scenarioIdx, shiftBase, alpha, beta, myTeam, beam1, beam2, beam3, null, -1);
                if (v > best) {
                    best = v;
                    bestActHere = a;
                }
                if (best > alpha) alpha = best;
                if (alpha >= beta) break;
            }
            if (ply == 1 && killerPly1 != null && rootSlot >= 0 && bestActHere != null && !timeUp) {
                killerPly1[rootSlot] = bestActHere;
            }
            return best;
        } else {
            double best = INF;
            for (int i = 0; i < actions.size(); i++) {
                if (timeUp) break;
                Action a = actions.get(i);
                ArenaEngine child = sim.cloneForSearch();
                oracle.reset(scenarioIdx, ply, shiftBase);
                child.chanceOracle = oracle;
                child.stepLegalForSearch(a);
                int nextDepth = (child.state.activeTeam == active && !child.state.finished) ? depth : depth - 1;
                double v = alphaBetaQmc(child, nextDepth, ply + 1, scenarioIdx, shiftBase, alpha, beta, myTeam, beam1, beam2, beam3, null, -1);
                if (v < best) {
                    best = v;
                    bestActHere = a;
                }
                if (best < beta) beta = best;
                if (alpha >= beta) break;
            }
            if (ply == 1 && killerPly1 != null && rootSlot >= 0 && bestActHere != null && !timeUp) {
                killerPly1[rootSlot] = bestActHere;
            }
            return best;
        }
    }

    private boolean checkTimeUp() {
        if (timeUp) return true;
        if ((++nodeCounter & 63) == 0) {
            if (System.nanoTime() >= hardDeadline) {
                timeUp = true;
                return true;
            }
        }
        return false;
    }

    private List<Action> filterActions(ArenaEngine sim, List<Action> legal, int activeTeam, boolean isRoot) {
        int n = legal.size();
        boolean hasNonPass = false;
        for (int i = 0; i < n; i++) {
            String k = legal.get(i).kind;
            if (!"PASS".equals(k) && !"SURRENDER".equals(k)) {
                hasNonPass = true;
                break;
            }
        }
        if (!hasNonPass) {
            List<Action> res = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                if (!"SURRENDER".equals(legal.get(i).kind)) res.add(legal.get(i));
            }
            return res.isEmpty() ? legal : res;
        }

        boolean enemyHasRiposte = false;
        ArrayList<?> enemies = sim.state.teams[1 - activeTeam];
        for (int i = 0; i < enemies.size(); i++) {
            UnitState e = (UnitState) enemies.get(i);
            if (e.alive && !e.isCorpse && e.riposteRounds > 0) {
                enemyHasRiposte = true;
                break;
            }
        }

        List<Action> res = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Action a = legal.get(i);
            if ("SURRENDER".equals(a.kind)) continue;
            if ("PASS".equals(a.kind)) {
                if (isRoot && enemyHasRiposte) {
                    UnitState actor = findUnitFast(sim, activeTeam, a.actorUid);
                    if (actor != null && actor.atDeathsDoor) {
                        res.add(a);
                    }
                }
                continue;
            }
            if (!isRoot && "MOVE".equals(a.kind)) {
                UnitState actor = findUnitFast(sim, activeTeam, a.actorUid);
                if (actor != null && countUsableCombatSkills(actor) >= 2) {
                    continue;
                }
            }
            res.add(a);
        }
        return res.isEmpty() ? legal : res;
    }

    /**
     * Hero-diverse top-K selection: guarantees every unacted hero gets its best move represented
     * before filling remaining slots by highest tactical score (prevents 1 hero's targets from crowding out heals/marks/stuns!).
     */
    private List<Action> selectTopK(ArenaEngine sim, List<Action> actions, int activeTeam, int k) {
        int n = actions.size();
        double[] scores = new double[n];
        for (int i = 0; i < n; i++) {
            scores[i] = quickActionScore(sim, actions.get(i), activeTeam);
        }
        int limit = Math.min(k, n);
        boolean[] used = new boolean[n];
        List<Action> out = new ArrayList<>(limit);
        double[] outSc = new double[limit];

        // Phase 1: Pick the single best move for each distinct unacted hero (up to limit)
        if (limit >= 4 && n > limit) {
            String[] seenUids = new String[4];
            int[] bestIdxForUid = new int[4];
            double[] bestScForUid = new double[4];
            int numUids = 0;
            for (int i = 0; i < n; i++) {
                String uid = actions.get(i).actorUid;
                if (uid == null) continue;
                int slot = -1;
                for (int u = 0; u < numUids; u++) {
                    if (seenUids[u].equals(uid)) { slot = u; break; }
                }
                if (slot < 0 && numUids < 4) {
                    slot = numUids++;
                    seenUids[slot] = uid;
                    bestIdxForUid[slot] = i;
                    bestScForUid[slot] = scores[i];
                } else if (slot >= 0 && scores[i] > bestScForUid[slot]) {
                    bestScForUid[slot] = scores[i];
                    bestIdxForUid[slot] = i;
                }
            }
            for (int a = 0; a < numUids; a++) {
                int best = a;
                for (int b = a + 1; b < numUids; b++) {
                    if (bestScForUid[b] > bestScForUid[best]) best = b;
                }
                if (best != a) {
                    double ts = bestScForUid[a]; bestScForUid[a] = bestScForUid[best]; bestScForUid[best] = ts;
                    int ti = bestIdxForUid[a]; bestIdxForUid[a] = bestIdxForUid[best]; bestIdxForUid[best] = ti;
                }
                if (out.size() < limit && bestScForUid[a] > -150.0) {
                    used[bestIdxForUid[a]] = true;
                    outSc[out.size()] = bestScForUid[a];
                    out.add(actions.get(bestIdxForUid[a]));
                }
            }
        }

        // Phase 2: Fill remaining slots greedily by global highest score
        while (out.size() < limit) {
            int best = -1;
            double bestSc = -1e18;
            for (int i = 0; i < n; i++) {
                if (!used[i] && scores[i] > bestSc) {
                    bestSc = scores[i];
                    best = i;
                }
            }
            if (best < 0) break;
            used[best] = true;
            outSc[out.size()] = bestSc;
            out.add(actions.get(best));
        }

        // Fast cached insertion sort (zero redundant quickActionScore calls!)
        int m = out.size();
        for (int i = 1; i < m; i++) {
            Action key = out.get(i);
            double keySc = outSc[i];
            int j = i - 1;
            while (j >= 0 && outSc[j] < keySc) {
                out.set(j + 1, out.get(j));
                outSc[j + 1] = outSc[j];
                j--;
            }
            out.set(j + 1, key);
            outSc[j + 1] = keySc;
        }
        return out;
    }

    private List<Action> orderSmallList(ArenaEngine sim, List<Action> actions, int activeTeam) {
        int n = actions.size();
        if (n <= 1) return actions;
        return selectTopK(sim, actions, activeTeam, n);
    }

    private double quickActionScore(ArenaEngine sim, Action act, int activeTeam) {
        if ("PASS".equals(act.kind)) return -300.0;
        if ("SURRENDER".equals(act.kind)) return -10000.0;

        UnitState actor = findUnitFast(sim, activeTeam, act.actorUid);
        if (actor == null) return 0.0;

        if ("MOVE".equals(act.kind)) {
            int usableNow = countUsableCombatSkills(actor);
            int targetRank = actor.rank - act.moveDelta;
            int usableAfter = countUsableCombatSkillsAtRank(actor, targetRank);
            if (usableNow == 0 && usableAfter > 0) return 195.0 + usableAfter * 30.0;
            if (usableNow == 1 && usableAfter >= 3) return 115.0;
            return -95.0;
        }

        SkillDef sk = findSkillFast(actor, act.skillId);
        if (sk == null) return 0.0;

        double score = 50.0;
        int oppTeam = 1 - activeTeam;
        ArrayList<?> myUnits = sim.state.teams[activeTeam];

        if (sk.isTransform) {
            if (!actor.isBeast) {
                return 320.0 + sim.countLivingHeroes(oppTeam) * 40.0;
            } else {
                return (actor.hp < actor.maxHp * 0.35 || actor.stress > 130) ? 75.0 : -110.0;
            }
        }

        if (sk.partyBuffs != null && sk.partyBuffs.length > 0) {
            for (BuffDef b : sk.partyBuffs) {
                if (b.duration <= 0) {
                    score += Math.max(95.0, 300.0 - sim.state.roundNum * 22.0);
                    break;
                } else {
                    // Invigorating Vapours (+10 AOE dodge) is super high value!
                    score += "invigorating_vapours".equals(sk.id) ? 185.0 : 50.0;
                }
            }
        }
        if (sk.selfBuffs != null && sk.selfBuffs.length > 0 && !sk.isAttack) {
            for (BuffDef b : sk.selfBuffs) {
                if (b.duration <= 0) {
                    score += Math.max(60.0, 210.0 - sim.state.roundNum * 18.0);
                    break;
                }
            }
        }

        if (sk.partyStressHeal > 0) {
            double totalNeed = 0;
            for (int i = 0; i < myUnits.size(); i++) {
                UnitState a = (UnitState) myUnits.get(i);
                if (a.alive && !a.isCorpse) {
                    if (a.stress >= 155) totalNeed += 165.0;
                    else if (a.stress >= 75) totalNeed += 85.0;
                    else if (a.stress >= 45) totalNeed += 25.0;
                }
            }
            score += totalNeed;
        }

        // Friendly targeting skills
        if ("ally".equals(sk.targetTeam) || "ally_other".equals(sk.targetTeam) || "self".equals(sk.targetTeam)) {
            if (sk.isAoe) {
                int ddAllies = 0, hurtAllies = 0, stressedAllies = 0;
                for (int i = 0; i < myUnits.size(); i++) {
                    UnitState a = (UnitState) myUnits.get(i);
                    if (!a.alive || a.isCorpse) continue;
                    if (a.atDeathsDoor) ddAllies++;
                    else if (a.hp < a.maxHp * 0.72) hurtAllies++;
                    if (a.stress >= 70) stressedAllies++;
                }
                if (sk.healMax > 0 || sk.healPct > 0 || sk.regen != null) {
                    score += ddAllies * 400.0 + hurtAllies * 80.0;
                }
                if (sk.stressHeal > 0) {
                    score += stressedAllies * 85.0;
                }
                if (sk.targetBuffs != null && sk.targetBuffs.length > 0) {
                    score += "invigorating_vapours".equals(sk.id) ? 185.0 : 75.0;
                }
            } else {
                UnitState target = (act.targetUids != null && !act.targetUids.isEmpty())
                        ? findUnitFast(sim, activeTeam, act.targetUids.get(0)) : actor;
                if (target != null) {
                    if (sk.healMax > 0 || sk.healPct > 0 || sk.selfHealMax > 0 || sk.selfHealPct > 0 || sk.regen != null) {
                        if (target.atDeathsDoor) score += 600.0;
                        else if (target.hp < target.maxHp * 0.35) score += 285.0;
                        else if (target.hp < target.maxHp * 0.62) score += 115.0;
                        else score -= 65.0;
                        if (sk.selfHealPct > 0 && actor.hp < actor.maxHp * 0.4) score += 260.0;
                    }
                    if (sk.stressHeal > 0) {
                        if (target.stress >= 170) score += 430.0;
                        else if (target.stress >= 80 && !target.isAfflicted && !target.isVirtuous) score += 265.0;
                        else if (target.stress >= 120) score += 170.0;
                        else if (target.stress >= 55) score += 70.0;
                        else score -= 50.0;
                    }
                    if (sk.guardRounds > 0 || sk.guardMeRounds > 0) {
                        UnitState guarder = sk.guardMeRounds > 0 ? target : actor;
                        UnitState prot = sk.guardMeRounds > 0 ? actor : target;
                        if (guarder.atDeathsDoor || guarder.hp < guarder.maxHp * 0.30) {
                            score -= 220.0; // Never guard with a dying hero!
                        } else if (prot.atDeathsDoor) {
                            score += 390.0;
                        } else if (prot.hp < prot.maxHp * 0.45 || prot.markedRounds > 0 || prot.stress >= 130) {
                            score += 240.0;
                        } else {
                            score += (guarder.riposteRounds > 0 ? 180.0 : 110.0);
                        }
                    }
                    if (sk.stealthRounds > 0 || sk.targetStealthRounds > 0) {
                        score += "grave_robber".equals(actor.heroId) ? 255.0 : 120.0;
                    }
                    if (sk.aegisBlocks > 0) {
                        score += (actor.hp < actor.maxHp * 0.65) ? 230.0 : 135.0;
                    }
                    if (sk.curesBleed || sk.curesBlight) {
                        int dotDmg = totalDotRemaining(target, Models.DOT_BLEED) + totalDotRemaining(target, Models.DOT_BLIGHT);
                        score += dotDmg * 11.0;
                    }
                }
            }
            return score;
        }

        // Enemy targeting skills
        List<String> tUids = act.targetUids;
        if (tUids == null || tUids.isEmpty()) return score;

        int unactedMarkPayoffs = countUnactedMarkPayoffs(sim, activeTeam, actor.uid);
        int hitCount = 0;

        for (int i = 0; i < tUids.size(); i++) {
            UnitState t = findUnitFast(sim, oppTeam, tUids.get(i));
            if (t == null || !t.alive) continue;
            if (t.isCorpse) {
                score += sk.clearsCorpses ? 35.0 : -60.0;
                continue;
            }
            hitCount++;
            double tScore = 0.0;

            if (sk.isAttack && sk.dmgMod > -0.99) {
                if (t.atDeathsDoor) {
                    if (t.aegisBlocks > 0) {
                        tScore += 140.0; // strips Aegis block
                    } else {
                        double dbExtra = sk.deathblowBonus;
                        if (actor.trinkets != null && actor.trinkets.contains("the_finisher")) dbExtra += 25.0;
                        tScore += 580.0 + dbExtra * 8.0;
                    }
                } else {
                    double avgBase = 0.5 * (actor.heroDef.dmgMin + actor.heroDef.dmgMax);
                    double estDmg = avgBase * Math.max(0.1, 1.0 + sk.dmgMod);
                    if (t.markedRounds > 0 && sk.bonusDmgVsMarked > 0) estDmg *= (1.0 + sk.bonusDmgVsMarked);
                    if (t.stunned && sk.bonusDmgVsStunned > 0) estDmg *= (1.0 + sk.bonusDmgVsStunned);
                    if (actor.stealthRounds > 0 && "grave_robber".equals(actor.heroId)) estDmg *= 2.0;
                    if (t.aegisBlocks > 0) estDmg *= 0.15; // Aegis absorbs the hit!
                    if (estDmg >= t.hp && t.aegisBlocks == 0) {
                        tScore += 360.0;
                    } else {
                        tScore += estDmg * 11.5 + (1.0 - (double) t.hp / Math.max(1, t.maxHp)) * 85.0;
                    }
                    if (sk.armorPiercing && t.heroDef.prot >= 0.10) tScore += 35.0;
                }
            }

            int stressTotal = sk.stressDmg + (sk.horror != null ? sk.horror.amount * sk.horror.rounds : 0);
            if (stressTotal > 0) {
                if (t.atDeathsDoor && t.stress + stressTotal >= 200) tScore += 700.0;
                else if (t.stress + stressTotal >= 200) tScore += 440.0;
                else if (!t.isAfflicted && !t.isVirtuous && t.stress < 100 && t.stress + stressTotal >= 100) tScore += 280.0;
                else tScore += stressTotal * (t.stress >= 100 ? 4.8 : 2.9);
            }

            if (sk.bleed != null && !t.atDeathsDoor) tScore += sk.bleed.amount * sk.bleed.rounds * 5.0;
            if (sk.blight != null && !t.atDeathsDoor) tScore += sk.blight.amount * sk.blight.rounds * 5.0;

            if (sk.stunChance > 0 && !t.stunned) {
                tScore += (!t.actedThisRound) ? 250.0 : 135.0;
            }
            if (sk.dazeChance > 0 && !t.dazed && !t.actedThisRound) {
                tScore += 105.0;
            }

            if (sk.breaksGuard) {
                if (t.guardedByUid != null) tScore += 270.0;
                else if (sk.pull <= 0) tScore -= 30.0;
            }

            if (sk.deStealth && t.stealthRounds > 0) {
                tScore += 240.0;
            }

            if (sk.markRounds > 0 && t.markedRounds <= 0) {
                tScore += 80.0 + unactedMarkPayoffs * 115.0;
                if (t.atDeathsDoor && "target_tag".equals(sk.id)) tScore += 165.0;
            }

            if (t.riposteRounds > 0 && sk.triggersRiposte()) {
                tScore -= (actor.atDeathsDoor ? 450.0 : 90.0);
            }

            if (t.guardedByUid != null && !sk.ignoresGuard && !sk.breaksGuard) {
                boolean trinketIgnoreGuard = t.markedRounds > 0 && ("arbalest".equals(actor.heroId) || "musketeer".equals(actor.heroId));
                boolean grStealthIgnore = actor.stealthRounds > 0 && "grave_robber".equals(actor.heroId);
                if (!trinketIgnoreGuard && !grStealthIgnore) {
                    tScore *= 0.62;
                }
            }

            score += tScore;
        }

        if (sk.riposteRounds > 0) {
            score += (actor.riposteRounds <= 0) ? 170.0 : 50.0;
        }
        if (sk.partyCleanse) {
            for (int i = 0; i < myUnits.size(); i++) {
                UnitState a = (UnitState) myUnits.get(i);
                if (a.alive && !a.isCorpse) {
                    if (a.stunned) score += 160.0;
                    else if (a.markedRounds > 0 && a.hp < a.maxHp * 0.5) score += 60.0;
                    else if (a.dazed) score += 20.0;
                }
            }
        }

        if (hitCount == 0 && !sk.partyCleanse && sk.partyStressHeal <= 0) {
            score -= 120.0;
        }

        return score;
    }

    // ==================== CALIBRATED BOARD EVALUATION (v4) ====================

    private double terminalScore(ArenaEngine sim, int myTeam) {
        Integer w = sim.state.winner;
        if (w == null) return 0.0;
        if (w == myTeam) return WIN_SCORE - sim.state.roundNum * 100.0;
        return -WIN_SCORE + sim.state.roundNum * 100.0;
    }

    private double evaluate(ArenaEngine sim, int myTeam) {
        if (sim.state.finished) {
            return terminalScore(sim, myTeam);
        }

        int oppTeam = 1 - myTeam;
        int roundNum = sim.state.roundNum;

        int myMarkPayoffs = countLivingMarkPayoffs(sim, myTeam);
        int oppMarkPayoffs = countLivingMarkPayoffs(sim, oppTeam);
        int myUnactedMarkPayoffs = countUnactedMarkPayoffs(sim, myTeam, null);
        int oppUnactedMarkPayoffs = countUnactedMarkPayoffs(sim, oppTeam, null);

        double myVal = evaluateTeam(sim, myTeam, roundNum, oppMarkPayoffs, oppUnactedMarkPayoffs);
        double oppVal = evaluateTeam(sim, oppTeam, roundNum, myMarkPayoffs, myUnactedMarkPayoffs);

        double tempo = (sim.state.activeTeam == myTeam) ? 38.0 : -38.0;
        return myVal - oppVal + tempo;
    }

    private double evaluateTeam(ArenaEngine sim, int team, int roundNum,
                                int enemyMarkPayoffs, int enemyUnactedMarkPayoffs) {
        ArrayList<?> units = sim.state.teams[team];
        int livingCount = sim.countLivingHeroes(team);
        int living = 0;
        double total = 0.0;
        double minUnitHealthScore = 1e9;
        double minEffHp = 1e9;

        double permFactor = Math.min(6.2, Math.max(1.5, 9.8 - roundNum * 0.50));

        for (int i = 0; i < units.size(); i++) {
            UnitState u = (UnitState) units.get(i);
            if (!u.alive || u.isCorpse) continue;
            living++;

            // 1. Living hero base value + healer/engine threat bonus (scales when teammates alive!)
            double val = 2000.0 + heroEngineBonus(u.heroId, livingCount);

            // 2. DoTs & Regen projection
            double bleedDmg = 0.0, blightDmg = 0.0, horrorDmg = 0.0, regenHeal = 0.0;
            for (int d = 0; d < u.dots.size(); d++) {
                ActiveDot dot = (ActiveDot) u.dots.get(d);
                if (dot.roundsLeft <= 0) continue;
                double w = 0.85 + Math.max(0, dot.roundsLeft - 1) * 0.42;
                if (dot.kind == Models.DOT_BLEED) bleedDmg += dot.amount * w;
                else if (dot.kind == Models.DOT_BLIGHT) blightDmg += dot.amount * w;
                else if (dot.kind == Models.DOT_HORROR) horrorDmg += dot.amount * (0.90 + Math.max(0, dot.roundsLeft - 1) * 0.55);
                else if (dot.kind == Models.DOT_REGEN) regenHeal += dot.amount * (0.80 + Math.max(0, dot.roundsLeft - 1) * 0.40);
            }

            double effHp = Math.max(0.0, Math.min(u.maxHp, u.hp - (bleedDmg + blightDmg) + regenHeal));
            double hpRatio = effHp / Math.max(1.0, u.maxHp);

            // v7.1 Balanced Focus-Fire HP Curve (sharp on Dance without overpowering Stress/Mark!)
            double concaveHp = 0.42 * hpRatio + 0.58 * Math.sqrt(hpRatio);
            val += 685.0 * concaveHp + 5.2 * effHp;
            if (!u.atDeathsDoor && effHp < 16.0) {
                double lowGap = 16.0 - effHp;
                val -= lowGap * lowGap * 0.30;
            }
            if (effHp < minEffHp) minEffHp = effHp;

            // Death's Door cliff with survival mitigation awareness (Aegis / Guard / Stealth / Regen)!
            if (u.atDeathsDoor) {
                double ddPen = 740.0 + u.deathblowResPenalty * 10.5;
                if (u.aegisBlocks > 0) ddPen -= 230.0;
                if (u.guardedByUid != null) ddPen -= 155.0;
                if (u.stealthRounds > 0) ddPen -= 120.0;
                if (regenHeal > bleedDmg + blightDmg + 0.5) ddPen -= 130.0;
                val -= Math.max(200.0, ddPen);

                double effStressDD = u.stress + horrorDmg;
                if (effStressDD >= 200.0) {
                    val -= 1450.0; // Guaranteed Heart Attack death!
                } else if (effStressDD >= 135.0) {
                    val -= (effStressDD - 135.0) * 14.5;
                }
            } else if (effHp <= 0.5) {
                val -= 360.0;
            }

            // 3. Proportional Convex Stress Curve (matches golden 0.11 Stress/HP ratio of v3!)
            double effStress = u.stress + horrorDmg;
            boolean isFlag = "flagellant".equals(u.heroId);
            double sPen;
            if (effStress <= 30.0) {
                sPen = effStress * 2.85;
            } else if (effStress <= 75.0) {
                sPen = 85.5 + (effStress - 30.0) * 4.1;
            } else if (effStress < 100.0) {
                sPen = 270.0 + (effStress - 75.0) * (isFlag ? 2.2 : 7.0);
            } else if (effStress <= 155.0) {
                double base100 = isFlag ? 325.0 : 445.0;
                sPen = base100 + (effStress - 100.0) * 8.2;
            } else {
                double base155 = (isFlag ? 325.0 : 445.0) + 451.0;
                sPen = base155 + (effStress - 155.0) * 15.0;
                if (effStress >= 200.0) sPen += 920.0;
            }
            val -= sPen;

            if (u.isAfflicted) {
                val -= isFlag ? 45.0 : 320.0;
            } else if (u.isVirtuous) {
                val += 360.0;
            }

            // 4. Action Economy (calibrated to turn value without causing flare spam)
            if (u.stunned) {
                val -= u.actedThisRound ? 255.0 : 155.0;
            } else if (!u.actedThisRound) {
                val += u.dazed ? 135.0 : 175.0;
            }

            // 5. Tactical Statuses (with Death's-Door Guarding suicide prevention!)
            if (u.guardedByUid != null) {
                double gBonus = 75.0;
                if (u.atDeathsDoor || hpRatio < 0.45 || u.stress >= 130 || u.markedRounds > 0) gBonus += 105.0;
                val += gBonus;
            }
            if (u.guardingUid != null) {
                if (u.atDeathsDoor) val -= 380.0;
                else if (hpRatio < 0.35) val -= 140.0;
                else val += 35.0;
            }
            if (u.riposteRounds > 0) {
                val += 105.0 * Math.min(2.2, u.riposteRounds);
            }
            if (u.stealthRounds > 0) {
                val += 115.0;
                if ("grave_robber".equals(u.heroId)) val += 165.0;
            }
            if (u.aegisBlocks > 0) {
                val += 95.0 * u.aegisBlocks;
            }
            if (u.markedRounds > 0) {
                if (enemyMarkPayoffs > 0) {
                    val -= 85.0 + enemyUnactedMarkPayoffs * 42.0;
                } else {
                    val -= 28.0;
                }
            }
            if (u.isBeast) {
                val += 42.0;
            }
            if (u.finaleBonusPct > 0) {
                val += 1.6 * u.finaleBonusPct;
            }

            // 6. Calibrated Combat Buffs & Debuffs
            for (int b = 0; b < u.buffs.size(); b++) {
                ActiveBuff ab = (ActiveBuff) u.buffs.get(b);
                if (ab.source != null && ab.source.startsWith("trinket:")) continue;
                if (ab.condBit != StatKey.COND_NONE) continue;
                double durW = (ab.roundsLeft < 0) ? permFactor : Math.min(2.2, ab.roundsLeft);
                double statVal;
                switch (ab.statId) {
                    case StatKey.PROT -> statVal = ab.value * 110.0;
                    case StatKey.DODGE -> statVal = ab.value * 0.85;
                    case StatKey.ACC -> statVal = ab.value * 0.55;
                    case StatKey.DMG_PCT -> statVal = ab.value * 85.0;
                    case StatKey.CRIT -> statVal = ab.value * 2.0;
                    case StatKey.STRESS_RES -> statVal = ab.value * 0.95;
                    case StatKey.DEATHBLOW_RES -> statVal = ab.value * (u.atDeathsDoor ? 9.5 : 1.0);
                    case StatKey.DAMAGE_TAKEN_PCT -> statVal = -ab.value * 90.0;
                    case StatKey.CRITS_RECEIVED -> statVal = -ab.value * 2.0;
                    case StatKey.HEAL_RECV_PCT -> statVal = ab.value * 25.0;
                    default -> statVal = 0.0;
                }
                val += statVal * durW;
            }

            // 7. Positional Usability Penalty & Conserved Defensive Charges
            int usable = countUsableCombatSkills(u);
            if (usable == 0) val -= 240.0;
            else if (usable == 1) val -= 85.0;

            // Small bonus for conserving limited defensive charges (prevents wasting Sway/Redeem/Solemnity at 100% HP)
            if (u.equippedSkillDefs != null && u.skillUses != null) {
                for (SkillDef sd : u.equippedSkillDefs) {
                    if (sd.maxUses > 0 && ("serpents_sway".equals(sd.id) || "redeem".equals(sd.id)
                            || "solemnity".equals(sd.id) || "lick_wounds".equals(sd.id))) {
                        int used = ((Number) u.skillUses.getOrDefault(sd.id, 0)).intValue();
                        int rem = Math.max(0, sd.maxUses - used);
                        val += rem * 22.0;
                    }
                }
            }

            total += val;

            double surv = hpRatio * 100.0 - Math.max(0.0, effStress - 100.0) * 0.65;
            if (u.atDeathsDoor) surv -= 95.0;
            if (surv < minUnitHealthScore) minUnitHealthScore = surv;
        }

        if (living > 0 && minUnitHealthScore < 55.0) {
            total += (minUnitHealthScore - 55.0) * 2.3;
        }
        if (living > 0 && minEffHp < 20.0) {
            double gap = 20.0 - minEffHp;
            total -= gap * gap * 0.28;
        }

        total += living * living * 80.0;
        return total;
    }

    private static double heroEngineBonus(String hid, int livingTeammates) {
        double supportScale = livingTeammates >= 2 ? 1.0 : 0.35;
        return switch (hid) {
            case "occultist", "vestal", "antiquarian" -> 110.0 + 130.0 * supportScale;
            case "plague_doctor", "abomination", "shieldbreaker", "grave_robber" -> 145.0;
            case "highwayman", "man_at_arms", "crusader", "bounty_hunter", "arbalest" -> 105.0;
            default -> 45.0;
        };
    }

    // ==================== FAST HELPERS ====================

    private static UnitState findUnitFast(ArenaEngine sim, int team, String uid) {
        ArrayList<?> list = sim.state.teams[team];
        for (int i = 0; i < list.size(); i++) {
            UnitState u = (UnitState) list.get(i);
            if (u.uid.equals(uid)) return u;
        }
        return null;
    }

    private static SkillDef findSkillFast(UnitState u, String skillId) {
        if (u.equippedSkillDefs != null) {
            for (SkillDef s : u.equippedSkillDefs) {
                if (s.id.equals(skillId)) return s;
            }
        }
        for (SkillDef s : u.heroDef.skills) {
            if (s.id.equals(skillId)) return s;
        }
        return null;
    }

    private static int countUsableCombatSkills(UnitState u) {
        return countUsableCombatSkillsAtRank(u, u.rank);
    }

    private static int countUsableCombatSkillsAtRank(UnitState u, int rank) {
        if (rank < 1 || rank > 4) return 0;
        SkillDef[] defs = u.equippedSkillDefs;
        if (defs == null) return 2;
        int count = 0;
        for (SkillDef s : defs) {
            if (s.isTransform) continue;
            if (s.abomForm != null && !s.abomForm.isEmpty()) {
                if ("beast".equals(s.abomForm) && !u.isBeast) continue;
                if ("human".equals(s.abomForm) && u.isBeast) continue;
            }
            if (s.canLaunchFrom(rank)) count++;
        }
        return count;
    }

    private static int totalDotRemaining(UnitState u, int dotKind) {
        int sum = 0;
        for (int i = 0; i < u.dots.size(); i++) {
            ActiveDot d = (ActiveDot) u.dots.get(i);
            if (d.kind == dotKind && d.roundsLeft > 0) sum += d.amount * d.roundsLeft;
        }
        return sum;
    }

    private static boolean isMarkPayoffHero(String hid) {
        return "arbalest".equals(hid) || "musketeer".equals(hid) || "bounty_hunter".equals(hid)
                || "houndmaster".equals(hid) || "highwayman".equals(hid) || "grave_robber".equals(hid);
    }

    private static int countLivingMarkPayoffs(ArenaEngine sim, int team) {
        ArrayList<?> list = sim.state.teams[team];
        int c = 0;
        for (int i = 0; i < list.size(); i++) {
            UnitState u = (UnitState) list.get(i);
            if (u.alive && !u.isCorpse && isMarkPayoffHero(u.heroId)) c++;
        }
        return c;
    }

    private static int countUnactedMarkPayoffs(ArenaEngine sim, int team, String excludeUid) {
        ArrayList<?> list = sim.state.teams[team];
        int c = 0;
        for (int i = 0; i < list.size(); i++) {
            UnitState u = (UnitState) list.get(i);
            if (u.alive && !u.isCorpse && !u.actedThisRound && !u.stunned && isMarkPayoffHero(u.heroId)) {
                if (excludeUid == null || !excludeUid.equals(u.uid)) c++;
            }
        }
        return c;
    }

    private static int argMax(double[] arr, int len) {
        int best = 0;
        double bestV = arr[0];
        for (int i = 1; i < len; i++) {
            if (arr[i] > bestV) {
                bestV = arr[i];
                best = i;
            }
        }
        return best;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
