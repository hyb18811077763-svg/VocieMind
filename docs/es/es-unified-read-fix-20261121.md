# 鹰眼 MVP ES 统一取数 · 修复交付（2026-11-21）

对应文档：《鹰眼 MVP ES 统一取数修复实施文档》。本轮把三个「代码看起来接好了、实际没走 ES」的断点补上，并在本机 ES 7.17 上跑通真实链路。

## ① SSE 问答显式选择 ES

**问题**：`ReviewReadScopeInterceptor` 在 HTTP 请求线程设来源，问答实际由 `aiExecutor` 提交到工作线程，ThreadLocal 带不过去；来源为空时 `EsReviewSearchPort.active()` 返回 false，静默回落关系库。

**修复**：

- `AiConversationController` 提交任务时用 `ReviewReadScope.run(Source.AI, ...)` 包住整轮问答，`finally` 恢复语义保证线程复用不串任务。
- 实测发现 AgentScope 的工具回调**不在提交线程**上执行：外层作用域只覆盖到「准备阶段」，工具取数仍拿到 null。因此在 `MigratedToolSession.execute` 的取数边界再显式绑定一次 `Source.AI`，把「趋势、标签、排行、原文检索、详情」统一到同一数据源。
- `EsReviewSearchPort.execute` 成功查询后 `ReviewReadScope.markEsUsed()`；工具审计的 `ToolCallRecord` 增加 `dataSource` 字段（ES / RDB），由「本次是否真的发过 ES 查询」决定，而不是「开关是否打开」。`/api/ai/sessions/{id}/runs/{requestId}` 可据此排查。
- 查询失败照旧抛 `SearchUnavailableException` → 工具返回明确失败，由既有结果门禁处理；详情仍校验当轮证据 ID、数据集、商品与日期。

**实测**（`EAGLE_ES_ENABLED=true`、`EAGLE_ES_READ_AI=true`、`EAGLE_AI_MIGRATED_CHAT_ENABLED=true`）：

1. 在 ES 写入一条只存在于索引的评论（`commentId=999998`，正文「ES 专用探针 11-12」）以及一条改写版正文（`5058`，正文改为「ES 改写内容…」）。
2. 从原 SSE 入口 `POST /api/ai/sessions/{id}/messages/stream` 提问「2026年11月13日的评论总数和差评数是多少？」：
   - 口径窗口为 2026-11-12（问答按「昨日完整一天」取数）；
   - 结果 `totalComments=181 / badCount=49` —— 关系库同日是 `180/47`，**181 只能来自索引**；
   - 服务端日志 `es read source=AI`（关闭 AI 读开关后同一问题回落 `180/47`，日志无 ES 读取）。
3. 同会话再问「演示护肤精华A 在 2026年11月12日 的差评原话有哪些？」：
   - 返回的原文首条就是被改写的 `5058`：「ES 改写内容：这条评论只存在于索引里（探针）…」；
   - 证明**统计与原评论详情两类工具都走了同一份 ES 数据**。
4. 把 `EAGLE_ES_READ_AI=false` 重启后复测同一问题：结果回到 `180/47`，`/api/ai/insight/daily` 等页面仍正常（关系库路径可用）。
5. 取消与线程复用：`ReviewReadScopeTest` 覆盖「另一线程内可见、任务结束清理、嵌套恢复、异常仍清理」四种情况。

## ② 日报等索引完整后再生成

**问题**：只看水位会把「当天同步了一半」当成齐了——部分文档写入后最大 `publishTime` 往往已经越过目标日期。

**修复**：

- 新增完成凭据 `review_index_coverage`（唯一键 `dataset_key + biz_date`），字段含 `range_start/range_end`（上海当天 00:00 到次日 00:00，排除次日零点）、`expected_count`（关系库源数据条数）、`indexed_count`（ES 可见条数）、`pending_count`、`failed_count`、`status`、`source_version`（`db:N|es:M`）、`index_version`、`checked_at`、`message`。
- `ReviewSyncService.refreshCoverage(datasetKey, bizDate)` 三类核对后定状态：
  - `READY`：无待同步/失败事件且 `indexed == expected`（`expected=0` 即「已确认该日零评论」）；
  - `PENDING`：还有未消费事件；`FAILED`：有重试耗尽事件；`MISSING`：事件已消费但条数不符；`UNKNOWN`：ES 不可用或查询异常（**不当零条**）。
- `Outbox` 增加 `biz_date`，写入时按评论 `publishTime` 落业务日；`flushOnce` 顺手给改造前的老事件补 `biz_date`。
- 同步 worker 每拍刷新最近三天凭据；`GET /api/ai/review-sync/coverage?datasetKey=&start=&end=` 与 `/coverage/stored` 可查。
- `DataReadinessService.esGate` 改为按凭据判定：非 `READY` 一律 `WAITING_DATA`（`blocking=ES_WATERMARK`），提示里带「源 X 条 / 索引 Y 条 / 待同步 Z 条」；`READY` 时把 `|es:<index>@<watermark>|cov:READY:<expected>` 写进 `dataVersion`（随快照落库，历史可复查）。
- 就绪链路只读核对（`coverage(...)` 不落库），避免在 `@Transactional(readOnly=true)` 里写库。

**实测**：

1. 删掉 ES 中 `bizDate=2026-11-13` 的 20 条文档（**水位仍是 2026-11-13T19:59**，与「同步一半」的真实形态一致）：
   - 凭据 `MISSING`：`expected=180 / indexed=160 / pending=0`；
   - `POST /api/ai/report-jobs {DAILY,2026-11-13}` → `WAITING_DATA / CHECKING_DATA / ES_WATERMARK`，note「索引未就绪（MISSING）：索引可见 160 条，源数据 180 条」；无快照、无模型调用。
2. `POST /api/ai/review-sync/rebuild?start=2026-11-13` 补回 180 条 → 凭据自动转 `READY`，同一任务继续运行 → `PUBLISHED / FULL / PASSED`（v14），`dataVersion` 含 `|es:eagle-mvp-reviews-v1@2026-11-13T19:59|cov:READY:180`。
3. 单元测试 `EsReadinessGateTest`（5 条）覆盖：部分同步等待、就绪放行、零条显式确认、索引查询异常等待、失败事件需重放。

## ③ 业务删除接到 Outbox

**盘点结果**：改造前库内没有任何「真正删除评论」的业务入口（无评论删除 API、无批次回滚），`recordDelete()` 因此从未被调用。本轮补上入口而不是留着空方法：

- `CommentDeletionService`：单条删除、按批次号删除、按批次 ID 回滚；三者在**同一事务**里删标签、删评论、`recordDelete(commentId, datasetKey, bizDate)`。
- 接口：`DELETE /api/search/comments/{id}`、`POST /api/review-imports/{id}/rollback`。
- 删除事件带稳定 `commentId`、`datasetKey`、单调 `docVersion`，由同步 worker 写 tombstone；`external_gte` + tombstone 保证「重复删除可重放、迟到的旧更新不能复活」。
- 同时修掉两处与删除/搜索口径相关的实际问题：
  - **删除物理删档改为写 tombstone**（`deleted=true`）：物理删掉后迟到的旧更新会重新建文档，评论就「复活」了；
  - **中文关键词从 `match` 改为 `match_phrase`**：standard 分析器把中文切成单字，`match` 默认取「或」，搜「删除探针评论A」几乎命中全量；改短语后与关系库 LIKE 语义一致（实测同关键词命中数由 150 → 0/1）。

**实测**（真实业务写入入口）：

1. 用导入模板造两条独有评论（`DEL-PROBE-A/B`，数据集 `ds:美妆:demo`）→ 批次 4 导入成功，等同步后 ES 出现 `5411 / 5412`。
2. `DELETE /api/search/comments/5411` → 返回 `{commentId:5411, datasetKey:ds:美妆:demo, bizDate:2026-11-01}`；关键词搜索该评论 `total=0`。
3. `POST /api/review-imports/4/rollback` → `deleted:1`；ES 文档 `5412` 变成 `deleted=true` 的 tombstone；关键词搜索 `total=0`；`/api/review-imports/comments/5412` 返回「评论不存在」——搜索、详情、聚合同时反映删除。
4. 用 `version_type=external_gte` 推一条旧版本更新（version=5）到 `5412`：ES 返回 `version_conflict_engine_exception`，文档仍是 tombstone —— 迟到的旧更新不会复活已删除评论。
5. 单元测试 `CommentDeletionTest`（4 条）覆盖：单条删除写事件、批次逐条写事件、按 id 回滚解析批次号、未知评论不碰索引。

## 发布检查

| 项 | 结果 |
|---|---|
| `mvn -Dtest=EsReviewSearchPortTest,ReviewSearchIntegrationTest,ReviewDocumentMapperTest,ReviewSyncRetryTest test` | 通过（7 项集成用真实 ES） |
| 新增 SSE / 日报 / 删除回归 | `ReviewReadScopeTest`(3)、`EsReadinessGateTest`(5)、`CoverageCredentialTest`(7)、`CommentDeletionTest`(4) 全通过 |
| 全量 `mvn test` | **326 通过 / 0 失败 / 0 错误 / 2 跳过**（上一轮基线 307，本轮新增 19 项） |
| 前端 `node --test test/*.test.* tests/*.test.*` + `npm run build` | 18/18 通过 + build 成功（前端未改） |

本轮记录的标识：索引 `eagle-mvp-reviews-v1` / 别名 `eagle-mvp-reviews`；SSE 请求号 `reqprobe10~18`；日报任务 `1`（v14）；同步事件 `5411/5412`（tombstone）；实际数据源 `ES`（`es read source=AI`、`dataSource=ES`）。

## 遗留

- 问答侧沿用既有「按昨日完整一天取数」的口径（问 11-13 实际分析 11-12），属历史行为，未在本轮改动。
- `review_index_coverage`、`review_index_outbox.biz_date` 依赖 `ddl-auto=update` 本地建表；生产需显式 DDL。
- 索引 `docCount` 含 tombstone 文档，健康检查与搜索均按 `deleted=false` 过滤；需要「可见条数」时用 `/coverage` 的 `indexed` 字段。
- 未接 RabbitMQ，仍是「同事务 Outbox + 定时 worker」；契约一致，后续替换触发方式即可。
