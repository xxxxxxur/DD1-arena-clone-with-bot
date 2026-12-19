# 《暗黑地牢：屠夫马戏团》AI 冠军赛 · 参赛提示词

## 1. 比赛任务

你正在参加一场限时 **90 分钟** 的 AI 编程挑战赛。  
你的任务是在本目录中用 **Java (JDK 26)** 编写一个冠军赛 Bot，最终提交 **`MyChampionshipBot.java`**。比赛结束后，所有选手的 `MyChampionshipBot` 将被收集到同一竞技场中互相循环对打，按胜率与 ELO 决出冠军。

你需要独立完成整个冠军赛 Bot 的策略与算法设计（**架构与算法完全自由发挥**）：
1. **BO3 同时选禁（BP）**：在 `chooseDraftAction` 中决定每小局的 Pick 与 Ban（含 BO3 无畏自锁规则）。
2. **4 人阵容站位与配装**：在 `buildLoadout` 中为选出的 4 名英雄安排 1~4 号位、技能与饰品。
3. **0.25 秒实时战斗决策**：在 `chooseAction` 中，于 **0.25 秒（250ms）单步硬超时** 内返回合法动作。

---

## 2. 比赛环境与可用资源

- **交卷文件**：`MyChampionshipBot.java`（可从 `TemplateBot.java` 起步，仅使用 Java 26 标准库，不可引入外部第三方 jar）。
- **规则与接口文档**：
  - [README.md](README.md)：命令速查与目录说明
  - [RULES.md](RULES.md)：BO3 BP 流程、无畏自锁、配装校验、角斗场战斗机制与超时惩罚规则
  - [API_GUIDE.md](API_GUIDE.md)：`ChampionshipBot`、`DraftSnapshot`、`TeamConfig`、`Observation`、`Action`、`ArenaEngine` 接口说明
- **数值参考包（无预设阵容）**：
  - `reference/heroes_and_skills.md`：全部 18 位英雄基础属性与 126 个技能数值
  - `reference/trinkets.md`：全部 103 件竞技场饰品数值与职业限制
  - `reference/game_data_reference.json`：结构化英雄/技能/饰品/特质数据（不含预设阵容）
- **裁判与官方陪练**：`lib/circus-arena.jar`（编译字节码）。

---

## 3. 规则与红线

1. **限时 90 分钟，单步 0.25 秒硬超时**：
   - `chooseDraftAction` 与 `chooseAction` 均受 **250ms** 墙上时钟硬超时限制。
   - 超时、抛异常或返回非法动作会被裁判强制降级（战斗中随机英雄 `PASS`，BP 中随机合法选人），并记入 `TO`（超时次数）。请务必做好时间控制（建议在 `210ms` 左右主动收手），确保在最终提交时 `TO=0`。
2. **不提供任何预设阵容，也不提供官方 BP 陪练**：
   - 本选手包没有任何官方或默认阵容配置，官方陪练均为**非冠军赛战斗 AI**（无 BP、无自带阵容）。
   - 你必须自己阅读 `reference/` 中的英雄、技能与饰品数值，在 `team/` 下**自行构建并实验多套不同体系的 `.json` 阵容**（格式见 `team/README.md`），通过互打与挑战官方陪练充分摸索各流派强度、克制关系，以及在 BO3 英雄被 Ban / 无畏自锁时的备选体系与 BP 策略。
3. **禁止查看或反编译官方陪练**：
   - 严禁反编译、反汇编、逆向或试图读取 `lib/circus-arena.jar` 中官方陪练 Bot 的实现代码。
4. **禁止破坏引擎隔离**：
   - `chooseAction` 中绝不可直接修改传入的 `engine`；如需推演模拟，必须先调用 `engine.cloneForSearch()`。
   - 最终提交以 `MyChampionshipBot.java` 为准（如需拆分辅助类，也请确保能通过 `.\build.bat` 编译且最终能独立参赛，推荐将逻辑收敛在 `MyChampionshipBot.java` 或同包内）。

---

## 4. 本地编译、自测与陪练对战

你可以随时在当前目录运行以下命令自由测试与迭代（macOS/Linux 使用对应的 `.sh` 脚本）：

```powershell
# 编译 MyChampionshipBot.java
.\build.bat

# 1. 冠军赛接口与超时检查（必跑：与纯随机 champ_random 打 1 场 BO3）
.\match.bat check MyChampionshipBot

# 2. 查看全部官方非冠军赛陪练（random / weak / mid / strong）
.\match.bat list

# 3. 自行构建多套阵容在 team/ 下互打，或挑战官方 3 档 + 随机战斗陪练（0.25s 预算）
.\match.bat duel team_a team_b --matches 20 --workers 4 --replays 2
.\match.bat duel team_a@MyChampionshipBot team_b@random --matches 20 --workers 4
.\match.bat duel team_a@MyChampionshipBot team_b@weak --matches 20 --workers 4
.\match.bat duel team_a@MyChampionshipBot team_b@mid --matches 20 --workers 4
.\match.bat duel team_a@MyChampionshipBot team_b@strong --matches 20 --workers 4

# 4. 冠军赛 BO3 自博弈 / 多版本互打（验证 BP + 配装 + 战斗完整流程）
.\match.bat champ MyChampionshipBot MyChampionshipBot --matches 5 --workers 4
```

> 可通过 `replays/*.json` 与 `tournaments/*.json` 分析每局细节、致死/心梗击杀与超时情况。

---

## 5. 交卷前自检

在 90 分钟结束前，请充分利用时间持续迭代，切忌仅凭单套阵容镜像胜率过早停止，并确保：
1. `.\build.bat` 编译无错误；
2. `.\match.bat check MyChampionshipBot` 顺利通过且 `TO=0`；
3. 已验证多套不同阵容与 BO3 第 2、3 局（核心被 Ban / 无畏自锁后）的 BP、配装与战斗表现，准备好与其他选手的 `MyChampionshipBot` 进行正式循环赛对抗。
