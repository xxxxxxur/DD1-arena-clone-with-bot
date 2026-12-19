# 自建阵容目录 (`team/`)

本选手包**不提供任何预设阵容**。如果你希望绕过 BP 阶段、直接用固定 4 人阵容测试战斗 AI 或探索不同流派强度（`duel` 模式），可以在本目录下自行编写多个 `.json` 文件（例如 `team_a.json`、`team_b.json` 等），然后运行：

```powershell
.\match.bat duel team_a team_b --matches 20 --workers 4
```

## JSON 格式模板

> 英雄 ID、技能 ID 与饰品 ID 请查阅 `reference/heroes_and_skills.md` 与 `reference/trinkets.md`。
> `heroes` 数组按顺序对应 **1 号位（最前排）→ 4 号位（最后排）**，4 名英雄职业不可重复；普通英雄配 4 个技能（咒缚者 `abomination` 配全部 7 个技能），每名英雄最多带 2 件合法饰品且不可重复。

```json
{
  "id": "team_a",
  "name": "我的阵容 A",
  "bot_class": "MyChampionshipBot",
  "bot_options": { "time_budget": 0.25 },
  "team": {
    "name": "Team A",
    "heroes": [
      { "hero_id": "<hero_id_1>", "skills": ["<s1>", "<s2>", "<s3>", "<s4>"], "trinkets": ["<t1>", "<t2>"], "variant": "A", "name": "" },
      { "hero_id": "<hero_id_2>", "skills": ["<s1>", "<s2>", "<s3>", "<s4>"], "trinkets": ["<t1>", "<t2>"], "variant": "B", "name": "" },
      { "hero_id": "<hero_id_3>", "skills": ["<s1>", "<s2>", "<s3>", "<s4>"], "trinkets": ["<t1>", "<t2>"], "variant": "C", "name": "" },
      { "hero_id": "<hero_id_4>", "skills": ["<s1>", "<s2>", "<s3>", "<s4>"], "trinkets": ["<t1>", "<t2>"], "variant": "D", "name": "" }
    ]
  }
}
```
