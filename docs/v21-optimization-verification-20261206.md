# VoiceMind V2.1 实装差异优化验收报告（2026-12-06）

> **说明**：本文档仅包含脱敏后的架构优化记录、配置开关与实机联调 Trace，不包含任何密钥、Token、密码或内网敏感凭据。

## 一、优化任务完成清单（Tasks 0–5）

| 任务 | 核心目标 | 关键改动 | 验证状态 |
|---|---|---|---|
| **Task 0** | 基线快照与可逆备份 | 导出报告/快照/事件/AI 核心表至 `voicemind_v3-pre-opt-20261206.sql`（未覆盖原有 `20261206` 重构前备份）；固化基线文档 `docs/v21-optimization-baseline-20261206.md` | 已完成 |
| **Task 1** | **先确认租约，再正式发布写 Outbox** | 1. `voicemind-analytics`：`DataSnapshotService.acquireLease` 与 `cleanupExpiredSnapshots` 增加悲观行锁（`findByIdForUpdate`）与未到期 `ACTIVE` 租约互斥保护（已过期且无有效租约返回 `410 SNAPSHOT_EXPIRED`）；新增 `GET /internal/v1/analytics/snapshots/{snapshotId}/leases/{reportVersionId}`。<br>2. `voicemind-report`：`ReportPublicationV2Service` 与 `ReportOnDemandService` 改为 **Tx A 暂存 `PREPARING` → 外部 `AnalyticsRemoteClient.acquireLeaseConfirmed`（含安全余量与超时对账） → Tx B 校验归属/快照身份后提交 `PUBLISHED` 并同事务写 `ReportOutbox`**；回滚仅在确认版本未处于 `PUBLISHED` 时释放租约。<br>3. `backend`：`InternalProductAuthController` 允许 `"report-worker"` 服务主体免除终端用户数据集可见性限制。 | 已完成 |
| **Task 2** | **按需日报 G4 先验后落库与严格复用** | 1. 移除 `HarnessAnswerEngine` 中在 G4 之前的提前 `snapshotStore.save(...)`，仅由 `AiExecutionKernel` 在 G4 验收通过后调用 `AnalysisSnapshotStore.saveVerified`（写入 `g4Verified=true`、`platforms`、`evidenceVisible` 与修正后结论）。<br>2. 同范围复用采用严格匹配（`g4Verified`、`datasetKey`、规范化 `skus`、`startDate`/`endDate`、`platforms`、`metricContractVersion`、`dataVersion`）。<br>3. `pendingOnDemandReport` 仅在 G4 通过后执行：复核会话未取消/未超时/用户权限未回收 → 可选创建 Analytics `DataSnapshot` → G3 写工具校验 → `OnDemandReportPort.save`（含按 `idempotencyKey` 超时对账）；G4 未通过则 `0` 写库。<br>4. 修复 `V2L6Toolbox` 与 `HarnessAnswerEngine` 非条件 `TREND_THEN_REASONS` 任务覆盖率标记与 T3 预算预留兜底，并修正 `V2RouterAgent` 报告生成意图归类。 | 已完成 |
| **Task 3** | **系统自动周报独立流程打通** | 1. `ReportProperties` 新增 `weeklySchedulerEnabled`、`weeklyCron`（默认 `0 30 7 ? * MON`）、`weeklyDatasetKey`、`weeklyLateCutoffHours`、`snapshotRetentionDays`（`30L`）、`snapshotSafetyMarginDays`（`7L`）、`skipRedundantLocalSnapshotDoc`（`false`）。<br>2. `ReportScheduler` 实现按 `Asia/Shanghai` 上一完整自然周（周一~周日）定时触发及幂等补跑接口 `POST /api/ai/report-jobs/weekly/catch-up`。<br>3. `scripts/start-microservices.sh` 关闭 `backend:8081` 自动周报调度，由 `voicemind-report:8083` 开启 `EAGLE_REPORT_WEEKLY_SCHEDULER_ENABLED=true` 唯一承载。 | 已完成 |
| **Task 4** | **网关生产身份边界与 MQ 链路验证** | 1. `voicemind-gateway` `GatewaySecurityAndTraceFilter` 新增 `voicemind.security.production-mode`（`productionMode`）与 HMAC-SHA256 Bearer 令牌签发/校验：生产模式缺失或无效 Bearer 返回 `401`（禁止裸 `X-User`），无条件剥离并重写伪造的 `X-Forwarded-*` 与内部信任头。<br>2. `backend` `MqShadowAndRabbitMigrationTest` 补齐重试耗尽进 DLQ 与 `rocketmq` 回滚路由校验。 | 已完成 |
| **Task 5** | **AI Stage-1 `RouteDraft` 纯规划隔离** | 新增 `HarnessRouteDraftAgent`（0 业务工具、0 子 Agent 委派），并由 `eagle.ai.v2.harness-router-enabled` 在 `AiV2Configuration` 控制切换。 | 已完成 |

---

## 二、全量自动化测试结果（最终代码修改后实测）

| 模块 / 测试集 | 执行命令 | 运行数 | 通过 | 失败 | 错误 | 跳过 | 说明 |
|---|---|---:|---:|---:|---:|---:|---|
| `voicemind-contract` | `mvn -B test` | 6 | 6 | 0 | 0 | 0 | `ContractSecurityAndMqTest` |
| `eagle-mvp` (`backend`) | `mvn -B test` | 855 | 852 | 0 | 0 | 3 | 跳过的 3 个用例为环境门禁测试：`SchemaValidateSmokeTest`、`NacosLiveConfigTest`、`AiLiveEvaluationTest` |
| `voicemind-analytics` | `mvn -B test` | 4 | 4 | 0 | 0 | 0 | `AnalyticsSecurityAndSnapshotTest` |
| `voicemind-gateway` | `mvn -B test` | 2 | 2 | 0 | 0 | 0 | `GatewaySecurityAndRoutingTest` |
| `voicemind-report` | `mvn -B test` | 6 | 6 | 0 | 0 | 0 | `ReportServiceSmokeAndLeaseTest` |
| `voicemind-ai` | `mvn -B test` | 2 | 2 | 0 | 0 | 0 | `AiServiceDistributedAndHarnessTest` |
| 前端单元测试 | `node --test test/*.test.* tests/*.test.mjs` | 89 | 89 | 0 | 0 | 0 | 报告格式化、脱敏、版本导出等全部通过 |

---

## 三、实机 5 微服务联调与三链路 Trace 证据

> 环境：网关 `http://127.0.0.1:8080`、MySQL `voicemind_v3`（OrbStack `voicemind-infra-mysql-1`）、RabbitMQ `/voicemind`（OrbStack `voicemind-rabbitmq`）。

### 1. 基础微服务端到端脚本（`./scripts/verify-microservices-e2e.sh`）
- 网关路由与内部路径拦截（`/internal/**` → HTTP `403`）、前端 SPA（HTTP `200`）全部通过。
- 零信任 `ScopeRefToken` 签发、ES 实时指标聚合、窄作用域越权读快照阻断（HTTP `403`）、`DataSnapshot` 租约获取与释放（`RELEASED`）通过。
- `T1_DIRECT` 问答、SSE `Last-Event-ID` 断点续传回放、RabbitMQ 收件箱通知与已读状态变更全部通过。

### 2. AI `T3_MULTI_EXPERT` 问答 → `AnalysisSnapshot`（G4 后写库）
- **请求链路**：`sessionId=opt-final-ec6a2faa`，`requestId=opt-t3-16fc89b5`
- **执行结果**：`state=SUCCEEDED`，`executionMode=T3_MULTI_EXPERT`，`gatePassed=true`，`degraded=false`，`checks=["structure:OK", "coverage:OK", "metric-contract:OK(l6-metric-contract-v3)", "numbers:OK", "evidence:OK", "condition:SKIP"]`，`modelCalls=4`，`toolCalls=3`，`resultVersion=314f6e933705405f`
- **MySQL 持久化**：`ai_analysis_snapshot.id=snap-4e2b65a4-a6e`，`g4_verified=true`

### 3. 同会话同范围按需日报（B1–B6 快照复用 + G4 先验后写 + RabbitMQ 通知）
- **请求链路**：`sessionId=opt-final-ec6a2faa`，`requestId=opt-od-ace514bb`
- **执行结果**：`state=SUCCEEDED`，`gatePassed=true`，`degraded=false`，`toolCalls=1`（命中并复用同范围 `AnalysisSnapshot`，工具调用次数由 3 次降至 1 次）
- **报告与租约追踪**：
  - `report_job.id=26`（`DAILY`，`biz_date=2026-11-30`，`status=PUBLISHED`，`current_version_id=23`）
  - `report_version.id=23`（`version_no=3`，`mode=FULL`，`status=PUBLISHED`，`snapshot_id=ds-37fc6e942fbc47c2`）
  - `analytics_data_snapshot.snapshot_id=ds-37fc6e942fbc47c2`（`data_version=314f6e933705405f`，`expires_at=2027-01-12 09:32:46.597580`）
  - `analytics_snapshot_lease.id=14`（`report_version_id=23`，`status=ACTIVE`，`lease_until=2027-01-12 09:32:46.597580`）
  - `report_outbox.id=9`（`event_id=REPORT_PUBLISHED:23`，`status=SENT`）
  - `notify_inbox_message.id=17`（`report_version_id=23`，`title=智能日报已发布 2026-11-30（完整版）`）

### 4. 系统自动周报（Cron 配置 + 幂等补跑 + 先租约后发布）
- **配置接口 `/api/ai/report-jobs/config`**：`weeklySchedulerEnabled=true`，`weeklyCron="0 30 7 ? * MON"`，`schedulerEnabled=false`（旧日报调度保持关闭）
- **周报幂等补跑 `POST /api/ai/report-jobs/weekly/catch-up?referenceDate=2026-11-30`**：
  - `report_job.id=24`（`WEEKLY`，`biz_date=2026-11-29`，`scope_key=ds:电商:demo`，`status=PUBLISHED`，`stage=DONE`，`current_version_id=21`）
  - `report_version.id=21`（`version_no=1`，`mode=FULL`，`status=PUBLISHED`，`snapshot_id=aa884064-efbc-49eb-8263-640b154c8a48`）
  - `analytics_snapshot_lease.id=11`（`snapshot_id=ds-64f427b1275140d4`，`report_version_id=21`，`status=ACTIVE`）
  - `report_outbox.id=7`（`event_id=REPORT_PUBLISHED:21`，`status=SENT`）
  - `notify_inbox_message.id=13`（`report_version_id=21`，`title=自动周报已发布 2026-11-29（完整版）`）

### 5. RabbitMQ 队列核对（vhost `/voicemind`）
- `vm.notification.report-published.q`：`messages=0`，`consumers=1`（正常消费清空）
- 全部 `.dlq` 与 `.retry.*` 队列：`messages=0`
- 注：`vm.ingestion.projection.q` 当前存在既有演示采集积压消息（`13237` 条、`0` 消费者），与本次报告/AI 链路无关。

---

## 四、运维灰度与回滚开关清单

| 开关配置 | 默认值（当前启动环境） | 作用与回滚方式 |
|---|---|---|
| `EAGLE_REPORT_WEEKLY_SCHEDULER_ENABLED`（`eagle.report.weekly-scheduler-enabled`） | `voicemind-report=true`；`backend=false` | 控制自动周报 Cron 调度唯一归属；回滚时设 `voicemind-report=false` 即可停用自动周报 |
| `eagle.ai.v2.harness-router-enabled` | `true` | `false` 时切回原 `V2RouterAgent` 路由 |
| `eagle.ai.v2.on-demand-report-enabled` | `true` | `false` 时阻断按需写日报分支，仅保留纯问答 |
| `voicemind.security.production-mode` | 本地联调 `false`（生产需 `true`） | `true` 时强制签名 Bearer 认证并拒绝裸 `X-User` 头 |
| `eagle.mq.*.transport` | `rabbit` | 支持按通道回切 `rocketmq` 并保留影子对账对比 |

---

## 五、生产上线前建议前置动作

1. **开启网关生产鉴权**：线上部署时设置 `VOICEMIND_SECURITY_PRODUCTION_MODE=true` 并通过外部 KMS/环境变量注入强随机 `VOICEMIND_GATEWAY_AUTH_SECRET` 与内部签名密钥。
2. **完成周报生产观察窗口**：保留自动周报 Cron 在线连续稳定运行至少 2 个周期后再下线历史 RocketMQ 兼容代码。
3. **清理或消费既有采集队列**：生产开启前按需启动索引投影消费者或清理 `vm.ingestion.projection.q` 演示积压数据。
