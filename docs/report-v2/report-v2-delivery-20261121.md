# 鹰眼 MVP 智能日报 V2 交付说明（2026-11-21）

对照《鹰眼MVP-智能日报V2实施文档》①~⑤ 落地。目标是把研判中心「点一下同步等模型」升级成
「提交后台任务 → 等数据 → 冻结快照 → 模型解读 → 四类校验 → 发布版本」，等待、重试、降级、回滚都留痕。

## 一、模块与文件

新增后端包 `com.xiaomi.eagle.report`（21 个类）：

| 分类 | 文件 | 作用 |
|---|---|---|
| 配置 | `ReportProperties` | `eagle.report.*`：开关、时区、cron、租约、重试、样本下限 |
| 模型 | `ReportModels` | 状态/阶段/模式常量，`ReportScope`、`Readiness`、`ReportAnalysis`、`ValidationResult`、`ProgressView`、`VersionView`、`VersionDetail` |
| 实体 | `ReportJob`、`ReportRun`、`ReportSnapshot`、`ReportRecord`、`ReportVersion`、`ReportNotification` | 任务 / 执行 / 快照 / 记录 / 版本 / 通知 |
| 仓储 | 6 个 `*Repository` | 条件更新领取、owner 栅栏、版本号 MAX、事件键幂等 |
| 服务 | `ReportJobService` | 提交、领取、执行编排、进度、历史、失败分级 |
| | `DataReadinessService` | 就绪检查（水位 / 批次 / 零评论确认） |
| | `ReportMetricService` | 取数与指标计算（复用 `AiFactsService`、`StatisticsService`） |
| | `ReportSnapshotService` | 按 `runId` 唯一快照，重试与发布共用 |
| | `ReportAnalysisService` | AgentScope + DeepSeek 解读，`factsDigest` 固定口径 |
| | `ReportValidationService` | 结构 / 数字 / 证据 / 结论四类校验 |
| | `ReportPayloadService` | 沿用 `ReportResponse` 字段拼装，前端零分支 |
| | `ReportPublicationService` | 「先写版本再挪指针」的发布事务 |
| | `ReportNotificationService` | 事件键幂等 + 投递状态分离 |
| 调度 | `ReportWorker`、`ReportScheduler` | 轮询到期任务、手动唤醒、每日 07:00 提交上一业务日 |
| 接口 | `ReportController` | `POST/GET /api/ai/report-jobs*`、`/report-records*`、`/report-versions/{id}` |

前端：`api/index.js` 新增 `reportV2Api`；`views/AiInsight.vue` 保留原生成按钮与日期选择，
新增「V2 后台生成」、状态标签、进度轮询、V2 解读面板、版本下拉。

## 二、任务模型（文档 ①）

- 业务唯一键 `report_type + biz_date + scope_key`，`scope_key = ds:<行业>:<模拟|真实>[|sku:<商品>]`。
  两个数据集不会互相覆盖；商品维度的日报与全盘日报是两条任务。
- 手动与定时共用 `ReportJobService.submit`；`scheduler-enabled=false` 时只有手动入口。
- 状态 `PENDING → WAITING_DATA → RUNNING → PUBLISHED / FAILED`，另记 `stage`
  （`SUBMITTED/CHECKING_DATA/SNAPSHOT/ANALYZING/VALIDATING/PUBLISHING/DONE`）、`attempts`、
  `next_attempt_at`、`error_code`、`finished_at`；版本记 `FULL / BASIC`。
- 领取是条件 UPDATE：`status in ('PENDING','WAITING_DATA') or lease_until < now`，
  同时写 `lease_owner`、`lease_until`、`attempts+1`。所有终态写入都带 `where lease_owner = :owner`，
  旧执行者更新 0 行——重启接管后迟到的结果不会覆盖新执行者。
- 模型调用不在事务里：取数、快照、解读、校验各自短事务，只有「版本入库 + 指针切换」在一个事务内。

## 三、就绪与快照（文档 ②）

`DataReadinessService` 三项检查，返回 `Readiness(ready, blocking, dataVersion, note, zeroComments, dataStart, dataEnd)`：

1. 水位：`bizDate` 不能晚于数据集最后一天，否则 `SPARK_WATERMARK`。
2. 批次：`dataset_version.completed = true`，否则 `DATASET_INCOMPLETE`；导入数据集还要求
   `review_import_batch` 有 `SUCCESS/PARTIAL`。
3. 零评论：当天 0 条但批次已完成 → 可出报告（`zeroComments=true`），与「还没收到数据」区分。

未就绪写 `WAITING_DATA` 并按 `check-interval-seconds` 重查，超过 `max-wait-seconds` 记
`DATA_TIMEOUT` 并发通知。数据集整体缺失（被撤掉）也按水位未到处理，不会把任务判死。

快照 `report_snapshot`：`snapshot_id`、`run_id`（唯一）、`biz_date`、`scope`、`data_version`、
`watermark`、`metric_version`、`payload`（本期/对比期、评论数、负面数、差评率、PSI、7 日趋势、
标签双分母、商品行、证据 ID、预警）。同一 `runId` 重复取用返回同一份，模型重试与发布都读它。

## 四、解读与四类校验（文档 ③）

- 输入是快照 JSON，`factsDigest` 排在最前（超长截断先丢证据原文，不丢口径），含
  `factsSentence`：`本期评论 180 条，负面 40 条，差评率 22.22%，较对比期下降 5.00 个百分点。`
  摘要首句要求逐字使用；历史问题是模型自己拿 `badCount ÷ totalComments` 算成 `40.00%`。
- 输出 `ReportAnalysis`：`summary / trend / risks[title,detail,severity] / evidenceIds / suggestions`。
- 四类校验：
  - 结构：必填、枚举、风险字段非空；
  - 数字：正文里的 `x%` 必须落在快照出现过的比率上（容差 0.6），`n 条/款/次/家` 必须是快照里的数；
  - 证据：`evidenceIds` 必须是本快照证据集合内的 ID；
  - 结论：方向与 `badRateDelta` 一致（±0.2pp 内算持平）、无对比期不得写「较上期」、样本 < `min-sample` 不得下强判断。
- 重试带反馈：第 2 次起把上一次的 `errors` 作为 `previousRejections` 一起发，三次重试不再重复同一份错误。
- 降级：三次不过 → `mode=BASIC`（只有 Java 组装的数字与图表，无文字解读），
  被拒草稿存 `report.rejectedDraft` 供排查；快照都取不到 → `FAILED`，发布指针不动。

## 五、版本、发布、通知（文档 ④）

- `report_record` 是稳定身份（业务键），`report_version` 不可变（`uk_report_version_no(record_id, version_no)`、
  `uk_report_version_run(run_id)`），`report_record.current_version_id` 是指针。
- 发布事务顺序固定：写完整版本 → 条件更新指针（带 owner）→ 任务置 `PUBLISHED`。任何一步失败旧版本仍可读。
- `report_notification` 用 `event_key` 去重（`REPORT_PUBLISHED:<versionId>`、`REPORT_FAILED:<jobId>:<attempt>`、
  `REPORT_TIMEOUT:...`），`status/attempts` 与日报状态分开记；当前投递实现是日志 + `SENT`，接通道只改 `send`。
- 旧 `AiReportCache` 与 `AiInsightService` 不动：旧接口、旧历史照常读。

## 六、接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/ai/report-jobs` | `{type, date, sku, refresh}`，同业务键复用，`refresh=true` 在同一任务开新一轮 |
| GET | `/api/ai/report-jobs/{id}` | 进度：`status/stage/mode/versionId/versionNo/snapshotId/validationStatus/modelAttempts/errorCode/terminal` |
| GET | `/api/ai/report-jobs?type=DAILY&date=` | 当天任务列表（含等待/失败原因） |
| POST | `/api/ai/report-jobs/{id}/retry` | 重跑一轮 |
| GET | `/api/ai/report-records?type=DAILY&date=` | 当天已发布版本；不传日期返回最近历史 |
| GET | `/api/ai/report-records/{id}/versions` | 版本列表（历史切换） |
| GET | `/api/ai/report-versions/{id}` | 版本详情：`report`（沿用旧字段）+ `analysis` + `validation` + `snapshotId` |
| GET | `/api/ai/report-jobs/config` | 开关与口径版本，前端据此决定是否显示 V2 入口 |

## 七、开关与回滚

```yaml
eagle:
  report:
    enabled: true                 # EAGLE_REPORT_ENABLED
    scheduler-enabled: false      # 演示环境默认关闭定时
    daily-cron: "0 0 7 * * *"     # Asia/Shanghai
    max-wait-seconds: 900
    max-attempts: 3
    analysis-attempts: 3
    min-sample: 20
    metric-version: report-metrics-v1
```

回滚：`eagle.report.enabled=false` 停新入口（提交直接 400），`scheduler-enabled=false` 停定时；
旧「生成日报」按钮与 `/api/ai/report` 链路原样可用，已发布版本继续可读。

## 八、实跑验收记录

环境：本地 H2，`EAGLE_AI_MIGRATED_CHAT_ENABLED=true`，模型 `deepseek-chat`，演示数据集
`美妆 / 2026-10-15 ~ 2026-11-13`。

| 场景 | 结果 |
|---|---|
| 完整版发布 | `job 1` → `version 9`，`mode=FULL`，`validationStatus=PASSED`，`modelAttempts=1`，快照 `00f54477…`，`configVersion=local\|deepseek-chat\|/v1/chat/completions`，`promptVersion=report-analysis-v1` |
| 数字 | 本期 180 条 / 负面 40 / 差评率 22.22%；对比期 27.22%；`badRateDelta=-5.0`；7 个日点；标签首位「物流运输负向」6/40=15.0% |
| 摘要首句 | 与 `factsSentence` 逐字一致；趋势引用 26.11%、27.22%、8.00%~11.25% 全部来自快照趋势点 |
| 降级 | 修正前模型自算 `40.00%` → `RATE_MISMATCH`、`EVIDENCE_OUT_OF_SNAPSHOT` 被拦，三次不过发布 `BASIC`，被拒草稿留档；降级版本仍含完整指标与图表 |
| 等待数据 | `date=2026-11-20` → `WAITING_DATA` / `SPARK_WATERMARK`「上游数据水位只到 2026-11-13」，无快照、无版本、不调模型 |
| 重新生成 | 同一 `jobId` 版本号递增（v1…v9），指针只在成功时前移；失败/等待时旧版本继续可读 |
| 唯一键 | 同一业务键重复提交返回同一 `jobId`，`report_job` 只有 1 行 |
| 租约栅栏 | 领取后同 owner 续租成功、异 owner 为 0 行；租约过期可被接管；旧 owner 终态写入 0 行 |
| 快照冻结 | 同一 `runId` 用不同指标再取一次，仍返回原 `snapshotId` 与原数值 |
| 前端 | 研判中心点「V2 后台生成」→ 状态标签「已发布 · 完整版 v9」→ 解读面板（摘要/趋势/4 条风险/4 条建议）+ 版本下拉；下方日报切到新版本 |
| 周报同一模型 | `type=WEEKLY` → `job 3` / `version 1`，窗口 7 天、840 条、差评率 19.29%，`mode=FULL`、`PASSED`、1 次模型调用 |

## 九、测试

- 后端 `mvn test`：**289 通过 / 0 失败 / 2 跳过**（含新增 ①5 + ②7 + ③12 例）。
  新增 `src/test/java/com/xiaomi/eagle/test/report/`
  `ReportValidationServiceTest`（6 例：一致通过、错差评率、方向矛盾、快照外证据、样本不足、无对比期却写「较上期」）、
  `ReportJobServiceTest`（8 例：唯一键、BASIC 发布与指针、等待数据不产快照、租约租借与接管、终态栅栏、刷新失败保留旧版、快照冻结）。
- 前端 `node --test test/*.test.* tests/*.test.*` 与 `npm run build` 均通过。
- 表结构由 `spring.jpa.hibernate.ddl-auto=update` 建立（H2/MySQL 一致），生产切 MongoDB 时按文档改为
  「正文写成功且可读后再推进 MySQL 指针」。

## 十、后续优化（②③）

### ① 就绪绑定目标日期与范围（已完成）

- 就绪凭据：`Readiness.Credential(datasetKey, bizDate, start, end, dataVersion, watermark, completed, dataCount, blocking, note, coveredWindows)`；
  主窗口 `[bizDate 00:00, bizDate+1 00:00)`（Asia/Shanghai），`coveredWindows` 分别标 `current/compare/trend`。
- 演示集要求「覆盖该日 + 数据集 completed + 水位到最后一条评论日期 ≥ 该日」；导入集要求 `datasetKey` 命中且
  `review_import_batch.covered_start/covered_end` 包含该日；只有覆盖完整且条数为 0 才是「确认零评论」。
- 取数后核对条数/水位，不一致抛 `DataChangedException` → `WAITING_DATA / DATA_VERSION_MISMATCH`，不落半份快照。
- 证据：`2026-11-13` 正常出 FULL；`2026-11-21` → `WAITING_DATA`/`SPARK_WATERMARK`、`watermark=2026-11-13T19:59`、无快照无模型调用；
  `DataReadinessServiceTest` 5 例（昨天完成今天仍等、别的数据集放行不了、确认零条可发、补齐自动恢复、零点归属）。

### ② 冻结模型配置与校验强化（已完成）

| 项 | 实现 |
|---|---|
| 配置 | `ReportConfig(promptVersion, promptSource, model, temperature, maxTokens, timeout, attempts, minSample, trendDays, deltaFlat, rateTolerance, systemPrompt, runtimeVersion)` |
| 冻结时机 | 首次分析前 `ReportConfigService.freezeFor(run)`，JSON 写 `report_run.config_snapshot`；把 `dataSnapshotId` 同步写入 |
| 重试与接管 | 同一轮直接复用内存冻结值；断开重启后按 `runId` 取回同一份；新一轮才重读 Nacos/本地配置 |
| 模型层 | `AiConfigSnapshot` 由冻结值构造（`promptSource`/`runtimeVersion` 保留来源），热更新不影响本轮 |
| 记录 | `report_run`：`config_version`(255)/`prompt_version`/`model_version`/`model_attempts`/`data_snapshot_id`/`config_snapshot`；`/report-versions/{id}` 回显同名字段 |
| 校验 | 新增 `WINDOW_SWAP`（本期句引用只在对比期出现的比率）与 `EVIDENCE_OUT_OF_RANGE`（引用快照内但不在本期窗口的评论）；阈值/容差/样本下限取自冻结配置 |
| 降级 | 校验不过回传具体差异重试（次数来自冻结配置），耗尽仍发 `BASIC` 并保留 `rejectedDraft`；统计失败 → `FAILED` 且指针不动 |

实跑（`2026-11-12`）：`job 4 → v3`，`FULL/PASSED`，1 次模型调用，`promptVersion=report-analysis-v1`，
`configVersion=rptcfg-report-analysis-v1|model=deepseek-chat|t=0.00|mt=2048|timeout=30000|att=3|min=20|trend=7|delta=0.20|tol=0.60|rt=runtime-local`。

> 调参注意：`WINDOW_SWAP` 只对「只在对比期出现」的比率生效。趋势句「11-11 升至 26.11%，本期 27.22%」里
> 26.11% 同时是趋势点，不判互换；真正调换两期比率时才会被拦（`ReportValidationServiceTest` 覆盖）。

### ③ 生产适配器（已交付可切换实现 + 本地桩验证）

| 改造点 | 接法 | 开关 | 验证 |
|---|---|---|---|
| Spark/NLP/ES 就绪 | `ProdReadinessService` 依次探测 `finished` / `reviewDone+lowConfidencePending` / `queryable+watermark`，三项齐备才取数；探测失败按未就绪等下一拍 | `readiness-mode=prod` + `upstream-*-url` | `ProdReadinessServiceTest` 6 例：全绿、Spark 未完成、Spark 503、NLP 待复核、ES 不可查、ES 水位落后 |
| 正文存储 | `ReportBodyStore`：`RDB`（默认，正文在 `report_version.payload`）/ `MONGO`；Mongo 以 `versionId` 为 `_id` 幂等 `replaceOne`，写后读回校验，失败抛异常回滚指针 | `body-store=mongo` + `mongodb-uri/database/collection` | `ReportBodyStoreFailureTest`：正文写失败 → 指针不动、版本数不增、旧版仍可读 |
| 运维通知 | `ReportNotifier`：`LOG` / `WEBHOOK`（2xx 才 SENT）；失败记 `lastError` + 退避重试，超次数转 `FAILED`；事件按 `event_key` 去重 | `notify-channel=webhook` + `notify-webhook-url` | `ReportNotificationServiceTest` 5 例：成功、500 重试、超次数失败、重复事件去重、未配地址报错 |
| 研判中心 | 等待条显示阻塞环节中文名 + 实际水位；`BASIC` 版本显示降级原因；等待态轮询降到 10 秒 | 无需开关 | 浏览器实测 `v12 FULL` 面板与版本下拉；`2026-11-21` 显示 `SPARK_WATERMARK` |

> MongoDB 依赖用 `mongodb-driver-sync:4.6.1`（并显式锁定 `mongodb-driver-core:4.6.1`），
> 同时排除 Boot 的 `MongoAutoConfiguration`：本地无 MongoDB 也能启动，只有发布到 Mongo 时才连。

## 十一、遗留与生产待办

1. **DDL**：新增列 `report_run.config_snapshot/data_snapshot_id`、`report_version.storage`（`payload` 改为可空）、
   `review_import_batch.covered_start/covered_end` 依赖 `ddl-auto=update`；生产需补显式迁移脚本，并把
   `report_version.payload` 松为 NULL。
2. **导入批次覆盖范围**：`ReviewImportService` 完成批次时需按行内发布时间回填 `covered_start/covered_end`，
   否则导入数据集永远判「无覆盖批次」；当前演示集不依赖它。
3. **ES 指标源**：`ReportMetricService` 仍读关系库；生产接 ES 时按同一份 `Readiness` 视图取聚合与证据，并记录索引版本。
4. **真实通道凭据**：webhook 地址、MongoDB 连接串、上游三个探针地址由运行环境注入（`EAGLE_REPORT_*`），代码不含默认值。
5. **定时**：确认时区与上游完成时间后再开 `EAGLE_REPORT_SCHEDULER_ENABLED=true`。
