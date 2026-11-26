# 问答迁移与业务模块交付说明（20261121）

对应实施文档：`2026-11-21-鹰眼MVP问答与业务模块迁移实施文档.md`。三个阶段的代码均已落地，本文记录改了什么、怎么开、怎么回滚、如何复验。

## 一、阶段一　AI 问答链路迁入

### 新增包

`backend/src/main/java/com/xiaomi/eagle/ai/migratedchat/`（15 个类）：

| 文件 | 对应来源 | 作用 |
|---|---|---|
| `MigratedChatGateway` | `ChatService` 编排 | 入口：路由 → 计划（含补参）→ 分析 → 门禁；任何一步不具备条件就返回空，由控制器回落原引擎 |
| `MigratedRouter` | `RouterService` | 意图与模板识别；模型不可用/不可解析时退规则路由，识别不了返回 `UNKNOWN` |
| `MigratedRoutePlanBuilder` | `RoutePlanBuilder` | 路由草稿转查询计划：窗口、品类/商品收窄、指标口径、工具预算 |
| `MigratedClarificationService` | `ClarificationService` | 待补参草案的读写与作废（跨数据集、跨提示词版本、超时、超过补参轮数） |
| `MigratedAnalysisService` | `AnalysisService` | 带工具的 ReAct 分析，必须以 `finalize_answer` 提交结论 |
| `MigratedResultGateService` | `ResultGateService` | 四项校验：必交付项、统计一致性、结论方向、证据引用 |
| `MigratedToolGate` / `MigratedToolSession` / `MigratedToolResultStore` / `MigratedAgentToolbox` | `tool/*` | 门禁、预算与审计、结果存放、七项业务工具 + `finalize_answer` |
| `MigratedChatAgent` / `MigratedChatPrompts` / `MigratedChatProperties` / `MigratedChatModels` | 模型调用、提示词、配置、领域类型 | |

### 接线

- `controller/AiConversationController.java`：SSE 执行体先调 `migratedChatGateway.execute(...)`，返回 `Optional.empty()` 时才走 `aiDemoService.nlAsk(...)`。SSE 事件、持久化、前端组件均未改动。
- `ai/conversation/AiConversationService.java`：新增 `pendingChatDraft(conversationId)`，从最近一条 ASSISTANT 消息的 `answer.pendingRoute` 读草案。
- `resources/application.yml`：新增 `eagle.ai.migrated-chat.*` 配置块。

### 开关与配置

```yaml
eagle:
  ai:
    migrated-chat:
      enabled: ${EAGLE_AI_MIGRATED_CHAT_ENABLED:false}
      router-timeout-ms: ${EAGLE_AI_MIGRATED_ROUTER_TIMEOUT_MS:4000}
      analysis-timeout-ms: ${EAGLE_AI_MIGRATED_ANALYSIS_TIMEOUT_MS:16000}
      max-rounds: ${EAGLE_AI_MIGRATED_MAX_ROUNDS:6}
      max-tool-calls: ${EAGLE_AI_MIGRATED_MAX_TOOL_CALLS:8}
      tool-timeout-ms: ${EAGLE_AI_MIGRATED_TOOL_TIMEOUT_MS:4000}
      pending-ttl-seconds: ${EAGLE_AI_MIGRATED_PENDING_TTL_SECONDS:900}
      max-clarification-rounds: ${EAGLE_AI_MIGRATED_MAX_CLARIFICATION_ROUNDS:2}
      default-window-days: ${EAGLE_AI_MIGRATED_DEFAULT_WINDOW_DAYS:7}
      prompt-version: ${EAGLE_AI_MIGRATED_PROMPT_VERSION:migrated-chat-v1}
```

关闭（默认）时完全走原引擎，行为与迁移前一致。提示词改动必须同时改 `prompt-version`，否则旧补参草案会继续被复用。

### 数据库

阶段一没有新增表。补参草案存在既有 ASSISTANT 消息的 `answer.pendingRoute` 里，用 `kind` 字段与原链路区分，`pending-ttl-seconds` 到期自然失效。

## 二、阶段二　评论导入

### 新增

- `entity/ReviewImportBatch`（表 `review_import_batch`，`batch_no` 唯一）、`entity/ReviewImportRow`（表 `review_import_row`，`batch_id,row_no` 索引）
- `reviewimport/ReviewImportParser`（POI 解析 `.xlsx`，表头按中英文别名匹配，缺列回退固定列序）
- `reviewimport/ReviewImportService`（批次/逐行状态、去重、事务提交、重试）
- `reviewimport/ReviewImportController`（`/api/review-imports`：模板、上传、列表、详情、原文件、重试、原评论）
- `frontend/src/views/ReviewImports.vue`，路由 `/imports`，菜单「数据管理 → 评论导入」

### 修改

- `repository/CommentRepository`：新增 `findByPlatformCommentIdIn`。
- `backend/pom.xml`：新增 `org.apache.poi:poi-ooxml:6.0.0`。

### 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/review-imports/template` | 下载模板（含 2 行示例，SKU 用演示商品） |
| POST | `/api/review-imports` | multipart：`file`、`platform`、`datasetKey`；返回批次与逐行结果 |
| GET | `/api/review-imports?page=&size=` | 批次列表 |
| GET | `/api/review-imports/{id}?status=` | 批次详情 + 逐行状态（可选按状态过滤） |
| GET | `/api/review-imports/{id}/file` | 原文件下载 |
| POST | `/api/review-imports/{id}/retry` | 按原批次失败行重试，生成关联的新批次（`retriedFromId`） |
| GET | `/api/review-imports/comments/{commentId}` | 从导入结果打开同一条原评论 |

去重键 = `platformCommentId`：重复上传只记 `DUPLICATE`，不重复写入评论。

### 数据库

两张新表由 JPA 自动建（`ddl-auto` 沿用项目现有配置）；MySQL 环境需执行等价 DDL，或直接依赖 `update` 策略建表。

## 三、阶段三　预警试算与命中证据

### 新增

- `service/WarningTrialService`：试算与证据，均为 `readOnly` 事务，不写任何记录。
- `controller/WarningTrialController`：`POST /api/warnings/trial`、`GET /api/warnings/alerts/{id}/evidence`。
- `Admin.vue` 的「基础配置 → 预警规则」标签内新增试算面板（商品、时间窗、阈值、最小样本 → 样本量/差评率/是否命中/命中原因/差评样本）。
- `Alert.vue` 详情抽屉新增「命中指标与评论证据」：读取预警记录自己的指标、阈值、窗口与证据评论。

### 修改

- `repository/CategoryRepository`：新增 `findFirstByNameAndLevel`，用于按品类名还原证据范围。

### 口径

- 试算与正式扫描共用 `StatisticsService.overview` 与 `CommentService.search`，避免「试算好、正式报警」。
- 低于最小样本量时不判定，明确返回样本不足。
- 阈值边界不算命中（`>` 而非 `>=`）。
- 证据评论绑定预警记录的窗口与目标，不受当前页面筛选影响。

## 四、复验记录（本地实跑）

| 场景 | 结果 |
|---|---|
| 「最近7天差评率比前7天高吗」 | 返回 `NEED_CLARIFICATION`，`pendingRoute` 落库 |
| 追问「精华A」 | 合并商品槽位，执行两期查询，`status=OK`，指标 261 条 / 差评率 31.42% / 对比期 13.66% |
| 同 requestId 同内容重放 | HTTP 200，直接返回已完成答案，未重复执行 |
| 同 requestId 异内容 | HTTP 409 |
| 断开连接 | 运行记录 `state=CANCELLED` |
| 工具越界（`tag_breakdown` 不在计划内） | 记为 `REJECTED`，答案继续产出，`sources` 中可见原因 |
| 按 requestId 查审计 | `/api/ai/sessions/{id}/runs/{requestId}` 返回工具名、参数、`ok`、来源状态 |
| 评论导入（模板 2 行） | `SUCCESS`，2 行成功，`commentId` 5409/5410 |
| 重复上传同一文件 | `SUCCESS`，0 新增、2 重复 |
| 从导入打开原评论 | 返回平台 ID、内容、情感、批次号 |
| 评论搜索命中导入数据 | 关键词「包装破损」命中 id 5409，与导入结果一致 |
| 规则试算（护肤精华A / 11-01~11-07 / 阈值 5% / 样本 20） | 样本 162，差评率 14.81%，`hit=true`，附标签与差评样本 |
| 试算无副作用 | 调用前后 `alert_record` 数量不变（单测断言） |
| 正式扫描 + 证据 | 扫描新增 1 条记录，证据返回指标 60.0 / 阈值 40.0 / 5 条评论 |

测试：后端 `mvn test` 全绿；前端 `node --test test/*.test.* tests/*.test.*` 18/18、`npm run build` 通过。新增测试类 9 个，位于 `backend/src/test/java/com/xiaomi/eagle/test/{migratedchat,reviewimport,warning}`。

## 五、回滚

1. 问答：`eagle.ai.migrated-chat.enabled=false`（默认值）即回原引擎，无需回滚数据。
2. 评论导入：停用入口（移除 `/imports` 路由与菜单）即可；已导入数据在 `comment` 表，按 `batch_no` 可批量删除。
3. 预警：删掉 `WarningTrialController` 的两个端点与页面面板即可，未新增表。
4. 代码级回滚：`_backup/mvp-backup-20261121-091650.tar.gz`。

## 六、2026-11-21 验收优化（对应《AI 问答架构验收优化文档》①②③④）

### ① 查询计划与工具执行范围

- 新增 `MigratedChatWindows`：`Asia/Shanghai` 业务锚点，锚点优先级为「用户明确绝对日期 > 有效页面/演示业务日期 > 请求日期」。「最近 N 个完整自然日」= 锚点前 N 天（锚点 2026-11-20、N=7 → 11-13~11-19），内部左闭右开，MVP 闭区间查询取 `endInclusive()`；数据覆盖不足写 `limitations`，两期比较分别判断覆盖。
- `MigratedChatGateway` 把本轮 `businessDate` 与页面 `sku` 传给 `MigratedRoutePlanBuilder.build(..., businessDate, pageSku)`；旧 6 参重载保留。
- `MigratedToolGate` 重写：`MODEL_ARGS` 按工具限定可选参数（粒度、维度、条数、证据 ID）；商品、品类、关键词、情感、本期与对比期由 Java 注入；日期必须与计划一致，早/晚一天返回 `DATE_OUT_OF_PLAN`，不做夹取；比较工具用计划专属两段窗口。
- 评论详情：空证据集合直接 `REVIEW_OUT_OF_SCOPE`；ID 必须在本轮检索集合内；记录须落在计划时间窗与计划商品内。
- 结果仓库 `MigratedToolResultStore` 记录工具真实范围（起止、状态、耗时、行数、分母）、标签统计、逐项说明与条件结论；8 个写方法带 `stale()` 守卫，超时/取消后迟到写入无效。
- 逐工具时限 = `min(工具上限, 请求剩余时间)`；剩余不足 `minToolSliceMs=150` 直接拒绝不启动。工具在调用线程同步执行（JPA 事务线程绑定），超时后按 `Checkpoint` 回滚本次写入并记 `TIMEOUT`，迟到结果不进入答案。

### ② 条件任务与逐项验收

- 路由区分两类：「趋势 + 原因」= 无条件双交付（`TREND_THEN_REASONS`，两工具任意顺序）；「如果恶化，再查原因」= 记 `reasonMode=CONDITIONAL`，由 Java 判定。模型把条件式问成普通对比时，路由按问法兜底改模板。
- 新增 `MigratedConditionEvaluator`：只认 `compare_periods` 的真实两期指标；`TRUE/FALSE/UNKNOWN` 三值；差值 ≤ `0.2` 个百分点视为持平；两期样本各需 ≥ `conditionMinSample=20`。`FALSE` 记 `SKIPPED`、`UNKNOWN` 记 `NOT_TRIGGERED`，原因工具不执行并说明缺什么。
- 逐项交付：`DeliverableStatus`（DELIVERED/PARTIAL/SKIPPED/NOT_TRIGGERED/UNKNOWN/FAILED）+ `Deliverable(name,label,status,reason)`；条件跳过不算缺交付，个别失败降级 `PARTIAL`，无任何可信产物才 `FAILED`，有效查询无数据 `NO_DATA`。
- 指标拆开：`sharePct` = 该标签命中的去重负面评论数 ÷ 同范围全部负面评论数（多标签之和可 >100%）；`tagBadRate` = 该标签负面数 ÷ 该标签全部评论数。原始计数与比率由 Java 返回，门禁按分母重算校验。
- 条件式问题的必交付项为「两期对比 + 原因」，不强制逐日折线。

### ③ SSE 趋势、标签与历史回显

- `AiDemoModels.NlResponse` 新增可选字段 `deliverables`、`chartData`、`tagStats`；网关从 G4 通过后的结果填充，随 `completed.answer` 与历史持久化。
- `chartData` 为 `categories + series(差评率/负面评论数) + dualAxis`；`AssistantMiniChart.vue` 支持双轴折线。
- `AssistantMessage.vue` 展示趋势图、标签「分子/分母/占比 + 该标签差评率」与交付说明（未触发、覆盖不足的原因）；旧答案无这些字段时按空处理，原内容照常可读。

### ④ 复验记录（本地实跑，开关 `EAGLE_AI_MIGRATED_CHAT_ENABLED=true`）

| 场景 | 请求 ID | 结果 |
|---|---|---|
| 双交付「负面趋势 + 质量问题占比」 | `opt-dual-2001` | `provider=migrated-chat`；窗口 11-07~11-13（数据截止 11-13，限制已写明）；`chartData` 7 个日点、`unit=%`、`countUnit=条`、`dualAxis=true`；8 个标签，首位「品牌信任负向」负向 11 条、占全部负面评论 13.41%（11/82）；`deliverables`：chart `PARTIAL`（覆盖不足）、tags `DELIVERED`；工具链 `get_trend → tag_breakdown → finalize_answer` |
| 条件式「比前7天恶化再查原因」 | `opt-cond-2001` | 本期 261 条 / 差评 82 条 / 31.42%；`compare_periods` 成功，比对比期高 17.76 个百分点；`reason_condition=TRUE`（"触发原因分析"）→ `tag_breakdown` 放行并交付 8 个标签；`deliverables`：comparison `PARTIAL`（覆盖不足）、tags `DELIVERED` |
| 标签两种口径 | — | `sharePct` 与 `tagTotal` 分母分开；当前标签源只给负面评论打标签，`tagOnlyNegative=true`，页面显示「该标签只出现在负面评论中」，不再报一个无区分度的 100% |
| 数据一致性 | — | 本期 261 条 / 差评 82 条 / 31.42%，与 `GET /api/dashboard/overview`、`GET /api/search/comments` 完全一致（旧引擎同问返回 180 条，属迁移前口径差异） |
| 历史回看 | `opt-hist-0002` | 落库 `content.answer.answer` 含 `deliverables` / `chartData` / `tagStats`，刷新后可复现同样图表与标签 |
| 同请求同内容重放 | `req-sem-001` | 200，仅回放 `completed`，未重复执行 |
| 同请求异内容 | `req-sem-001` | 409 |
| 同会话并发 | `req-par-0/1` | 一个执行、另一个 409，会话互斥生效 |
| 执行中断开 | `req-cancel-9001` | 无 `completed`、无助手消息落库；14 秒后同会话可继续提问 |
| 回滚（开关关闭） | `req-fb-2026-11-13` | 返回旧引擎答案（无 `deliverables`/`chartData`/`tagStats`），入口与 SSE 结构不变 |
| 门禁拒绝 | — | 计划外用日期 → `DATE_OUT_OF_PLAN`；空证据集合取评论详情 → `REVIEW_OUT_OF_SCOPE`；工具超时回滚且答案继续 |
测试：后端 `mvn test` **253 通过 / 0 失败 / 2 跳过**（新增 `MigratedChatWindowsTest` 6 项、`MigratedConditionEvaluatorTest` 5 项，`:migratedchat` 下 `Migrated*Test` 共 58 项）；前端 `node --test` 18/18、`npm run build` 通过。

新增常量：`MigratedChatWindows.ZONE=Asia/Shanghai`、`MigratedConditionEvaluator.RULE=bad_rate_worsened`、`DELTA_THRESHOLD=0.2`、`conditionMinSample=20`、`minToolSliceMs=150`。
