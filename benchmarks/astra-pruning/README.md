# Astra 候选动作淘汰实验

每次决策 5000 步。对手使用本轮开始时的 Astra，源码 SHA-256 为 `eda27b82ec7cd715c43af1e76e8e6403f36d14ff8324c8b48afb54c1a5d070ac`。两边的估值、战斗引擎、阵容和步数预算相同。每个“阵容组合 × 种子”各打两局，交换 bot 座位，保留两侧阵容。下面将每一次模拟行动计作一步。

## 败局中哪一层丢掉了候选

从上一轮 5000 步记录中，每个阵容组合取首场败局，共 14 局，对手为旧版 Astra（157e50e）。重放时，从己方第一次有多种选择的决策开始，每七次这样的决策抽一次，共 60 个局面。在相同局面上，以 30000 步重搜，把前三次筛选保留的动作数从 10、5、3 增至 24、12、6。这个搜索提供比较对象，最终胜负仍需实战验证。

| 5000 步搜索如何处理复盘选招 | 局面数 |
| --- | ---: |
| 两种搜索最终选择相同动作 | 43 |
| 在看到 1 步后淘汰 | 2 |
| 在看到 3 步后淘汰 | 7 |
| 在看到 7 步后淘汰 | 4 |
| 进入最终比较，但选择了其他动作 | 4 |

铁壁阵容 seed 48120 的第 4 回合，原搜索选择怒吼（`bellow`）。守护队友（`defender`）在 1 步后排第 4，3 步后排第 6，因此错过后续搜索。强制改走守护，随后恢复双方原有策略，可以翻转这个种子的胜负。在原随机流和另外四条成对随机流中，怒吼赢 2 局，守护赢 3 局。另两个被检查的局面中，改走复盘选招分别得到 3 胜对 2 胜、0 胜对 1 胜。样本只覆盖这三个具体局面。

[60 个局面的动作与排名](positions.csv)中，`small` 是 5000 步选招，`wide` 是宽搜索选招，`rank1/3/7/14` 是宽搜索选招在原搜索各阶段的排名，0 表示此前已出局。[续局记录](continuations.csv)中，编号 0 沿用原对局随机流，1–4 将双方分支的引擎随机流重置为相同的测试种子（9300001–9300004）。

## 同预算筛选赛

五种策略各打 80 局，共用种子 103100–103104 和八种阵容组合。表内胜负均从实验版本角度统计。

| 版本 | 筛选方式 | 胜–负 |
| --- | --- | ---: |
| reserve | 首轮为战术先验前三中落选的最高位动作保留一个名额 | 40–40 |
| reply | 所有动作先推演 2 步再筛选，首阶段占总预算的 18% | 32–48 |
| confidence | 用同步样本估计落选动作与晋级边界的分差波动，结合战术先验，至多额外晋级一个动作 | 35–45 |
| wider | 仅把 3 步后的保留数从 5 增至 8 | 41–39 |
| scout | 前两次筛选让两名接近边界的动作及一名高先验动作继续，下一阶段完成四次配对比较后恢复原宽度 | 34–46 |

## 留出对照与决定

筛选赛第一名 `wider` 在新种子 124910–124921 上对同一基线取得 **117 胜 123 负（48.8%）**。十种阵容组合各打 24 局。120 对交换座位的对局中，实验版双胜 25 对、各胜一局 67 对、双败 28 对。第二轮放宽筛选能保住部分好招，但占用了后续推演的预算。这组结果支持继续使用原先的 10、5、3 个晋级名额。

[640 局逐局结果](matches.csv)包含五组筛选赛和一组独立复测，`candidate_seat` 等于 `winner` 表示实验版本获胜。

### 复测胜出的筛选方案

在项目根目录、使用上面 SHA-256 对应的 Astra 源码执行。实验类和基线类都编译到临时目录，使用同一份引擎和权重。

```sh
./build.sh
trial_dir=$(mktemp -d)
src=java/src/com/circus/bot/AstraBot.java
sed 's/AstraBot/AstraBefore/g' "$src" > "$trial_dir/AstraBefore.java"
sed 's/new Stage(3, 5, .35, false)/new Stage(3, 8, .35, false)/' "$src" > "$trial_dir/AstraBot.java"
javac -cp java/out -d "$trial_dir" "$trial_dir/AstraBefore.java" "$trial_dir/AstraBot.java"
java -Xmx768m -cp "$trial_dir:java/out:java/out-test" com.circus.bot.AstraMirrorBenchmark \
  5000 124910 12 6 \
  direct_kill,beginner_dot,iron_wall,stun_kill,occult_markings,heylow,bleed_blight_torture,aggressive_mark/iron_hound,classic_bleed/double_shooter,the_wall/sheps_stress_1 \
  com.circus.bot.AstraBefore
```

## 濒死救援应手实验

对手为本页开头 SHA-256 对应的当前 Astra，每次决策同为 5000 步。实验版只在推演根动作后的局面检查救援。触发条件是行动方有一名处于死门、没有守护、潜行或格挡的英雄，对方尚可行动的英雄有能打到该位置的伤害技能，行动方同时有合法的治疗或守护动作。

原搜索最多比较三个应手，每个应手用四组随机结果推演一步。触发时，实验版保留战术排序前两名，必要时替换第三名，让救援和其他行动都进入比较。每个候选使用两组配对随机结果，先执行应手，再按实际行动方的战术排序推演下一招。比较时，当前局面估值占 25%，下一招后的估值占 75%，沿用原有的战术先验。两种搜索每次比较都最多执行 12 个模拟动作。

另取种子 162011，在四场当前 Astra 自对局中逐个比较两个版本的选择，每一步沿基线招法继续。共检查 325 个决策，108 个决策的推演触发救援分支，最终有 13 个决策改变出招。其余 217 个决策的选择全部一致。触发局面重复搜索获得相同动作，各决策均通过合法性与步数上限检查。例如，直伤队第 24 手从抵近射击改为治疗，第 33 手则从治疗改为突进攻击。

复盘前文铁壁阵容的第 31 手，两版都选择怒吼，救援分支触发 0 次。当时守护的目标仍有 24 HP，对方四人均已行动。那个局面涉及下一回合开始前的预防性守护，本次条件覆盖的是已经出现死门的紧急救援。

首轮八种阵容组合、种子 141300–141304，实验版 37 胜 43 负。换十种阵容组合、种子 153601–153612，实验版 126 胜 114 负（52.5%）。后者 120 对换座中，实验版双胜 16 对、各胜一局 94 对、双败 10 对。两批模拟分别触发 16,640 和 52,650 次救援比较。

固定算法后再换种子 178901–178916，在留出复测的十种阵容组合上加上 beginner_stress 和 shuffle_kill，共 384 局。结果为 **193 胜 191 负（50.3%）**，192 对换座中双胜 27 对、各胜一局 139 对、双败 26 对。这次复验只多出一对双胜，前次观测到的幅度未能重复，默认 Astra 继续使用原有应手搜索。[704 局逐局记录](rescue-matches.csv)按批次标为 screen、holdout 和 confirm，astra_seat 等于 winner 表示实验版获胜。

在 384 局复验结束后，用直伤队种子 162011 的六个局面测量单次 5000 步决策耗时。固定 512 MiB 堆，两个版本交替先运行，每个局面预热 10 轮、测量 20 轮。表中为中位数，单位为毫秒。

| 行动序号（从 0 计） | 触发救援比较 | 当前 Astra | 实验版 |
| ---: | --- | ---: | ---: |
| 0 | 否 | 42.93 | 42.67 |
| 2 | 否 | 37.56 | 36.77 |
| 24 | 是 | 41.35 | 43.01 |
| 33 | 是 | 36.88 | 40.25 |
| 48 | 是 | 30.48 | 30.15 |
| 52 | 是 | 33.48 | 34.67 |

实验实现见 [rescue.patch](rescue.patch)。可将补丁应用到临时副本，再从项目根目录运行复测。

```sh
trial_dir=$(mktemp -d)
src=java/src/com/circus/bot/AstraBot.java
sed 's/AstraBot/AstraBefore/g' "$src" > "$trial_dir/AstraBefore.java"
patch -s -o "$trial_dir/AstraBot.java" "$src" < benchmarks/astra-pruning/rescue.patch
javac -cp java/out -d "$trial_dir" "$trial_dir/AstraBefore.java" "$trial_dir/AstraBot.java"
java -Dastra.rescueStats=true -Xmx768m -cp "$trial_dir:java/out:java/out-test" \
  com.circus.bot.AstraMirrorBenchmark 5000 153601 12 6 \
  direct_kill,beginner_dot,iron_wall,stun_kill,occult_markings,heylow,bleed_blight_torture,aggressive_mark/iron_hound,classic_bleed/double_shooter,the_wall/sheps_stress_1 \
  com.circus.bot.AstraBefore
```
