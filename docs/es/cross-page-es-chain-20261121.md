# 鹰眼 MVP 跨页面与 ES 调用链优化交付（2026-11-21）

对应文档：《鹰眼 MVP 跨页面与 ES 调用链优化实施文档》。
目标：同一批评论在导入、搜索、看板、AI 问答、日报和预警中使用**可核对**的数据范围。
保留原有 AI 分析师 SSE 入口与日报 V2 后台任务；真实采集、Hive、Spark、模型打标与生产分发不在本轮。

---

## ① 导入 → 搜索 → 跨页面筛选

**改了什么**

| 位置 | 改动 |
|---|---|
| `search/es/ReviewDocument` + `review-index-mapping.json` | 新增 `batchNo` keyword 精确匹配字段；`toSource()` 真正写入（只加字段不写 `_source`，过滤永远命中 0） |
| `search/es/ReviewDocumentMapper` | 评论 → 文档带 `batchNo` |
| `search/sync/ReviewSyncService#rebuild` | 重建索引游标从「发布时间」改为「主键」 |
| `service/CommentService#spec`、`service/CommentQueryBuilder#where` | 关系库侧按「导入批次归属」圈定数据集；无批次的种子评论归演示数据集 |
| `views/Search.vue` | 顶部范围条（数据集 / 批次 / 日期）+ 批次可关闭标签 + 请求标识；链接里的 `datasetKey` 直接显示为实际数据集 |
| `views/ReviewImports.vue` | 「查评论」跳转带 `batchNo` + `datasetKey` + 起止日 |
| `api/index.js#exportUrl` | 导出带 `datasetKey` / `batchNo`，与列表同一范围 |
| `views/Dashboard.vue`、`views/Analysis.vue` | 带批次进来时提示「不支持按批次，已扩大到该数据集和选定日期」 |

**为什么先补字段再开过滤**：原索引没有批次字段，直接加过滤条件会静默返回 0 条。顺序是
加字段 → 改映射 → 重建索引（`POST /api/ai/review-sync/rebuild?start=&end=`）→ 回填完成才允许 `batchNo` 过滤。

**重建游标修复**：原实现用 `publishTime` 当游标，批量导入里同一秒的多条评论被整批跳过。
实测重建只写进 4,438 条（源表 5,400+），日报数字因此偏小。改为按 `id` 游标后重建
`indexed=5480`，ES `_count` 与源表一致。

**验收（两个数据集同名商品、同一天、两个批次）**

| 数据集 | 批次 | 评论 | 差评 | 差评率 |
|---|---|---|---|---|
| `ds:美妆:demo`（种子） | 无批次（种子） | 180 | 40 | 22.22% |
| `ds:美妆:user` | `IMP-20261121180230-b7b573` | 40 | 8 | 20.0% |
| `ds:其他:user` | `IMP-20261121180230-86f2f2` | 40 | 32 | 80.0% |

商品名三者都是「演示护肤精华A」，业务日同为 2026-11-13。

- 搜索 `datasetKey=ds:美妆:user&batchNo=IMP-…b7b573` → 40 条；换成别的批次 → 0 条。
- 翻页：`page=2` 20 条，仍是该批次（`PRA2-…`），总命中仍 40。
- 导出：同参数 CSV 40 行；错误批次 0 行。
- 跨数据集：`ds:美妆:user` 搜 `PROB2` → 0；`ds:其他:user` 搜 `PROB2` → 40。
- 从别的页面跳搜索（只带 `datasetKey`+日期）：批次标签回到「不限（数据集 + 日期）」，命中从 40 变 180。
- 页面范围条实测：`数据集：ds:美妆:user | 批次：IMP-…b7b573 | 2026-11-13 ~ 2026-11-13`。

---

## ② 问答、日报、预警同一取数范围

**改了什么**

- `ai/AiDemoModels.AskContext` 增 `datasetKey`；`MigratedRoutePlanBuilder.build(..., pageDatasetKey)` 写进 `QueryScope`/查询条件。
- `MigratedAgentToolbox` 构造 `MetricQuery` 时带 `scope.datasetKey()`，统计、趋势、标签、评论详情同一数据集。
- `MigratedChatGateway` 的 `rangeLabel` 改用**本次 scope 的数据集**（原来读全局默认值，页面显示 `ds:美妆:demo`，与实际查询不一致）。
- `ReportMetricService.query(start,end,sku,datasetKey)`、`trendRows(window,datasetKey)`：本期/对比期/趋势/标签/证据同数据集。
- `ReportModels.ReportScope.datasetKey()` 进入日报就绪、正文查询与快照 `payload.detail`。
- `AlertService` 扫描用 `DatasetScope.configured()` 并把 `datasetKey` 写进触发记录快照；`WarningTrialService.TrialRequest.datasetKey`，试算与详情都以记录附带范围为准。
- **关系库兜底也按数据集**：`CommentService#spec` 与 `CommentQueryBuilder#where` 增加批次归属过滤。

**验收**

- SSE 问答（`requestId=esOncde033da`，问题「演示护肤精华A 2026-11-13 的差评率是多少？」，上下文 `datasetKey=ds:其他:user`）：
  回答「共 40 条，其中差评 32 条，差评率 80.0%」，`rangeLabel=2026-11-13~2026-11-13 · ds:其他:user`，
  工具审计 `dataSource=ES`。
- 同一问题在 `ds:美妆:user` 下得到 40 / 8 / 20.0%：**两条内容条数相同、差评数不同**，不是靠总数一致通过。
- 关闭 `EAGLE_ES_READ_AI`、其余不变时：问答回落 `dataSource=RDB`，仍是 40 / 32 / 80.0%（修复前是 110 / 58 —— 关系库侧没按数据集过滤，把三个数据集混在一起了）。
- 同时刻日报预检仍走 ES（`READ_AI=false` 不影响 REPORT），提示 `上游数据水位只到 2026-11-13，2026-11-14~2026-11-15（2 天）尚未到达`。
- 预警试算 `POST /api/warnings/trial {"datasetKey":"ds:其他:user",...}` → `sample=40, badCount=32, badRate=80.0, hit=true`，
  证据样例是 `PRB2 包装破损漏液严重`（该数据集自己的文本）。

**顺手修掉的凭据口径 bug**：`ReviewSyncService#computeCoverage` 的「源条数」数的是**全天所有数据集**，
与「本数据集索引条数」比较，只要当天还有别的数据集导入，凭据永远 `MISSING`（11-13 显示 `索引 180 / 源 260`），
日报被永久卡住。改为先扣掉别的数据集批次（新增 `search/es/DatasetKeys`），11-13 恢复 `READY 180/180`。

---

## ③ 日报、周报、报告记录与版本

**改了什么**

- `ReportModels.VersionView` 增 `recordId / reportType / scopeSku`；`ReportJobService.versions` 填充。
- 新增 `GET /api/ai/report-records/{id}`：按记录打开当前发布版本；按日期的旧接口保留。
- `VersionDetail` 增 `reportType / scopeSku`（版本详情里直接看得出这是哪类报告、哪个商品）。
- `DataReadinessService.daysOf`：周报固定**周一至周日七个完整业务日**，缺哪天报哪天（不再按数据集交集缩短窗口）。
- `AiInsight.vue`：日报/周报单选、历史按 `recordId` 展示（日期 + 类型 + 商品范围）、记录下再按 `versionId` 切版本；
  周报缺日改成页面上的 `el-alert`（标题为等待原因，描述列出缺失日），不再只藏在按钮 tooltip；
  重新生成沿用已选记录的 `sku`；预检、版本加载、排行都带请求标识，旧响应不覆盖当前页。

**验收**

- 同一天全盘与单商品日报：点「2026-11-13 · 演示护肤精华A」记录，正文是「本期评论 30 条」；点「2026-11-13」记录，正文是「本期评论 180 条」。切版本、刷新互不覆盖。
- 周报预检（日期 2026-11-13，数据只到周五）：`ready=false`，`blocking=SPARK_WATERMARK`，
  页面显示「上游数据水位只到 2026-11-13，2026-11-14~2026-11-15（2 天）尚未到达 / 缺失日：2026-11-14（缺数据）、2026-11-15（缺数据）」。
- 完整周（2026-11-08，窗口 `11-02~11-09`）：生成 `v180` FULL；`refresh=true` 重新生成得到 `v181`，仍是 WEEKLY、同窗口、同记录 `recordId=36`。
- 版本详情 `GET /api/ai/report-versions/181`：`reportType=WEEKLY`、`scopeDetail.windowStart=2026-11-02`、`windowEndExclusive=2026-11-09`、`datasetKey=ds:美妆:demo`、`indexVersion=eagle-mvp-reviews-v1`。
- 页面版本条实测：`快照 08297a54 · 版本 v2 · 记录 36 · 版本 ID 181`。

---

## ④ 读源与页面状态可核对

- `ReviewReadScopeInterceptor.resolve` 先判 `/api/ai/report*`、`/api/report*` 归 REPORT，再匹配通用 `/api/ai`，否则只切 REPORT 开关对日报无效。
  新增 `test/search/ReviewReadScopeInterceptorTest`（3 例）锁定该顺序，`resolve` 改为 `public static` 供测试。
- 实测开关互不影响：`EAGLE_ES_READ_AI=false` 时问答 `dataSource=RDB`，同时日报预检仍按 ES 水位判定。
- 搜索/排行/周报预检/版本加载均按范围生成请求标识（`searchEpoch`、`loadEpoch`、`reportEpoch`），旧响应返回后直接丢弃，加载与错误状态同批更新。
- 研判中心预置问答与条目追问统一走 `useAiAssistant.openAsk(prompt, {sku, datasetKey, date})`：打开现有 AI 分析师并预填，不自动发送，主页只留一条提问路径。
- 运行核对：`GET /api/ai/review-sync/health` → `healthy=true, docCount=5560, index=eagle-mvp-reviews-v1`；
  `GET /api/ai/review-sync/status` → `pending=0, failed=0, watermark=2026-11-13T19:59`；
  问答请求 ID、工具 `dataSource`、日报记录 ID 与版本 ID 都在对应页面可见。

---

## 测试与构建

- 后端：`mvn test` **339 通过 / 0 失败 / 0 错误 / 2 跳过**（新增 `ReviewReadScopeInterceptorTest` 3 例、`CoverageCredentialTest.sourceCountOnlyCountsOwnDataset`）。
  真实 ES 集成测试改为每次启动先删隔离索引 `eagle-mvp-reviews-it`：复跑时残留文档会让 `external_gte` 把本轮种子当迟到消息拒掉，出现假失败。
- 前端：`node --test test/*.test.* tests/*.test.*` **18/18**，`npm run build` 通过。
- 后端实跑配置（与 IDEA 演示配置一致）：`EAGLE_ES_ENABLED=true` + 五项 `EAGLE_ES_READ_*` + `EAGLE_AI_MIGRATED_CHAT_ENABLED=true` + `EAGLE_AI_DEMO_MONITOR_ENABLED=true`，端口 8080（`vite.config.js` 代理指向 8080）。

---

## 本轮修复的缺陷（都会直接影响「数据对得上」的结论）

1. **ES 文档没写 `batchNo`**：字段与映射都加了，但 `toSource()` 漏写 → 批次过滤永远 0 条。
2. **重建游标按发布时间跳过同秒评论**：重建后索引少于源表，日报数字偏小。
3. **覆盖凭据源条数不分数据集**：多数据集同日 → 凭据永远 `MISSING`，日报永久等待。
4. **关系库兜底不分数据集**：关掉 ES 读开关时问答把三个数据集合成 110 条。
5. **问答 `rangeLabel` 用全局默认数据集**：显示 `ds:美妆:demo`，实际查的是 `ds:其他:user`。
6. **周报缺日只在 tooltip**：演示时看不到等待原因。

---

## 仍在范围外（未做）

- 生产 DDL 迁移脚本（`review_index_coverage`、`review_outbox.biz_date`、`report_version.storage`、`review_import_batch.covered_start/covered_end` 等）。
- `GET /api/review-imports/template` 仍返回 0 字节（本轮未动）。
- `eagle.report.scheduler-enabled` 仍为 `false`（手工演示保持手动提交）。
- 真实身份授权（当前写入口是 `AdminGuard` + 演示口令）。
- 五天等非自然周窗口的「周内研判入口」：目录结构已留说明，页面未开。
- 测试数据集 `ds:美妆:user`（批次 `IMP-20261121180230-b7b573`）、`ds:其他:user`（批次 `IMP-20261121180230-86f2f2`）保留在库中，用于复验隔离；不影响 `ds:美妆:demo` 的 180 / 40 / 22.22%。
