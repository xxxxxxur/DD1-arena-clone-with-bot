package com.circus.championship;

import com.circus.bot.BotContext;

import java.lang.reflect.Constructor;
import java.util.*;

/**
 * Registry for all Championship Bots (located in top-level {@code championship_bot/} folder).
 * Provides metadata for UI selectors and instantiates any of the 6 tier x strategy Championship Bots.
 */
public final class ChampionshipRegistry {

    public record Entry(
            String id,
            String className,
            String tier,
            String bpStrategy,
            String labelZh,
            String labelEn,
            String descZh,
            String descEn
    ) {
        public Map<String, String> toMap() {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("class_name", className);
            m.put("tier", tier);
            m.put("bp_strategy", bpStrategy);
            m.put("label", labelZh);
            m.put("label_zh", labelZh);
            m.put("label_en", labelEn);
            m.put("desc_zh", descZh);
            m.put("desc_en", descEn);
            return m;
        }
    }

    private static final List<Entry> ENTRIES = List.of(
            new Entry(
                    "gpt_6_3_astra",
                    "championship_bot.GPT_6_3A",
                    "T0+",
                    "execution",
                    "[T0+ · 冠军] GPT 6.3 Astra (31点分层采样 · 极速处决)",
                    "[T0+ · Champion] GPT 6.3 Astra (31-pt Stratified · Execution)",
                    "真随机锦标赛56-0全胜冠军：31样本3通道重归一化期望搜索 + 十字军/赏金P3复用极速斩杀",
                    "True-RNG 56-0 Champion: 31-sample 3-lane renormalized ChanceOracle + Crusader/BH P3 execution"
            ),
            new Entry(
                    "gpt_6_2_astra",
                    "championship_bot.GPT_6_2A",
                    "T0",
                    "counterpoint",
                    "[T0 · 亚军] GPT 6.2 Astra (P3永动修女 · 针对换装)",
                    "[T0 · Runner-Up] GPT 6.2 Astra (P3 Vestal · Counter-Equip)",
                    "真随机47-9独一档亚军：位掩码无畏机会成本BP、P3永动修女与反拉人换装 + 多样本搜索",
                    "True-RNG 47-9 Runner-Up: Bitmask reserve-cost BP, P3 Vestal core, anti-pull counter-loadouts"
            ),
            new Entry(
                    "gemini_4_neon",
                    "championship_bot.Gemini_4N",
                    "T1",
                    "expectimax",
                    "[T1 · 季军] Gemini 4 Neon (16样本Expectimax · 正交拉丁方)",
                    "[T1 · 3rd] Gemini 4 Neon (16-Sample Expectimax · Latin-Square)",
                    "非GPT_6阵营最强者：16样本去重根层期望 + 4世界正交拉丁方Alpha-Beta + 均衡三局体系",
                    "Top challenger: 16-sample deduped root Expectimax + 4-world orthogonal Latin-Square Alpha-Beta"
            ),
            new Entry(
                    "gemini_4_hydrogen",
                    "championship_bot.Gemini_4H",
                    "T1",
                    "blueprint",
                    "[T1 · 黑马] Gemini 4 Hydrogen (闪避恐怖 · G3华丽舞队)",
                    "[T1 · Dark Horse] Gemini 4 Hydrogen (Dodge Horror · Dance G3)",
                    "真随机59.4% & 单败淘汰亚军：2088行巨型蓝图库，高闪避心脏病折磨流与G3舞队绝杀",
                    "True-RNG 59.4% & Single-elim runner-up: 2088-line blueprint library, Dodge Horror & G3 Dance"
            ),
            new Entry(
                    "gpt_6_3_luna",
                    "championship_bot.GPT_luna_next",
                    "T1",
                    "crn_3stage",
                    "[T1 · 灰度测试] GPT 6.3 Luna (3060全阵 · 3阶段CRN)",
                    "[T1 · Gray Test] GPT 6.3 Luna (3060 Lineups · 3-Stage CRN)",
                    "真随机56.2% (ELO 1613)：枚举全3060种阵容+苦修/咒缚核心，3阶段CRN多采样前瞻",
                    "True-RNG 56.2% (ELO 1613): full 3,060-lineup eval + 3-stage CRN multi-sample rollout"
            ),
            new Entry(
                    "gemini_4_helium",
                    "championship_bot.Gemini_4HL",
                    "T2 · 黑马",
                    "antithetic",
                    "[T2 · 黑马] Gemini 4 Helium (对偶CRN · 零冲突三局)",
                    "[T2 · Dark Horse] Gemini 4 Helium (Antithetic CRN · 3-Game Plan)",
                    "真随机48.4% & 单败四强：对偶方差缩减CRN搜索 + 压力链/标记爆发/苦修三局零冲突体系",
                    "True-RNG 48.4% & Semifinalist: Antithetic CRN rollout search + zero-conflict 3-game BO3 plans"
            ),
            new Entry(
                    "deepseek_1214",
                    "championship_bot.DeepSeek_Next",
                    "T3",
                    "planned",
                    "[T3] DeepSeek V4.1F 1214 (DeepSeek Next · P3留强避锁)",
                    "[T3] DeepSeek V4.1F 1214 (DeepSeek Next · Planned P3 Draft)",
                    "真随机25.0%：将最强双核留至P3躲避无畏自锁 + 确定性期望Oracle与回合威胁补偿",
                    "True-RNG 25.0%: saves top duo for P3 double-pick + deterministic expected-value Oracle"
            ),
            new Entry(
                    "gpt_6_luna",
                    "championship_bot.GPT_luna",
                    "T3",
                    "heuristic",
                    "[T3] GPT 6 Luna (启发式直觉 · 浅层前瞻)",
                    "[T3] GPT 6 Luna (Heuristic Model · Shallow Lookahead)",
                    "真随机10.9%：灵活角色池BP + 70%静态技能目标估值模型与3宽度浅层前瞻",
                    "True-RNG 10.9%: flexible role draft + 70% static skill/target heuristic with 3-wide lookahead"
            ),
            new Entry(
                    "deepseek_1017",
                    "championship_bot.DeepSeek",
                    "T3",
                    "package",
                    "[T3] DeepSeek V4.1F 1017 (训犬神秘P3复用 · 稳健搜索)",
                    "[T3] DeepSeek V4.1F 1017 (HM+Occ P3 Core · Beam Alpha-Beta)",
                    "第一季53.6% / 真随机4.7%：固定训犬师+神秘学者P3三局复用 + Beam/Alpha-Beta搜索",
                    "S1 53.6% / True-RNG 4.7%: shared Houndmaster+Occultist P3 backline + Beam/Alpha-Beta"
            )
    );

    private static final List<Entry> LEGACY_ENTRIES = List.of(
            new Entry(
                    "champ_s_counter",
                    "championship_bot.GrandmasterCounterBot",
                    "S",
                    "counter",
                    "[S · 体系反制] 宗师·反制裂阵 (随机博弈 + 体系反制BP)",
                    "[S · Counter] Grandmaster Counter (Stochastic + Counter BP)",
                    "顶级随机博弈搜索 (0.25s) + 进攻核心与针对性Ban/反制BP",
                    "S-tier AdaptiveStochastic (0.25s) + Aggressive Counter-Synergy BP"
            ),
            new Entry(
                    "champ_s_denial",
                    "championship_bot.GrandmasterDenialBot",
                    "S",
                    "denial",
                    "[S · 稳健封锁] 宗师·铁幕封锁 (随机博弈 + 稳健封锁BP)",
                    "[S · Denial] Grandmaster Denial (Stochastic + Denial BP)",
                    "顶级随机博弈搜索 (0.25s) + 高容错锚点与强力威胁封锁BP",
                    "S-tier AdaptiveStochastic (0.25s) + Control & Threat Denial BP"
            ),
            new Entry(
                    "champ_a_counter",
                    "championship_bot.MasterCounterBot",
                    "A",
                    "counter",
                    "[A · 体系反制] 大师·神经裂阵 (DeepSets神经 + 体系反制BP)",
                    "[A · Counter] Master Counter (DeepSets + Counter BP)",
                    "强力DeepSets神经搜索 (0.25s) + 进攻核心与针对性Ban/反制BP",
                    "A-tier DeepSets Neural Search (0.25s) + Aggressive Counter-Synergy BP"
            ),
            new Entry(
                    "champ_a_denial",
                    "championship_bot.MasterDenialBot",
                    "A",
                    "denial",
                    "[A · 稳健封锁] 大师·神经铁幕 (DeepSets神经 + 稳健封锁BP)",
                    "[A · Denial] Master Denial (DeepSets + Denial BP)",
                    "强力DeepSets神经搜索 (0.25s) + 高容错锚点与强力威胁封锁BP",
                    "A-tier DeepSets Neural Search (0.25s) + Control & Threat Denial BP"
            ),
            new Entry(
                    "champ_b_counter",
                    "championship_bot.ChallengerCounterBot",
                    "B+",
                    "counter",
                    "[B+ · 体系反制] 挑战者·锐锋 (经典搜索 + 体系反制BP)",
                    "[B+ · Counter] Challenger Counter (Classic Search + Counter BP)",
                    "经典Alpha-Beta树搜索 (0.25s) + 进攻核心与针对性Ban/反制BP",
                    "B+ CircusSearchBot (0.25s) + Aggressive Counter-Synergy BP"
            ),
            new Entry(
                    "champ_b_denial",
                    "championship_bot.ChallengerDenialBot",
                    "B+",
                    "denial",
                    "[B+ · 稳健封锁] 挑战者·壁垒 (经典搜索 + 稳健封锁BP)",
                    "[B+ · Denial] Challenger Denial (Classic Search + Denial BP)",
                    "经典Alpha-Beta树搜索 (0.25s) + 高容错锚点与强力威胁封锁BP",
                    "B+ CircusSearchBot (0.25s) + Control & Threat Denial BP"
            ),
            new Entry(
                    "champ_random",
                    "championship_bot.RandomChampionshipBot",
                    "Random",
                    "random",
                    "[Random] 随机陪练 (RandomBot)",
                    "[Random] Random Sparring Bot",
                    "随机 BP、随机配装与随机出招，用于快速冒烟测试",
                    "Random BP, random loadout, and random combat actions"
            )
    );

    private static final Map<String, Entry> BY_ID = new LinkedHashMap<>();
    private static final Map<String, Entry> BY_CLASS = new LinkedHashMap<>();

    static {
        for (Entry e : ENTRIES) {
            BY_ID.put(e.id.toLowerCase(Locale.ROOT), e);
            BY_CLASS.put(e.className, e);
        }
        for (Entry e : LEGACY_ENTRIES) {
            BY_ID.putIfAbsent(e.id.toLowerCase(Locale.ROOT), e);
            BY_CLASS.putIfAbsent(e.className, e);
        }
        BY_ID.put("random", BY_ID.get("champ_random"));
        BY_ID.put("weak", BY_ID.get("champ_b_counter"));
        BY_ID.put("mid", BY_ID.get("champ_a_counter"));
        BY_ID.put("strong", BY_ID.get("champ_s_counter"));
    }

    private ChampionshipRegistry() {}

    public static List<Map<String, String>> availableChampionshipBots() {
        List<Map<String, String>> out = new ArrayList<>(ENTRIES.size());
        for (Entry e : ENTRIES) out.add(e.toMap());
        return out;
    }

    public static List<Entry> entries() {
        return ENTRIES;
    }

    public static Entry lookup(String idOrClass) {
        if (idOrClass == null || idOrClass.isBlank()) return ENTRIES.get(0);
        String key = idOrClass.trim();
        Entry byId = BY_ID.get(key.toLowerCase(Locale.ROOT));
        if (byId != null) return byId;
        Entry byCls = BY_CLASS.get(key);
        if (byCls != null) return byCls;
        return null;
    }

    public static ChampionshipBot create(String idOrClass, String nameOverride, Long seed) {
        return create(idOrClass, nameOverride, seed, null, null);
    }

    public static ChampionshipBot create(
            String idOrClass, String nameOverride, Long seed, Double timeBudgetSec, Integer stepBudget
    ) {
        Entry entry = lookup(idOrClass);
        String className = entry != null ? entry.className : idOrClass.trim();
        String botId = entry != null ? entry.id : className;
        String displayName = (nameOverride != null && !nameOverride.isBlank())
                ? nameOverride
                : (entry != null ? entry.labelZh : className);

        double effTime = (timeBudgetSec != null && Double.isFinite(timeBudgetSec) && timeBudgetSec > 0)
                ? timeBudgetSec
                : ChampionshipBot.CHAMPIONSHIP_BUDGET_SEC;
        Map<String, Object> opts = new LinkedHashMap<>();
        opts.put("time_budget", effTime);
        if (stepBudget != null && stepBudget > 0) {
            opts.put("step_budget", stepBudget);
        }

        BotContext ctx = new BotContext(
                botId,
                displayName,
                null,
                null,
                opts,
                seed,
                effTime
        );

        try {
            Class<?> cls = Class.forName(className);
            if (!ChampionshipBot.class.isAssignableFrom(cls)) {
                throw new IllegalArgumentException("Class " + className + " does not implement ChampionshipBot");
            }
            Constructor<?> ctor = cls.getConstructor(BotContext.class);
            return (ChampionshipBot) ctor.newInstance(ctx);
        } catch (Exception e) {
            throw new RuntimeException("Failed to instantiate ChampionshipBot '" + className + "': " + e.getMessage(), e);
        }
    }
}
