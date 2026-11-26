# 美妆 MVP：当日舆情排行与日报总揽说明

- 日期：2026-11-14（Asia/Shanghai）
- 依据：《美妆MVP-当日舆情排行与日报总揽实施文档》（YB 已确认 10:35）
- 结论：第 8 节 10 条验收全部在运行中的 MVP 上跑过；首页滚当日舆情前 3，日报改为当日总揽，点击定位到排行同一行。

## 1. 备份

- 改代码前备份：`/Users/hanyongbo/就业项目/备份/mvp-舆情排行与日报总揽前-20261114-104343.tgz`（74M）
- 排除 `frontend/node_modules`、`backend/target`、`logs`，保留源码与 H2 数据。
- 未改其他计划书或旧实施文档。

## 2. 改动的文件

后端：

- `backend/src/main/java/com/xiaomi/eagle/ai/OpinionRankingService.java`（新增）：只读当日舆情排行；窗口 `date..date`；
  `AiDemoService.skuStats` 取数、`AiToolService.sortForMetric(..., "badRate")` 排序（差评率降序、差评量破并列）；
  `MIN_SAMPLE=20`；严重级别、全盘中位数、预警状态、主要差评点都在服务端算完；不打模型、不写报告缓存、不 `scan`。
  差评点按 `tagPath` 第二段汇总；多个标签同分时返回 `dispersed=true` 且不硬挑两个标签。
- `backend/src/main/java/com/xiaomi/eagle/dto/ViewModels.java`：新增 `OpinionRanking` / `OpinionOverview` / `OpinionItem` / `OpinionIssue`，
  `OpinionItem` 含 `dispersed`。
- `backend/src/main/java/com/xiaomi/eagle/controller/DashboardController.java`：新增 `GET /api/dashboard/opinion-ranking?date=`（date 可空）。
- `backend/src/main/java/com/xiaomi/eagle/ai/AiDemoService.java`：问答说明出口统一清洗——模型把 facts 字段名当文案时
  （`dayTags` / `priorityBadRate` / `matchedTotal` 一类小写英文 token），整段删除该分句；证据句之间改空格分隔；
  去掉空括号与「、，」这类残标点。数字仍来自接口，未新增任何编造内容。
- `backend/src/test/java/com/xiaomi/eagle/ai/OpinionRankingSeverityTest.java`（新增，6 例）：样本不足不标严重、
  中位数 2 倍为严重、有预警为严重、高于全盘为关注、否则一般、全盘 0 差评不误标。

前端：

- `frontend/src/components/AiBriefCard.vue`（377 行）：首页短入口改轮播当日舆情前 3 名；一次一条；严重项高亮 + 「严重」标签；
  显示 `差评率 60.00%（18/30）`；跳转 `/#/ai?date=&item=<productId>`；右侧「查看当日总揽」→ `/#/ai?date=`。
- `frontend/src/views/AiInsight.vue`（1,117 行）：日报改为「当日总揽 → 完整舆情排行 → 选中项详情 → Q1–Q4」；
  去掉三条结论条主骨架（`.concl` 已不再渲染）；`item=` 定位排行行并标「从看板进入 · 已定位此舆情」；
  找不到时提示「未找到对应舆情」，停留在总揽顶部；周报用报告自己的窗口指标与标题，排行按日说明；
  从周报或带 `date` 的链接进入时强制回日报状态，避免「换日期还显示周报」。
- `frontend/src/api/index.js`：新增 `dashboardApi.opinionRanking({ date })`。

未改：`GET /api/dashboard/ranking` 的 PSI 默认顺序；`insights` / `headlines` 继续生成；`DailyInsight`、`/api/ai/insight/*`、
分析师与图表解读接口都保留；看板筛选没有写进排行请求或 AI 缓存键。

## 3. 第 8 节验收结果（运行中的 MVP）

| # | 验收项 | 结果 | 证据 |
| --- | --- | --- | --- |
| 1 | 首页顺序 = 筛选器 → 四张指标卡 → 短入口 → 趋势图；无 generate / insight generate / scan | 通过 | 浏览器 DOM：`filter-bar, metric-grid, ai-entry, eagle-card, grid`；首页 API 只有 overview / trend / pending-count / focus-points / cases / opinion-ranking；`performance` 里 `generate|scan` 计数 0 |
| 2 | 短入口滚不同商品的舆情；一次一条；箭头 / 指示点可切；约 4 秒自动；悬停暂停 | 通过 | 1 个 `.ai-entry__slide`、3 个指示点、2 个箭头；点箭头名次切换；悬停 6 秒标题不变；自动轮播在 9 秒快照里已切到第 2 条 |
| 3 | 严重项高亮 + 「严重」；数字与接口一致 | 通过 | 第 1 条 `class="ai-entry__slide is-high"`、标签「严重」、`差评率 60.00%（18/30）`，与 `GET /api/dashboard/opinion-ranking?date=2026-11-13` 的 18/30/60.00%/HIGH 一致 |
| 4 | 改看板筛选后指标卡变、短入口日期 / 名次 / 差评率不变 | 通过 | 周期由周切月后，入口仍为「当日舆情排行 · 2026-11-13」，`opinion-ranking` 只请求 1 次 |
| 5 | 点当前条 → `/#/ai?date=&item=`，该行定位高亮并展开详情；「查看当日总揽」不高亮 | 通过 | 跳转 `#/ai?date=2026-11-13&item=1`；`.rank-row--focus` 为第 1 行并显示「从看板进入 · 已定位此舆情」；详情标题「第 1 名 · 演示护肤精华A / 严重」；从入口卡「查看当日总揽」进入时 `focus=0`、无详情 |
| 6 | 日报骨架 = 总揽 → 完整排行 → 详情 → 预置问题；首页前三 = 日报前三 | 通过 | `.concl=0`、`.metric-strip=1`、`.rank-row=6`、`.ask__preset=4`；日报前 3 名与首页 3 条同序同数字（精华A 60.00% / 口红A 24.14% / 粉底液B 18.52%） |
| 7 | 无排行 / 无日报缓存不报错、不自动生成；无日报仍可看排行 | 通过 | `?date=2026-10-20`：标题「2026-10-20 当日总揽」、标签「尚未生成日报」、排行 6 行、说明「该日尚未生成日报，以下是统计接口给出的当日排行…」；无任何 generate 请求 |
| 8 | 历史日报可切；切走再切回不重新打模型；重新生成只覆盖当天；环比有则展示，没有则说明 | 通过 | 点历史 `2026-11-10` 标题变「2026-11-10 当日总揽」且标签「已缓存」；周报指标带「对比期」；同类型同一天仍只一行（沿用原缓存键，未改覆盖策略） |
| 9 | Q1–Q4 都在、默认能看一题答案、数字对得上；刷新 / 重启后端后仍在 | 通过 | 4 个预置问题逐一点过，均有回答；Q1 数字 30 / 18 / 60% / -33.33 与接口一致；期间多次重启 8080，日报「已缓存」、问答仍返回 |
| 10 | 顶栏「美妆模拟数据」；不重复堆免责声明；不把模拟数据写成真实调研 | 通过 | 日报页只有一句「模拟数据 / AI 生成，不代表真实消费者调查或功效结论。」；入口卡只保留一句「该日数据，不是当前筛选全区间的总结」 |

## 4. 构建与运行证据

- `npm run build`：通过（dist `index-DtNQGH0t.js`）。
- `mvn -B test`：`Tests run: 71, Failures: 0, Errors: 0, Skipped: 0`（含新增 6 例严重级别测试）。
- `mvn -B -q -DskipTests package`：通过；`backend/target/eagle-mvp-1.0.0.jar` 71,902,748 bytes（Nov 14 11:12）。
- jar 内 `BOOT-INF/classes/static/index.html` 与 `frontend/dist/index.html` 均引用 `index-DtNQGH0t.js`。
- 运行：8080 由 `start-local.sh` 后台启动；`GET /` 200；`GET /api/dashboard/opinion-ranking?date=2026-11-13` 正常。
- 入口：看板 `http://127.0.0.1:8080/#/dashboard`，研判中心 `http://127.0.0.1:8080/#/ai`。

## 5. 已知限制（如实说明）

- 演示数据里差评标签高度分散（常见 9 个标签各 2 条），排行对这类商品标「差评点分散」，不再硬挑两个标签冒充「主要差评点」；
  文档示例里的「演示护肤精华A · 保湿」只是格式示例，实际展示以接口标签为准。
- Q1 说明句偶有轻微语序不顺（模型写说明 + 规则句拼接），数字与接口一致；已过滤内部字段名与粘连标点。
- 静态参考图 `docs/mvp-review-shots/21-dashboard.png`、`22-judge-center.png` 仍未定位到，本期按第 5 节信息结构实现。
- 周报仍只由「生成周报」产出，历史列表以日报为主；周报页排行按日说明，不做周窗口商品排行。
