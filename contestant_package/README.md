# 暗黑地牢：屠夫马戏团 · 冠军赛 Bot 选手包

> **比赛限时**：**90 分钟** · **语言**：**Java (JDK 26)** · **单步预算**：**0.6 秒（600ms 硬超时）**

## 1. 这是什么比赛

你要编写一个 **Java 冠军赛 Bot**，在《暗黑地牢：屠夫马戏团》(Butcher's Circus) 的 **BO3 冠军赛模式** 中自动完成三件事：

1. **BO3 同时选禁 (BP)**：在每小局的 `P1 → B1 → P2 → P3` 四步中决定选人与禁用英雄（含 BO3 无畏自锁规则）。
2. **4 人阵容配装与站位 (`buildLoadout`)**：将选出的 4 名英雄排定 1~4 号位，并为其配置合法技能与饰品。
3. **0.6 秒实时战斗决策 (`chooseAction`)**：在每步 **0.6 秒（600ms）** 硬超时内，从合法动作中选择最优技能/换位/跳过。

**注意**：本选手包**不提供任何预设阵容，也不提供官方冠军赛 BP 陪练**。你需要自己研究英雄技能与饰品数值，通过实验找出合理的阵容与 BP 体系；官方提供的 3 档 + 随机陪练均为**非冠军赛战斗 Bot**，供你在自建双阵容上验证战斗 AI 与阵容强度。

规则全文见 [RULES.md](RULES.md)，Java 接口文档见 [API_GUIDE.md](API_GUIDE.md)，全部 18 位英雄、126 个技能与 103 件饰品的数值见 `reference/` 目录。

---

## 2. 你要交什么

交卷文件是本目录的 **`MyChampionshipBot.java`**（从 `TemplateBot.java` 复制改写，可自由使用 Java 26 标准库，不可依赖第三方 jar）。

Bot 必须实现 `com.circus.championship.ChampionshipBot` 接口（推荐继承 `com.circus.bot.AbstractBot`），并提供 `public MyChampionshipBot(BotContext ctx)` 构造方法：

```java
public class MyChampionshipBot extends AbstractBot implements ChampionshipBot {
    public MyChampionshipBot(BotContext ctx) { super(ctx); }

    @Override
    public List<String> chooseDraftAction(DraftSnapshot snapshot, int seat, long seed) { ... }

    @Override
    public TeamConfig buildLoadout(List<String> pickedHeroes, DraftSnapshot snapshot, int seat, long seed) { ... }

    @Override
    public Action chooseAction(Observation obs, ArenaEngine engine) { ... }
}
```

- **绝对禁止直接修改传入的 `engine`**：如需前瞻推演或搜索，请先调用 `engine.cloneForSearch()`。
- **0.6 秒硬超时**：`chooseDraftAction` 与 `chooseAction` 均受 600ms 墙上时钟硬超时限制。建议在 540ms 时主动收手返回当前最优解，留出约 60ms 线程与校验余量。超时或返回非法动作将触发惩罚降级（随机英雄跳过回合 / 随机合法选人）。

---

## 3. 怎么编译和本地对战

需要 **JDK 26**（`javac` 与 `java` 在 `PATH` 中）。所有命令在本目录执行：

```powershell
# 1. 编译你的 Bot（自动检查语法与接口）
.\build.bat                    # macOS/Linux: ./build.sh

# 2. 查看可用陪练列表
.\match.bat list               # macOS/Linux: ./match.sh list

# 3. 冠军赛接口与超时检查（必跑！与纯随机 champ_random 打 1 局 BO3）
.\match.bat check MyChampionshipBot

# 4. 自己造两个阵容（在 team/ 下新建 team_a.json 和 team_b.json），与官方非冠军赛陪练或自己互打（0.6s 预算）
.\match.bat duel team_a team_b --matches 20 --workers 4
.\match.bat duel team_a@MyChampionshipBot team_b@random --matches 20 --workers 4
.\match.bat duel team_a@MyChampionshipBot team_b@weak --matches 20 --workers 4
.\match.bat duel team_a@MyChampionshipBot team_b@mid --matches 20 --workers 4
.\match.bat duel team_a@MyChampionshipBot team_b@strong --matches 20 --workers 4

# 5. 冠军赛 BO3 自博弈 / 多版本互打（验证完整 BP + 配装 + 战斗）
.\match.bat champ MyChampionshipBot MyChampionshipBot --matches 5 --workers 4
```

### 官方陪练档位说明（非冠军赛战斗 Bot，无 BP、无预设阵容）

| 陪练后缀 | 底层 Bot | 档位 | 特点说明 |
|---|---|---|---|
| `@random` | `RandomBot` | 随机 | 随机合法出招，用于冒烟验证 |
| `@weak`（或 `@search`） | `CircusSearchBot` | 弱档 | 经典 Alpha-Beta 搜索（0.6s） |
| `@mid`（或 `@adaptive_stochastic`） | `AdaptiveStochasticBot` | 中档 | 自适应随机博弈搜索（0.6s） |
| `@strong`（或 `@Astra_bot`） | `AstraBot` | 强档 | 同场景采样与多回合推演（0.6s） |

> **公平竞赛声明**：严禁查看、反编译、反汇编或逆向分析 `lib/circus-arena.jar` 中官方陪练 Bot 的实现代码。违规者取消比赛成绩。

---

## 4. 包里的文件

| 文件 / 目录 | 说明 |
|---|---|
| `README.md` | 本文件（比赛概述与快速上手） |
| `CHAMPIONSHIP_BOT_PROMPT.md` | AI 参赛者提示词 |
| `RULES.md` | 完整比赛规则：BO3 BP、无畏自锁、配装校验、战斗机制与 0.6s 计时规则 |
| `API_GUIDE.md` | Java 核心接口文档（`ChampionshipBot`、`ArenaEngine`、`Observation`、`Action` 等） |
| `TemplateBot.java` | 最简合法冠军赛 Bot 模板 |
| `MyChampionshipBot.java` | **交卷文件**（从此文件改起） |
| `reference/` | **角色、技能与饰品数值参考包**（`heroes_and_skills.md`、`trinkets.md`、`game_data_reference.json`） |
| `team/` | 空目录（无预设阵容），可自行放入两个 `.json` 用 `duel` 对打或挑战官方陪练 |
| `lib/circus-arena.jar` | 裁判引擎与官方非冠军赛陪练（仅编译字节码） |
| `bot/` | 官方中档神经陪练所需的模型权重文件（`.bin`） |
| `java/resources/game_data.json` | 引擎静态规则数据（已移除预设阵容） |
| `build.bat` / `build.ps1` / `build.sh` | 编译脚本 |
| `match.bat` / `match.ps1` / `match.sh` | 本地测试与陪练对战脚本 |

运行后会在 `replays/` 生成对局录像 JSON，在 `tournaments/` 生成锦标赛统计报告 JSON。
