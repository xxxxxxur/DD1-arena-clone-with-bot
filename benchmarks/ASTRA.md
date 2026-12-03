# Astra 搜索对照

基线是提交 `157e50e` 中的 Astra。新旧 bot 使用同一套战斗规则、阵容、线性模型权重和单步预算。每个阵容组合、每个种子各打两局，第二局交换 bot 的座位，两侧阵容保持原位。回合上限为 40。固定步数模式下，每个实际执行的模拟动作都计入预算，包括试探对方应手的动作。

## 胜率

下表只计入选定策略在留出种子上的对局。逐局记录含阵容、种子、座位和回合数，见 [astra-matches.csv](astra-matches.csv)。

| 每步预算 | 对手 | 新版胜负 | 新版胜率 |
| --- | --- | ---: | ---: |
| 500 步 | 旧 Astra | 70–58 | 54.7% |
| 5000 步 | 旧 Astra | 128–112 | 53.3% |
| 250 毫秒 | 旧 Astra | 47–33 | 58.8% |
| 1200 步 | Adaptive Stochastic | 41–7 | 85.4% |

旧 Astra 在同一批 48 局对 Adaptive Stochastic 的对照中取得 34 胜 14 负（70.8%）。新版把其中 10 场失利改为获胜，另有 3 场原先获胜的对局改为失利。测试覆盖镜像阵容和异阵容交锋，胜率随对手和阵容变化。5000 步组按阵容分层、以同一种子的两局为单位进行 10,000 次 bootstrap，胜率的近似 95% 区间为 47.5%–59.2%。

另外尝试用 10,500 局重新拟合线性权重。留出局面的 log-loss 从 0.3975 降至 0.3956，但该候选在 5000 步实战筛选中仅取得 26 胜 34 负，交付版沿用原权重。

## 搜索耗时

在本机 JDK 25.0.2、512 MiB 固定堆上，用 `direct_kill` 对 `beginner_stress` 的 seed 101 开局重复测试。两版轮换执行，各自预热 12 次，再测 30 次。

| 250 毫秒预算 | 平均节点数 | 平均决策耗时 | P95 耗时 | 搜索深度 |
| --- | ---: | ---: | ---: | ---: |
| 旧 Astra | 4960 | 56.50 ms | 62.90 ms | 14 步 |
| 新 Astra | 21800 | 247.01 ms | 247.03 ms | 28 步 |

每次决策的节点数约为原来的 4.4 倍，主要来自利用旧版提前结束后剩余的时间。另取 78 个局面交替测量克隆并执行一个合法动作的成本，每轮 60,000 次，预热 4 轮，取后 9 轮的中位数。常规接口为 2013 ns，新接口为 1725 ns，耗时下降 14.3%。60 局、5527 次行动的回归验证通过，常规执行和快速执行的局面及 RNG 一致。

## 实现

- 有效节点预算少于 800 时，依次推演 1、2、4、8 步，把更多样本留给前两次行动。默认 5000 步时，依次推演 1、3、7、14 步。在后两阶段，先用四组独立于后续推演的随机结果比较最多三个应手。
- 每一轮用相同随机场景比较所有候选，整轮完成才更新选择。跨搜索深度合并第一步的估值样本，单独估计后续行动带来的收益。相同根动作产生相同随机结果时，复用估值和已选应手。
- 限时模式先完成基础搜索，再用剩余时间对入围动作做最多 28 步的配对复核。复核同时考虑平均收益差和波动，避免单个幸运样本推翻已有选择。
- `stepLegalForSearch` 供搜索克隆执行该局面已经生成的合法动作，省去重复枚举可行动英雄和目标组。它与常规 `step` 共用行动结算、回合开始效果和随机判定。正式对局继续调用带完整校验的 `step`。

## 复测

从项目根目录运行。下面的命令在临时目录编译旧 Astra，可与当前版在同一个 JVM 里对战。

```sh
./build.sh
baseline_dir=$(mktemp -d)
git show 157e50e:java/src/com/circus/bot/AstraBot.java \
  | sed 's/AstraBot/AstraBaselineBot/g; s/AstraWeights/AstraBaselineWeights/g' \
  > "$baseline_dir/AstraBaselineBot.java"
git show 157e50e:java/src/com/circus/bot/AstraWeights.java \
  | sed 's/AstraWeights/AstraBaselineWeights/g' > "$baseline_dir/AstraBaselineWeights.java"
javac -cp java/out -d "$baseline_dir" "$baseline_dir"/*.java
astra_cp="java/out:java/out-test:$baseline_dir"
old_astra=com.circus.bot.AstraBaselineBot
bench=com.circus.bot.AstraMirrorBenchmark

java -Xmx512m -cp "$astra_cp" "$bench" 500 73201 8 4 \
  direct_kill,stun_kill,beginner_dot,occult_markings,heylow,goliath_comp,the_wall/sheps_stress_1,aggressive_mark/iron_hound "$old_astra"
java -Xmx512m -cp "$astra_cp" "$bench" 5000 48120 5 4 \
  direct_kill,stun_kill,iron_wall,beginner_stress,bleed_blight_torture,heylow,occult_markings/aggressive_mark,classic_bleed/iron_hound "$old_astra"
java -Xmx512m -cp "$astra_cp" "$bench" 0 89617 2 2 \
  direct_kill,stun_kill,iron_wall,beginner_stress,shuffle_kill/double_shooter,classic_bleed/iron_hound,occult_markings,heylow "$old_astra" .25

java -ea -cp "$astra_cp" com.circus.bot.AstraSearchTest
java -ea -cp "$astra_cp" com.circus.TournamentPerformanceTest
```

对战输出为 CSV，`astra_seat` 等于 `winner` 表示新版获胜。限时对局受 JVM 预热、调度和机器负载影响。

后续的[候选动作淘汰实验](astra-pruning/README.md)复盘了 14 场败局，并记录了 640 场相同步数预算下的对照。
