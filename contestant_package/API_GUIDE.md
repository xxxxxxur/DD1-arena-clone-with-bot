# Java 冠军赛 Bot API 参考手册

本文档介绍编写 `MyChampionshipBot.java` 所需的全部核心类与方法。

---

## 1. `com.circus.championship.ChampionshipBot`

你的 Bot 需实现 `ChampionshipBot` 接口（推荐同时 `extends AbstractBot`），并提供 `public MyChampionshipBot(BotContext ctx)` 构造方法。

| 方法 | 说明 |
|---|---|
| `List<String> chooseDraftAction(DraftSnapshot snapshot, int seat, long seed)` | BP 决策：`P1/B1/P2` 返回 1 个英雄 ID，`P3` 返回 2 个不重复英雄 ID，必须全部在 `snapshot.legalHeroes()` 中。限时 0.25s。 |
| `TeamConfig buildLoadout(List<String> pickedHeroes, DraftSnapshot snapshot, int seat, long seed)` | 将 4 名已选英雄排定 1~4 号位，并配置合法技能与饰品。 |
| `Action chooseAction(Observation obs, ArenaEngine engine)` | 战斗决策：从 `obs.legalActions` 中返回一个合法动作。限时 0.25s。 |
| `void onMatchStart(int teamId, long seed)` | 可选生命周期钩子：每小局战斗开始时调用。 |
| `void onMatchEnd(Integer winner, String reason)` | 可选生命周期钩子：每小局战斗结束时调用。 |

---

## 2. `DraftState.DraftSnapshot`（BP 观测快照）

不可变 `record`，包含以下字段方法：
- `int seriesGame()`：当前是 BO3 第几小局（`1`, `2`, `3`）。
- `int[] seriesScore()`：当前大比分 `[team0Wins, team1Wins]`。
- `DraftState.Step step()`：当前步骤（`P1`, `B1`, `P2`, `P3`），其中 `step().requiredCount` 为本步需提交的英雄数量，`step().isBan` 表示是否为 Ban 步。
- `List<String> myPicks()` / `enemyPicks()`：双方已选英雄列表。
- `List<String> effectiveBans()`：已生效的全局禁用英雄。
- `List<String> mySelfLocks()` / `enemySelfLocks()`：双方因 BO3 无畏规则被自锁的英雄。
- `List<String> legalHeroes()`：本步合法可选/可禁英雄 ID 列表。
- `List<String> allHeroes()`：全部 18 名英雄 ID。

---

## 3. `TeamConfig` 与 `HeroLoadout`（配装模型）

位于 `com.circus.engine.Models`：

```java
List<HeroLoadout> list = List.of(
    new HeroLoadout("crusader", List.of("smite", "stunning_blow", "battle_heal", "holy_lance"),
                    List.of("sacred_blade", "brass_knuckles"), "A", ""),
    ...
);
TeamConfig cfg = new TeamConfig("My Team", list);
String err = ArenaEngine.validateTeamConfig(cfg); // 返回 null 表示完全合法
```

---

## 4. `Observation` 与 `Action`（战斗观测与动作）

位于 `com.circus.engine.Models`：

### `Observation`
- `int viewerTeam`：己方队伍索引（`0` 或 `1`）。
- `int roundNum`：当前回合数（从 1 开始）。
- `int activeTeam`：当前行动方索引。
- `List<Map<String, Object>> myUnits` / `enemyUnits`：双方单位状态（包含 `uid`, `hero_id`, `rank`, `hp`, `max_hp`, `stress`, `alive`, `is_corpse`, `acted_this_round`, `selectable`, `stunned`, `dazed`, `at_deaths_door`, `marked_rounds`, `stealth_rounds`, `riposte_rounds`, `guarding_uid`, `guarded_by_uid`, `aegis_blocks`, `is_beast`, `dots`, `stats` 等）。
- `List<Action> legalActions`：当前全部合法动作（含 `"SKILL"`, `"MOVE"`, `"PASS"`, `"SURRENDER"`）。

### `Action`
- `String kind`：`"SKILL"` / `"MOVE"` / `"PASS"` / `"SURRENDER"`
- `String actorUid`：行动英雄 UID
- `String skillId`：技能 ID（仅 `SKILL`）
- `int moveDelta`：换位步数（仅 `MOVE`，正数前进，负数后退）
- `List<String> targetUids`：目标 UID 列表（仅 `SKILL`）

---

## 5. 高性能搜索接口（`ArenaEngine`）

传入 `chooseAction` 的 `engine` 是当前小局的隔离副本，但为避免污染搜索树分支，**每次模拟不同分支前必须克隆**：

- `ArenaEngine sim = engine.cloneForSearch();` — **零事件分配的轻量克隆**（推荐用于 Alpha-Beta / Expectimax / MCTS 搜索）。
- `sim.getLegalActions(teamIdx)` — 获取指定队伍的合法动作列表。
- `sim.applyAction(action, true)` — 推进状态（`quiet = true` 不产生日志事件）。
- `sim.state.finished` / `sim.state.winner` — 判断对局是否结束及胜者。
- `sim.state.teams[teamIdx]` — 直接访问低开销内部单位数组 `UnitState[]`。
- `EffectiveStats` & `StatKey` — 快速计算含 Buff/Debuff/饰品修正后的实时属性。
- `GameData.get()` — 获取全部 18 英雄（`heroes`）、103 饰品（`trinkets`）、特质（`afflictions` / `virtues`）的静态定义。
