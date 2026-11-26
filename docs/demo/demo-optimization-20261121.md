# 鹰眼 MVP 全架构演示优化交付记录

按《鹰眼 MVP 全架构演示优化实施文档》①～⑤ 执行，演示链路固定为：
评论导入 → ES 同步 → 看板发现异常 → AI 查趋势与问题占比 → 查看原评论 → 日报 V2 发布 → 预警处理。

## ① 统一日报任务的就绪与取数范围

| 实施项 | 落地方式 |
|---|---|
| 任务确定范围 | `ReportScope` 提交时就固定 `datasetKey / sku / reportType / 起止日`；`DataReadinessService`、ES 查询、快照 payload 共用这一份范围，不再各自推算 |
| 业务日与边界 | 一律 `Asia/Shanghai`；当日窗口 `[bizDate 00:00, bizDate+1 00:00)`，次日零点评论不计入本期 |
| 整周按日期核对 | 周报按周一～周日**逐日**核对完整性（含对比期逐日核对），缺一天即 `ES_WATERMARK` 阻塞 |
| 商品日报按商品计数 | 新增 `countBySkuAndPublishTimeBetween` 与数据集过滤版；全数据集完成凭据只用于确认上游覆盖，商品条数仍按「商品 + 同范围」取 |
| 关系库与 ES 同口径 | 关系库计数改为「本日总数 − 其他数据集批次导入数」，避免把别的数据集导入的评论算进本数据集（实测 11-02 曾按 151 计，ES 侧只有 150） |
| 老日期无凭据 | 缺 `review_index_coverage` 的日期（凭据只保留近几天）用「当天源条数 vs 索引可见条数」兜底核对，相等才放行；有凭据但未 READY 时以凭据为准，不被兜底放行 |
| 生产就绪模式 | `ProdReadinessService` 先跑 `indexSyncBlock(scope)`（索引未追平直接 `BLOCK_ES`），再判 Spark 水位 |
| 快照可复查 | `report_snapshot.payload` 增加 `scopeDetail`：`datasetKey / sku / reportType / windowStart / windowEndExclusive / coveredWindows / indexVersion / esWatermark / coverage`；`GET /api/ai/report-versions/{id}` 会带出 `scopeDetail` |
| 零条与等待 | 覆盖完整时零条可发布基础统计；部分同步或 ES 查询失败进入 `WAITING_DATA` 并保留上一发布版本 |

## ② 收敛 ES 业务查询范围与页面入口

| 实施项 | 落地方式 |
|---|---|
| 数据集标识由服务端定 | `search/es/DatasetScope.resolve(requested, fallback)` 唯一解析入口，正则 `^ds:[\p{IsHan}a-z0-9._-]{1,40}:(demo\|user)$`，非法/缺失回落到 `eagle.search.es.default-dataset-key`；`EsReviewSearchPort.boolQuery` 统一追加 `term datasetKey` |
| 贯穿各入口 | `MetricQuery.datasetKey` 贯通看板、评论列表/详情、AI 查询计划、日报指标与预警；问答响应新增 `rangeLabel`（实际范围 + 数据集），`ToolCall.dataSource` 记录 ES/RDB |
| 用户点名日期 | 新增 `MigratedRoutePlanBuilder.explicitDayIn`：问题里出现 `2026-11-13` / `11-13` / `11月13日` 且落在数据区间内，就查那一天；只有「最近 N 个完整自然日」才按业务锚点向前取数（修复前问「11-13 差评」实际查的是 11-12） |
| 问题占比取数 | 修复 ES 聚焦点聚合：nested `top_hits` 返回的是打平的标签对象（`tagId/name/path` 直接在 `_source` 下），原代码取 `tags[0]` 导致标签名为空、别人家标签张冠李戴；改为按桶 key 对齐 `tagId` 取名。占比分母补上 `sum_other_doc_count`，避免只有前 N 个桶参与分母导致占比虚高 |
| 页面入口 | 日报/重新生成统一走 V2 后台任务；「生成周报」按 `WEEKLY` 就绪状态启用（未就绪时禁用并给等待原因）；导入页增加「查评论 / 回滚」；调用记录增加「数据源」列；基础配置新增「演示权限」页；旧同步日报、旧简报入口保持兼容只读 |
| IDEA 演示配置 | `mvp/.run/Eagle MVP Demo.run.xml`：固定演示数据集与五项 `EAGLE_ES_READ_*`、`EAGLE_AI_MIGRATED_CHAT_ENABLED`、`EAGLE_AI_DEMO_MONITOR_ENABLED`，`EAGLE_REPORT_SCHEDULER_ENABLED=false`（手动演示日报）；模型/ES 凭据与 `EAGLE_DEMO_ADMIN_TOKEN` 由本机环境提供，不写进仓库 |

## ③ 共享演示的写权限

- 新增 `security/AdminGuard`：`X-Admin-Token` 校验 `eagle.demo.admin-token`（env `EAGLE_DEMO_ADMIN_TOKEN`，仓库默认值记作 **[REDACTED]**），`eagle.demo.write-enabled=false` 可整体关闭写入口；成功即写审计日志 `admin action=… operator=… at=…`。
- 接入写入口：`DELETE /api/search/comments/{id}`、`POST /api/review-imports/{id}/rollback`、`POST /api/ai/review-sync/replay|rebuild|backfill/step|flush`。前端隐藏按钮只负责展示，直接请求一律 401/403。
- 工单处置：`POST /api/alerts/records/{id}/handle` 必须带处置人（`user` 或 `X-Operator`），落库 `handledBy / handleNote / handledAt`。
- HTTP 头只能放 ASCII：前端把操作者 `encodeURIComponent` 后放 `X-Operator`，后端 `AdminGuard` 与 `AlertController` 解码，避免中文操作者乱码。

## ④ 完整架构的后续缺口

| 完整架构能力 | 当前演示 | 后续工作 |
|---|---|---|
| 真实采集、Hive、Spark L0～L4 | 预打标的模拟评论 + Excel 导入承接下游；导入批次 `coveredStart/coveredEnd` 已建模，本次未回填 | 按阶段接实际采集与 L0～L4 任务，把「完成凭据」接到 `review_index_coverage` 与日报就绪 |
| ONNX/BERT 打标与低置信度复核 | 标签随评论一并写入（预打标），无在线推理 | 接推理服务与人工复核队列，标签版本进入索引 `schema-version` |
| MongoDB、RabbitMQ 结果分发 | 评论链路用关系库 Outbox + 定时 worker 写 ES；日报 MongoDB 正文存储是独立开关（`eagle.report.body-store`） | 按完整图接上游正式分发；Mongo 正文补「写失败仍可读旧版」演练 |
| 生产型账号授权与反馈回流 | 演示用 `AdminGuard` 口令 + 操作者留痕；预警工单可人工处置 | 接统一身份（SSO/网关），把处置结论回流到规则与标签 |
| 生产 DDL | 本地靠 JPA 自动建表 | 需 ALTER：`review_index_coverage` 建表、`review_index_outbox.biz_date`、`report_snapshot.data_version`(255)、`report_run.error_message`(2000)；日报遗留还缺 `report_run.config_snapshot/data_snapshot_id`、`report_version.storage`、`payload` 可空、`review_import_batch.covered_start/covered_end` |

## ⑤ 验收记录（2026-11-21）

固定数据与业务日：数据集 `ds:美妆:demo`（5,400 条，快照 `beauty-demo-snapshot-v1/cf74abb62a9c`），索引 `eagle-mvp-reviews-v1`，水位 `2026-11-13T19:59`；ES 7.17.7 `localhost:9200`。

### 1. 就绪与范围

| 场景 | 结果 |
|---|---|
| 全盘单日 `DAILY 2026-11-13` | 就绪 `ready=true`，发布 `v148 / v17 / FULL / PASSED`（重新生成后版本递增，`v147/v16` 作为历史版本保留可读），评论 180 条、差评 40、差评率 22.22%；`dataVersion=beauty-demo-snapshot-v1/cf74abb62a9c\|comments=5400\|watermark=2026-11-13T19:59\|window=2026-11-13~2026-11-14\|scope=ds:美妆:demo\|es:eagle-mvp-reviews-v1@2026-11-13T19:59\|cov:READY:180` |
| 单商品单日 `DAILY 2026-11-13 · sku=演示护肤精华A` | 就绪按商品计数 30 条；发布 `v150 / v2 / FULL / PASSED`，`scopeDetail.sku=演示护肤精华A`、窗口 `11-13~11-14`，差评率 60.0%（18/30），与看板同商品口径一致 |
| 整周 `WEEKLY 2026-11-13` | 窗口 `2026-11-09~2026-11-14`，逐日覆盖 `COVERED`（含对比周 11-02～11-06 兜底核对 150/150）；发布 `v149 / v3 / FULL / PASSED`，评论 840 条、差评率 19.29%（历史 `v113` 保留） |
| 周报缺一天 | 删掉 11-13 部分索引文档后 `coverage=MISSING 180/160`，日报与周报均 `WAITING_DATA / ES_WATERMARK`；`POST /api/ai/review-sync/rebuild?start=2026-11-13` 后自动继续并发布 |
| 次日零点边界 | 窗口左闭右开（`endExclusive=次日 00:00`），`WindowRegression`/`WeeklyAndSkuReadinessTest` 覆盖；跨日评论不计入本期 |

### 2. 数据集隔离（重名商品）

同一商品「演示护肤精华A」、同一业务日 `2026-11-01`：

| 数据集 | 看板总量 | 关键词「探针」命中 | 证据 ID |
|---|---|---|---|
| `ds:美妆:demo` | 150（好 98 / 差 36） | 0 | — |
| `ds:美妆:user`（本次导入 2 条） | 1 | 1 | 5415 |

导入批次 `IMP-20261121165231-4a89c8` 回滚后 ES 侧 `deleted=false` 计数归零，互不影响。

### 3. 问答与调用记录

| 请求 | 结果 |
|---|---|
| `reqdemo21`「演示护肤精华A 11-13 的差评主要在抱怨什么？」 | `windowStart=windowEnd=2026-11-13`，`rangeLabel=2026-11-13~2026-11-13 · ds:美妆:demo`，工具轨迹 `dataSource=ES` |
| `reqdemo22` 同上（修复标签名后） | `tagName` 返回「物流运输负向 / 美妆包装负向 / 品牌信任负向 …」，不再为空；答案含原文证据 ID 5232～5238 |
| `reqdemo23`「11-13 全盘差评率是多少？」 | 评论 180、工具 `metrics` → `dataSource=ES`，与看板 180 / 40 / 22.22% 一致 |
| 数据源关闭对照 | `EAGLE_ES_READ_AI=false` 时同一问题回落关系库（180 / 47），恢复开关后回到 ES |

### 4. 写权限与工单

| 场景 | 结果 |
|---|---|
| 直接 `DELETE /api/search/comments/5410`（无口令） | 401，提示需管理员操作 |
| 错口令 / `write-enabled=false` | 403（口令不正确 / 写入口已关闭） |
| 正确口令 + 操作者 | 200，响应含 `operator=张三（演示）`，日志 `admin action=删除评论 operator=张三（演示）` |
| 导入页「回滚」（页面操作） | 提示「已回滚 2 条评论，操作者 张三（演示）」，后端同样留痕；ES 侧只写删除标记，不复活 |
| `POST /api/alerts/records/33/handle` 不填处置人 | 400「处置预警必须填写处置人」 |
| 填写处置人 | `status=PROCESSING`、`handledBy=张三（演示）`、`handleNote=已联系客服复核该商品评价`、`handledAt=2026-11-21T16:46:09` |

### 5. 异常演练

| 演练 | 结果 |
|---|---|
| ES 不可用 | `docker stop cc-elasticsearch` 后就绪返回 `ES_WATERMARK`，说明含「索引查询失败：ES 查询失败：Connection refused」，日报任务 `WAITING_DATA`，不显示 0 条；上一发布版本 `v111 / v4` 仍可读 |
| ES 恢复 | 容器 9 秒恢复，调度自动重试，`job 1` 直接发布 `v145 / FULL / PASSED`（随后重新生成为 `v148`） |
| 索引未补齐（部分同步） | `coverage=MISSING 180/160` → 等待 → `rebuild` 后自动恢复发布 |
| 重新生成失败 | 失败时保留旧版本（`v111` 仍可读），发布版本号继续单调递增 |

### 6. 测试

- 后端全量 `mvn test`：**335 通过 / 0 失败 / 0 错误 / 2 跳过**（上一轮 326，本轮新增 9 项：`WeeklyAndSkuReadinessTest`、`AdminGuardTest`、`MigratedRoutePlanBuilderTest#explicitDayInQuestionWinsOverBusinessAnchor` 等）。
- 前端 `node --test test/*.test.* tests/*.test.*`：**18 / 18**；`npm run build` 通过。
- 页面手工验证：研判中心（日报 / 重新生成 / 生成周报）、基础配置 → 演示权限、评论导入（查评论 / 回滚）、AI 调用记录（数据源列）。

## 改动清单

后端（`backend/src/main/java/com/xiaomi/eagle/`）
- `report/DataReadinessService.java`（报告窗口驱动、周报逐日、本日兜底核对、数据集感知计数）
- `report/ProdReadinessService.java`（索引同步凭据优先）
- `report/ReportSnapshotService.java`（`scopeDetail`）
- `report/ReportModels.java`、`report/ReportJobService.java`（`VersionDetail.scopeDetail`、`probeReadiness`）
- `repository/CommentRepository.java`（商品/数据集维度计数）
- `security/AdminGuard.java`（新增）
- `controller/SearchController.java`、`reviewimport/ReviewImportController.java`、`controller/ReviewSyncController.java`、`controller/AlertController.java`
- `search/es/DatasetScope.java`（新增）、`EsReviewSearchPort.java`（datasetKey 过滤、聚焦点标签修复）、`EsProperties.java`
- `dto/MetricQuery.java`
- `ai/migratedchat/MigratedRoutePlanBuilder.java`（点名日期优先）
- `ai/AiDemoModels.java`、`ai/migratedchat/MigratedChatGateway.java`、`ai/conversation/AiConversationModels.java`
- `src/main/resources/application.yml`（`eagle.search.es.default-dataset-key`、`eagle.demo.write-enabled`、`eagle.demo.admin-token`）

前端（`frontend/src/`）
- `api/index.js`（管理员凭据拦截器 + `reviewSyncApi`）
- `views/Admin.vue`（演示权限）、`views/AiInsight.vue`（周报按就绪）、`views/AiRuns.vue`（数据源列）、`views/ReviewImports.vue`（查评论 / 回滚）
- `components/assistant/AssistantMessage.vue`、`composables/useAiAssistant.js`（`rangeLabel`）

配置
- `mvp/.run/Eagle MVP Demo.run.xml`

## 已知限制

1. 写权限是演示级口令（`X-Admin-Token` + 操作者），不是真实身份体系；接入统一身份后再收紧。
2. 评论归属靠导入批次推断（`batchNo`），关系库没有 `dataset_key` 列；跨数据集查询已隔离，但历史无批次数据默认算演示数据集。
3. 直播演示仍是单进程 + 单 ES 节点，无高可用与限流；`review_index_outbox` 只做定时同步，不是消息队列。
4. 旧「复盘/历史分析」页仍读旧缓存接口，只读兼容，未补建为 V2 版本。
5. 生产 DDL 未随代码迁移，需要按上文清单手工执行。
