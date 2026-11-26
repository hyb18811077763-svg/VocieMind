# 鹰眼 MVP Elasticsearch 统一取数 · 交付说明（2026-11-21）

## 一、交付范围

按《鹰眼 MVP Elasticsearch 统一取数实施文档》四阶段落地：① 索引与查询契约、② 历史回填与增量同步、③ 分批切换读链路、④ 验收与回滚。

- **关系库仍是写入与业务主库**：评论写入、维表、导入记录、问答会话、日报任务、预警工单都在关系库；ES 只承担「读评论与指标」。
- **历史日报不变**：继续读发布时保存的 `report_snapshot` / `report_version`，不因换源变化。
- **默认关闭**：`eagle.search.es.enabled=false` 时行为与改造前完全一致，读链路全部走关系库。

## 二、索引与查询契约（①）

新增包 `backend/src/main/java/com/xiaomi/eagle/search/es/`：

| 类 | 职责 |
|---|---|
| `EsProperties` | 连接、认证、超时、物理索引/别名、同步批大小、按业务的读开关 |
| `EsClientConfig` | 仅 `enabled=true` 时创建低阶 `RestClient`（7.17.x 客户端，兼容 7.x/8.x 服务端） |
| `ReviewDocument` | 索引文档：`commentId/platformCommentId/datasetKey/industry/simulated/sku/productId/brandId/categoryId/channelId/moduleName/source/sentiment/sentimentLabel/score/publishTime/bizDate/content/appended/deleted/docVersion/tags` |
| `ReviewIndexGateway` | 建索引、批量写（`version_type=external_gte`）、删除、搜索、健康与水位、按 ID 取文档 |
| `ReviewDocumentMapper` | `Comment + CommentTag + Tag` → 文档；标签拼 `一级 / 二级 / 三级 / 四级`，极性取维表 |
| `EsReviewSearchPort` | 共享查询/聚合适配：分页、搜索、详情、导出、总览、趋势、商品排行、标签聚焦、日报窗口 |
| `ReviewReadScope` + `ReviewReadScopeInterceptor` | 按请求路径标注「谁在读」，让 `read.*` 开关按业务分批生效 |

映射要点：

- **精确字段**：`commentId`(keyword)、`datasetKey`、`sku`、`productId/brandId/categoryId/channelId`、`sentiment`、`bizDate`(date)、`deleted`、`appended`。
- **全文字段**：`content`（`text` + `ik`/standard 分析器按部署环境选择），标题类字段保持 keyword。
- **标签**：`tags` 为 `nested`，含 `tagId/name/level/polarity/path`，支持「路径过滤」与「一条评论多标签」统计。
- **时间**：`publishTime` 存 Asia/Shanghai 的 epoch millis，`bizDate` 为上海业务日；零点后的评论归次日。
- **版本化索引**：物理索引 `eagle-mvp-reviews-v1` + 读写别名 `eagle-mvp-reviews`；重建时建新物理索引、回填校验通过后再切别名。

指标口径（与关系库对齐，已逐项比对）：

- 评论总量 = 去重评论数（文档按评论 ID 一文档一条）。
- 差评率 = 负面数 / 总量；PSI 沿用 MVP 公式。
- 标签问题占比 = 命中该标签的去重负面评论数 / **同范围所有标签命中评论数之和**，多标签占比之和可超过 100%；无分母返回 `null`（不可计算）。
- 查询范围：数据集必填（窗口/就绪/日报），商品、品类、渠道、日期、情感、标签由服务层校验；日期转左闭右开。
- 分页稳定排序：`publishTime desc, commentId desc`，导出沿用同一查询条件。

## 三、同步：回填与增量（②）

- **Outbox 与评论同一事务**：`review_index_outbox`（`commentId/datasetKey/action/version/status/attempts/nextAttemptAt/error`）。导入（`ReviewImportService` → `RecognitionService`）、样例数据集（`BeautyDemoImportService`）在评论与标签落库的同一事务里写事件，回滚则一起消失。
- **增量消费**：`ReviewSyncService.flushOnce` 在事务外批量写 ES，再短事务记账；`version_type=external_gte` 保证「重复导入不重复计数」「迟到旧版本不覆盖新版本」，被拒绝的记为 stale 并视为已处理。
- **删除**：写 tombstone（`deleted=true`），查询与聚合立即排除，`detail` 返回空。
- **回填**：`review_index_state` 记录 `indexName/datasetKey/cursorId/maxId/indexed/failed/status/error`；按 `commentId` 游标推进，中断可续跑。
- **数据集键统一**：`ReportModels.ReportScope.datasetKeyOf` 是唯一算法；回填按「显式 → 导入批次 → 当前数据集」解析，避免索引侧与日报侧拼出不同字符串（本次实测曾因数据集键为空导致日报误判等待，已修）。
- **补数/重建**：`POST /api/ai/review-sync/rebuild?start=&end=&datasetKey=` 按业务日窗口重装文档，用于运维补数与切新物理索引。
- **运维接口**：`/api/ai/review-sync/status|health|backfill|backfill/step|rebuild|replay|flush`。

## 四、分批切换（③）

| 顺序 | 入口 | 开关 | 切换后的取数 |
|---|---|---|---|
| 1 | `/api/search/**`、`/api/comments/**` → `CommentService` | `read.search` | 分页、搜索、导出、详情全部走 ES |
| 2 | `/api/dashboard/**`、`/api/analysis/**` → `StatisticsService` | `read.statistics` | 总览、趋势、商品排行、标签聚焦走 ES |
| 3 | `/api/ai/**` → `MigratedAgentToolbox`/`AiFactsService` | `read.ai` | 事实取数走 ES；评论详情按 ES 文档 ID 取，不再回表；证据 ID 仍校验当轮范围 |
| 4 | `ReportMetricService` + `DataReadinessService` | `read.report` | 指标、趋势、问题分布、原文证据走 ES；`dataVersion` 追加 `\|es@<水位>`；就绪以索引水位为准 |
| 5 | `/api/warnings/**`、`/api/alerts/**`、`AlertService.scan` | `read.warning` | 试算与扫描共用同一套 ES 指标，证据按触发窗口 |

- **失败不降级成零条**：ES 查询异常抛 `SearchUnavailableException`，接口返回失败；日报就绪转 `WAITING_DATA`（`ES_WATERMARK`），不生成「零评论」报告。
- **可观测**：`execute` 记录来源、索引、耗时；失败 WARN；`status` 返回索引名、健康、文档数、水位；日报 `dataVersion` 与 `VersionDetail` 记录索引水位与查询范围。
- **回滚**：把对应 `read.*` 置回 `false` 即回落关系库（无需重建索引）；Outbox 继续累积，恢复后重放。

## 五、验收证据（2026-11-21 本地实测）

环境：本机 Elasticsearch 7.17（`localhost:9200`），样例数据集 5,402 条评论。

1. **回填**：`backfill` 从 0 推进到 `maxId=5410`，`indexed=5402 / failed=0 / status=DONE`，索引文档数 5,402，与关系库评论数一致。
2. **口径对账**（同一筛选 2026-11-01~2026-11-13，关系库 vs ES）：
   - 总览：`totalComments=2092 / good=1550 / mid=216 / bad=326 / psi=65.25 / badRate=15.58` —— 完全一致。
   - 趋势 13 天、商品排行 6 个 SKU、标签聚焦 20 个叶子标签、模块占比 —— 数值与顺序逐项一致。
   - 商品排行口径已对齐为 **PSI 倒序**（首版误按总量排，已修）。
3. **搜索**：`/api/search/comments` 分页、筛选（日期/商品/情感）与关系库结果一致；`/api/analysis/export/comments` 与 `CommentService.exportCsv` 走同一条件。
4. **日报**：`DAILY 2026-11-13` → `v13 FULL/PASSED`，`dataVersion` 含 `|es@2026-11-13T19:59`，数字与看板一致（180 条 / 22.22%）。
5. **水位落后场景**：删除 ES 中 `bizDate=2026-11-12` 的 180 条文档后提交 `DAILY 2026-11-12` → `WAITING_DATA / blocking=ES_WATERMARK`，无快照、无模型调用；`POST /rebuild?start=2026-11-12` 补回 180 条后任务自动继续 → `v4 FULL/PASSED`。
6. **预警**：`POST /api/warnings/trial {startDate:2026-11-07,endDate:2026-11-13}` → `sample=1150 / bad=196 / badRate=17.04 / hit=true`，与看板同窗口一致。
7. **AI 问答**：`GET /api/ai/insight/daily?date=2026-11-13` 的 180 条 / 22.22% 与 ES 一致。

## 六、测试

新增 `backend/src/test/java/com/xiaomi/eagle/test/search/`：

| 测试 | 覆盖 |
|---|---|
| `ReviewDocumentMapperTest`(3) | 字段映射、标签路径、零点归属、版本单调、tombstone |
| `EsReviewSearchPortTest`(5) | 分页稳定排序、数据集/日期/关键词过滤、nested 标签聚合、查询失败不等于零、按来源的读开关 |
| `ReviewSyncRetryTest`(3) | 批量失败保留下次重试、耗尽标记 FAILED、`replay` 重新入队、stale 视为已处理 |
| `ReviewSearchIntegrationTest`(7，真实 ES) | 重复写仍一条文档、零点边界、迟到旧版本不覆盖、多标签占比可超 100%、SKU 排行与趋势、零条可确认、数据集隔离、删除后搜索与聚合同步消失 |

本机无 ES 时集成测试自动 `Assumptions` 跳过，不阻塞 CI。

## 七、遗留与后续

- **分发通道**：文档建议「优先复用来源包的 RabbitMQ」。本 MVP 用「同事务 Outbox + 定时 worker」，理由是少一个部署依赖且不会出现「评论成功、消息丢失」；接口契约一致，后续接 MQ 只需替换 `ReviewSyncWorker` 的触发方式。
- **看板数据集维度**：现有 `MetricQuery` 无数据集字段，看板是单语料全局口径；数据集隔离目前体现在日报窗口与就绪（已验收）。多数据集并存时需给看板/问答补 `datasetKey` 参数。
- **生产 DDL 待补**：`review_index_outbox`、`review_index_state`；`report_snapshot.data_version` 扩到 255、`report_run.error_message` 扩到 2000（本地 `ddl-auto=update` 已自动改，生产需显式执行）。
- **AI 详情链路**：`MigratedAgentToolbox` 已改为按 ES 文档取详情，尚无端到端用例覆盖多轮工具调用中的详情校验，建议在下一轮问答回归里补一条。
- **索引重建演练**：切新物理索引（`v1 → v2`）的别名切换脚本已具备（建索引 + 回填 + 校验 + 切别名），尚未在预发环境演练。
