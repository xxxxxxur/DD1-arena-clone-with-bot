# 冠军赛 Bot 开发与冲榜任务提示词（Darkest Dungeon: The Butcher's Circus）

## 1. 任务目标
在 **90 分钟限时** 内，基于本选手包使用 **Java (JDK 26)** 设计并实现一个完整的冠军赛 Bot（`MyChampionshipBot.java`），在 **0.6 秒（600ms）单步硬超时** 约束下完成：
1. **BO3 同时选禁 (BP)**：`chooseDraftAction`
2. **4 人阵容站位与配装**：`buildLoadout`
3. **0.6s 实时战斗搜索与决策**：`chooseAction`

目标是在不依赖任何预设阵容、不违规查看或反编译官方陪练的前提下，在 BO3 冠军赛模式中稳定战胜随机陪练（`champ_random`）与弱档陪练（`weak`），并在与中档（`mid`）、强档（`strong`）陪练的对局中争取最高胜率与 ELO，同时保持 **0 超时（`TO=0`）**。

---

## 2. 选手包现状与硬性约束

### 2.1 关键文件位置
- **交卷文件**：`MyChampionshipBot.java`（基于 `TemplateBot.java` 改写，只使用 Java 26 标准库）
- **规则与接口文档**：`README.md`、`RULES.md`、`API_GUIDE.md`
- **英雄、技能与饰品数值参考包**（已移除所有预设阵容）：
  - `reference/heroes_and_skills.md`（18 位英雄基础属性与 126 个技能完整数值）
  - `reference/trinkets.md`（103 件竞技场饰品属性与职业限制）
  - `reference/game_data_reference.json`（可供代码或脚本读取的结构化数据）
- **自建双阵容目录**：`team/`（初始为空；如需用固定阵容测试战斗 AI，须在此目录自行编写两个 `.json` 文件对打）
- **裁判引擎与官方陪练**：`lib/circus-arena.jar`（编译字节码，含 `champ_random`、`weak` / `champ_b_*`、`mid` / `champ_a_*`、`strong` / `champ_s_*`）
- **编译与对战命令**（Windows 用 `.bat`，macOS/Linux 用 `.sh`）：
  - 编译：`.\build.bat`
  - 冒烟与计时检查：`.\match.bat check MyChampionshipBot`
  - 冠军赛 BO3 对战：`.\match.bat champ MyChampionshipBot <opponent> --matches <N> --workers <cores>`
  - 自建双阵容对打：`.\match.bat duel <teamA> <teamB> --matches <N> --workers <cores>`

### 2.2 红线与竞赛约束（必须严格遵守）
1. **禁止反编译**：严禁查看、反编译、反汇编或逆向分析 `lib/circus-arena.jar` 中的官方陪练 Bot 类。
2. **无预设阵容**：选手包不提供任何预设阵容。所有 BP 组合、站位排序、技能与饰品搭配均须基于 `reference/` 数值自行设计；测试纯战斗逻辑时须在 `team/` 下自建两套阵容互相切磋。
3. **0.6 秒硬超时**：`chooseDraftAction` 与 `chooseAction` 均受 600ms 墙上时钟硬超时限制，超时或返回非法动作将被强制降级为随机 `PASS` / 随机选人。建议设置 `540ms` 安全截止线主动收手。
4. **引擎隔离**：绝不可直接修改传入 `chooseAction` 的 `engine`；每次模拟搜索分支前必须调用 `engine.cloneForSearch()`。

---

## 3. 核心架构与策略设计要求

### 3.1 模块一：BO3 同时 BP 策略（`chooseDraftAction`）
不要使用纯随机 BP！需结合 BO3 规则与 `DraftSnapshot` 设计启发式或评估函数：
1. **理解 BO3 无畏自锁（Fearless Self-Lock）**：
   - 第 1 局无自锁；第 2 局己方不可再选第 1 局的 `P1`、`P2` 英雄；第 3 局己方不可再选前两局的 `P1`、`P2` 英雄。
   - **策略启示**：必须具备**多套可切换的核心体系**（例如：标记爆发、流血/DoT 消耗、高压心梗、防反/守护反击、强控/乱位），避免核心英雄被锁或被 Ban 后阵容瘫痪。
2. **分步决策逻辑（`P1 → B1 → P2 → P3`）**：
   - **P1（核心位）**：优先选择泛用性强、独立战力高且能兼容多种体系的强力单卡。
   - **B1（全局禁用，不可禁已选）**：结合 `snapshot.enemyPicks()` 封锁对手 P1 的最佳协同搭档，或禁用当前对己方体系威胁最大的功能核心。
   - **P2（体系成型）**：与己方 P1 形成强协同，并兼顾对敌方 P1 的反制能力。
   - **P3（补全 2 人）**：检查当前阵容的**站位分布（前排 1~2 号位 vs 后排 3~4 号位）**、**输出/治疗/控制/减压/清尸/破潜行/破守护**覆盖率，补齐短板并针对敌方已暴露的 `P1 + P2` 弱点。
3. **合法性保障**：所有返回值必须严格来自 `snapshot.legalHeroes()`，且 `P3` 返回 2 个不重复英雄。

### 3.2 模块二：4 人站位与配装优化（`buildLoadout`）
BP 结束后，根据选出的 4 名英雄动态生成最优 `TeamConfig`：
1. **站位排布（Rank 1 ~ 4）**：根据英雄定位与技能 `launch_ranks`（参考 `reference/heroes_and_skills.md`）分配 1~4 号位，避免出现“全员后排技却被放在 1 号位”或“核心技能无法释放”的死锁。
2. **技能搭配**：围绕己方已成型的阵容体系（标记 / 流血 / 压力 / 控制 / 反击 / 守护救人）挑选最协同的 4 个技能（咒缚者 `abomination` 自动装备全部 7 技能）。
3. **饰品搭配**：根据英雄在队内的职责（主 C 堆精准/暴击/伤害/+致死率；辅助/前排堆抗眩晕/抗位移/闪避/护甲/抗死门/治疗或减压加成）从 `reference/trinkets.md` 挑选 2 件合法且不重复的饰品。
4. **兜底校验**：返回前务必调用 `ArenaEngine.validateTeamConfig(cfg)`，若返回非 `null` 错误信息则立即回退到安全默认配装，确保 100% 合法开战。

### 3.3 模块三：0.6 秒实时战斗搜索（`chooseAction`）
切忌仅靠 1 层贪心规则出招！应在 0.6s 预算内构建**高吞吐的前瞻搜索 + 精准局面估值**：
1. **搜索框架**：
   - 使用 `engine.cloneForSearch()` 进行零事件分配的轻量化推演（`sim.applyAction(act, true)`）。
   - 推荐采用 **迭代加深 Alpha-Beta / Expectimax + 置换表（Transposition Table）+ 启发式动作排序**，在 `540ms` 时钟截止前不断深化搜索并更新最优解（Anytime Search）。
   - 根节点优先展开高价值动作（如：终结死门目标、救援己方死门/残血队友、高概率眩晕敌方核心未行动单位、施加关键标记/守护/反击）。
2. **战斗状态评估函数（Leaf Evaluator）**：
   - **存活与血量**：存活人数差为核心权重，结合有效血量（HP + PROT 减伤 + 闪避期望）与 Regen/DoT 净收益。
   - **死门（Death's Door）博弈**：屠夫马戏团中 **DoT（流血/腐蚀）不会触发致死判定**，只有直接攻击才会触发致死；己方有人处于死门且敌方高致死单位未行动时权重极高（优先治疗/守护）；敌方有人处于死门时优先补刀。
   - **压力与心脏骤停（Heart Attack）**：压力 100 触发美德/折磨，压力 200 触发心脏骤停（直接归零进死门，若已在死门则**无视抗死门直接即死**）。评估需包含压力积累、恐惧（Horror）与 170~200 斩杀线威胁。
   - **行动权与控制**：己方/敌方本回合**尚未行动**的单位价值更高；`Stun` 损失整回合行动权，`Daze` 延后行动顺序；反击（Riposte）、潜行（Stealth）、神盾（Aegis）、标记（Mark）与守护（Guard）关系均应纳入估值。
3. **时间预算控制**：
   - 在搜索节点循环中定期检查 `System.nanoTime() >= deadline`（`540ms`），一旦触发立即中断深层搜索并返回当前已完成深度的最佳合法动作，绝不超时。

---

## 4. 90 分钟开发节奏与验证标准

### 4.1 推荐时间分配（90 分钟）
- **0 ~ 15 min**：阅读 `RULES.md`、`API_GUIDE.md` 与 `reference/`，确定 2~3 套主打 BP 体系与配装模板，跑通 `.\match.bat check MyChampionshipBot`。
- **15 ~ 50 min**：实现完整的 BP 评估、站位配装逻辑与基础战斗估值；完成迭代加深 Alpha-Beta 搜索框架，确保搜索不崩溃、不超时。
- **50 ~ 75 min**：针对性打磨局面估值（死门救援、压力心梗线、Daze/Stun 行动权、标记/守护联动）与动作排序；利用 `team/` 自建两套克制/镜像阵容 `duel` 验证战斗 AI 强弱。
- **75 ~ 90 min**：全梯度 BO3 陪练压测与防超时加固，确保多线程并发下依然 `TO=0`。

### 4.2 必须通过的阶梯验收
1. **编译与规范检查**：`.\match.bat check MyChampionshipBot` 零错误通过，且 `TO=0`。
2. **随机 & 弱档陪练压制**：
   - 对阵 `champ_random`（≥ 5 场 BO3）：胜率目标 **100%**（或 ≥ 90%），`TO=0`。
   - 对阵 `weak` / `champ_b_counter`（≥ 5 场 BO3）：胜率目标 **≥ 60%**，`TO=0`。
3. **中高档陪练挑战**：
   - 对阵 `mid`（`champ_a_counter`）与 `strong`（`champ_s_counter`）（各 ≥ 5 场 BO3，多线程 `--workers 4`）：验证搜索深度稳定、无非法动作、无异常降级（`TO=0`）。
4. **自建双阵容内战验证**：
   - 在 `team/` 下自行构建两套不同流派阵容（如直伤标记 vs 防反消耗），运行 `.\match.bat duel team_a team_b --matches 20 --workers 4`，检查录像 `replays/*.json` 确认无明显逻辑失误（如死门不救、空放无效技能等）。

---

## 5. 完成自检清单
在最终提交 `MyChampionshipBot.java` 前，请确认：
1. `.\build.bat` 编译零警告/零错误；
2. `.\match.bat check MyChampionshipBot` 输出中所有对局 `TO=0`；
3. BP 阶段严格遵守 `legalHeroes()` 与 BO3 无畏自锁规则，`buildLoadout` 通过 `ArenaEngine.validateTeamConfig` 校验；
4. `chooseAction` 绝未直接修改 `engine`（仅操作 `engine.cloneForSearch()`），且在多线程高压测试下耗时稳定在 `540ms` 内。
