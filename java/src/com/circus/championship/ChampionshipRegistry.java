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
                    "champ_s_counter",
                    "championship_bot.GrandmasterCounterBot",
                    "S",
                    "counter",
                    "[S · 体系反制] 宗师·反制裂阵 (随机博弈 + 体系反制BP)",
                    "[S · Counter] Grandmaster Counter (Stochastic + Counter BP)",
                    "顶级随机博弈搜索 (0.6s) + 进攻核心与针对性Ban/反制BP",
                    "S-tier AdaptiveStochastic (0.6s) + Aggressive Counter-Synergy BP"
            ),
            new Entry(
                    "champ_s_denial",
                    "championship_bot.GrandmasterDenialBot",
                    "S",
                    "denial",
                    "[S · 稳健封锁] 宗师·铁幕封锁 (随机博弈 + 稳健封锁BP)",
                    "[S · Denial] Grandmaster Denial (Stochastic + Denial BP)",
                    "顶级随机博弈搜索 (0.6s) + 高容错锚点与强力威胁封锁BP",
                    "S-tier AdaptiveStochastic (0.6s) + Control & Threat Denial BP"
            ),
            new Entry(
                    "champ_a_counter",
                    "championship_bot.MasterCounterBot",
                    "A",
                    "counter",
                    "[A · 体系反制] 大师·神经裂阵 (DeepSets神经 + 体系反制BP)",
                    "[A · Counter] Master Counter (DeepSets + Counter BP)",
                    "强力DeepSets神经搜索 (0.6s) + 进攻核心与针对性Ban/反制BP",
                    "A-tier DeepSets Neural Search (0.6s) + Aggressive Counter-Synergy BP"
            ),
            new Entry(
                    "champ_a_denial",
                    "championship_bot.MasterDenialBot",
                    "A",
                    "denial",
                    "[A · 稳健封锁] 大师·神经铁幕 (DeepSets神经 + 稳健封锁BP)",
                    "[A · Denial] Master Denial (DeepSets + Denial BP)",
                    "强力DeepSets神经搜索 (0.6s) + 高容错锚点与强力威胁封锁BP",
                    "A-tier DeepSets Neural Search (0.6s) + Control & Threat Denial BP"
            ),
            new Entry(
                    "champ_b_counter",
                    "championship_bot.ChallengerCounterBot",
                    "B+",
                    "counter",
                    "[B+ · 体系反制] 挑战者·锐锋 (经典搜索 + 体系反制BP)",
                    "[B+ · Counter] Challenger Counter (Classic Search + Counter BP)",
                    "经典Alpha-Beta树搜索 (0.6s) + 进攻核心与针对性Ban/反制BP",
                    "B+ CircusSearchBot (0.6s) + Aggressive Counter-Synergy BP"
            ),
            new Entry(
                    "champ_b_denial",
                    "championship_bot.ChallengerDenialBot",
                    "B+",
                    "denial",
                    "[B+ · 稳健封锁] 挑战者·壁垒 (经典搜索 + 稳健封锁BP)",
                    "[B+ · Denial] Challenger Denial (Classic Search + Denial BP)",
                    "经典Alpha-Beta树搜索 (0.6s) + 高容错锚点与强力威胁封锁BP",
                    "B+ CircusSearchBot (0.6s) + Control & Threat Denial BP"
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
