# VoiceMind V2.1 AI 架构差异修复验收报告（2026-12-06）

> **说明**：本文档仅记录脱敏后的实现改动、AgentScope 框架评估、自动化测试数据及实机联调 Trace，不含任何密钥、Token、密码或内网凭据。

---

## 一、三大架构差异修复总览（Tasks 1–3）

| 任务 | 差异问题 | 已实施修复 | 回退开关 / 兼容说明 |
|---|---|---|---|
| **Task 1：快照复用绑定数据版本** | `HarnessAnswerEngine` 原先传 `isReusable(..., null)`，且 `AnalysisSnapshotStore` 在历史快照缺失 `dataVersion` 时仍放行；`resultVersion` 与 `dataVersion` 语义混同 | 1. **契约与源版本统一**：`AnalyticsContractDtos.AnalyticsReadinessRequest` 补全 `platforms`（保留 5 参兼容构造）；`AuthorizedEsQueryEngine.computeSourceDataVersion` 按 `datasetKey + normSkus + normPlatforms + from + to + METRIC_CONTRACT_VERSION + count + maxDocVer` 生成统一 `sdv-*` 源数据版本，在 `query` 与 `readiness` 两端严格一致，并与 `resultVersion`（结果摘要哈希）分离。<br>2. **AI 版本状态与严格校验**：`MetricModels.MetricSnapshot`、`MetricService` 与 `AiExecutionState` 分别承载 `sourceDataVersion` 与 `resultVersion`；`AnalysisSnapshotStore.saveInternal` 分开落库 `data_version`（源数据版本）与 `result_version`；`AnalysisSnapshotStore.isReusable` 强制要求当前 `dataVersion` 与历史 `snap.getDataVersion()` **均非空且精确相等**。<br>3. **复用前实时探针与失败闭环**：`HarnessAnswerEngine` 通过 `RemoteAnalyticsPort.readiness` 实时探测 `currentDataVersion`；同版本才复用，版本变更/缺失或关闭复用时在预算内重查 Analytics；重查失败返回 `FAILED(ANALYTICS_QUERY_FAILED)`，不回退旧快照。 | `eagle.ai.v2.snapshot-reuse-enabled`（默认 `true`，设 `false` 可一键关闭复用并走全量重查 + G4 验收） |
| **Task 2：新正式报告发布前强制可核验 Analytics 快照** | `AiExecutionKernel` 曾吞掉 `DataSnapshot` 冻结异常；`ReportOnDemandService` 对不带 `ds-*` 的载荷仅跳过租约而不拦截，也未独立核对摘要与范围 | 1. **AI 提交阶段强制冻结**：`AiExecutionKernel.commitOnDemandReportAfterG4` 明确区分 `analysisSnapshotId`（`snap-*`）与 `dataSnapshotId`（`ds-*`）；瞬态错误最多尝试 2 次（复核取消与截止时间），冻结失败或缺少有效 `ds-*` / 摘要时直接以 `SNAPSHOT_FREEZE_FAILED` 收尾，调用 `onDemandReportPort.save` **0 次**。<br>2. **契约与 Report 独立核验**：`ReportContractDtos.OnDemandReportRequest` 新增 `analysisSnapshotId`、`dataVersion`、`resultVersion`、`metricContractVersion`、`fromDate`、`toDate`、`platforms`、`requireAnalyticsSnapshot`（保留 20 参历史兼容构造）；`ReportOnDemandService` 发布前调 `AnalyticsRemoteClient.getSnapshot` 独立核对 `datasetKey`、`skus`、`platforms`、`fromDate/toDate`、`dataVersion`、`metricContractVersion` 与 `contentDigest`；先 Tx A（`PREPARING`）→ `acquireLeaseConfirmed` → Tx B（`PUBLISHED` + 指针 + `Outbox`），并由 `ReportExceptionHandler` 规范映射 400/403/409/503。 | `eagle.ai.v2.on-demand-report-enabled`（默认 `true`，设 `false` 保留问答与历史报告只读兼容） |
| **Task 3：对齐两阶段主控与 G2 单一 `RoutePlan`** | `HarnessAnswerEngine` 原本在 G2 之后再自行构造 `RoutePlan`，Kernel 写报告前又另构一份计划；AgentScope 原生拦截未接入 | 1. **单一 G2 不可变计划贯穿全程**：`RouteScopeGate` 新增 `approvePlan` 与 `upgradePlan`；`AiExecutionKernel.runWork` 在 G2 冻结范围后即签发 `RoutePlan v1`，写入 `AiExecutionState.approvedRoutePlan`、经 `EngineRequest.routePlan` 传入阶段 II，并在按需写入阶段复用同一 `approvedRoutePlan`（未授权写操作返回 `403 WRITE_NOT_AUTHORIZED`），`planVersion` 随 `answer_json`、`scope` 与 `AnalysisSnapshot` 持久化。<br>2. **阶段一隔离锁死**：`HarnessRouteDraftAgent` 同时断言 `context.toolCalls()` 增量 `== 0` 且 `state.attempts()` 增量 `== 0`。<br>3. **AgentScope 2.0.4 原生能力与边界验证**：新增 `G3AgentScopeMiddleware`（实现 `io.agentscope.core.middleware.MiddlewareBase`）挂载至 `MigratedChatAgent.callAgent`（`ReActAgent.builder().middleware(...)`），在 Acting 阶段原生拦截越权角色、非白名单工具、未授权写操作与预算耗尽（返回 `AllToolsDeniedEvent`）。 | `eagle.ai.v2.harness-router-enabled`（阶段一开关）<br>`eagle.ai.v2.harness-enabled` 与 `eagle.ai.v2.harness-canary-percent`（按 `sessionId` 灰度，默认 `100`；原 `V2ReActAnswerEngine` 保留作降级回退） |

---

## 二、AgentScope 2.0.4 能力与保留设计说明

- **实测已验证原生能力（`io.agentscope:agentscope-core:2.0.4`）**：提供 `ReActAgent`、`MiddlewareBase`（`onActing`/`onReasoning`/`onModelCall`）、`ActingInput` / `ToolUseBlock` / `AllToolsDeniedEvent`、`SubAgentTool` / `SubAgentConfig`、`PermissionEngine` 等原语；本轮已通过 `G3AgentScopeMiddleware` 在 Acting 阶段验证越权工具/角色/写权限的原生拦截与 `RoutePlan v1 -> v2` 扩权放行。
- **架构差距与保留策略**：`agentscope-core:2.0.4` 未提供与业务冻结口径（`QueryContext`）、T1 无模型直查、以及多专家跨轮共享 L6 确定性事实黑板直接耦合的现成 `HarnessAgent` 类，且 `MiddlewareBase` 无法单独替代 G2 入参范围审批与确定性预算扣减。因此按计划第 4 节原则：**保留 Java 侧 `RouteScopeGate`（G2）+ `G3ToolSecurityMiddleware` + 确定性 T1/T3 协同主控**，同时叠加 `G3AgentScopeMiddleware` 做模型侧二重防护。

---

## 三、全量自动化测试结果（最终代码版本实测）

| 模块 / 测试集 | 运行数 | 通过 | 失败 | 错误 | 跳过 | 说明 |
|---|---:|---:|---:|---:|---:|---|
| `voicemind-contract` | 6 | 6 | 0 | 0 | 0 | `ContractSecurityAndMqTest` |
| `eagle-mvp` (`backend`) | 855 | 852 | 0 | 0 | 3 | 跳过 3 个环境门禁测试：`SchemaValidateSmokeTest`、`NacosLiveConfigTest`、`AiLiveEvaluationTest` |
| `voicemind-analytics` | 4 | 4 | 0 | 0 | 0 | 含 `query` 与 `readiness` `sdv-*` 源数据版本一致性及平台/计数变更失效校验 |
| `voicemind-gateway` | 2 | 2 | 0 | 0 | 0 | `GatewaySecurityAndRoutingTest` |
| `voicemind-report` | 7 | 7 | 0 | 0 | 0 | 含缺快照/摘要不匹配阻断、租约超时恢复后单次幂等发布与去重 |
| `voicemind-ai` | 4 | 4 | 0 | 0 | 0 | 含版本漂移失效重查、冻结失败 `SNAPSHOT_FREEZE_FAILED` 阻断、`Stage-1` 5 问句行为锁定、`G3AgentScopeMiddleware` 与 `RoutePlan v1->v2` |
| 前端单元测试（`node --test`） | 89 | 89 | 0 | 0 | 0 | 报告规范化、脱敏、导出等全部通过 |

---

## 四、实机 5 微服务与真实模型联调 Trace（经网关 `http://127.0.0.1:8080`）

1. **端到端基础脚本 `./scripts/verify-microservices-e2e.sh`**：全部检查项通过（`ALL MICROSERVICES E2E CHECKS PASSED`）。
2. **真模型 T1 / T2 / T3 问答（`P0001`，`2026-11-01 ~ 2026-11-30`）**：
   - **T1_DIRECT**：`requestId=fix-t1-c4ca9230`，`sessionId=fix-t1-587fc657`，`planVersion=1`，`gatePassed=true`，`modelCalls=1`，`toolCalls=1`，`dataVersion=sdv-8d07cb5a24a24253`，`resultVersion=36553d416e9e7d51`，持久化快照 `snap-150058fe-fc1`（`g4Verified=true`）。
   - **T2_SINGLE_EXPERT**：`requestId=fix-t2-f2df79e0`，`sessionId=fix-t2-4af53bd8`，`planVersion=1`，`gatePassed=true`，`modelCalls=4`，`toolCalls=3`，`dataVersion=sdv-8d07cb5a24a24253`，`resultVersion=36553d416e9e7d51`，持久化快照 `snap-35a3957c-b3e`（`g4Verified=true`）。
   - **T3_MULTI_EXPERT**：`requestId=fix-t3-66b630c2`，`sessionId=fix-t3-6dd6b2bd`，`planVersion=1`，`gatePassed=true`，`modelCalls=4`，`toolCalls=2`，`dataVersion=sdv-8d07cb5a24a24253`，`resultVersion=36553d416e9e7d51`，持久化快照 `snap-ecd63122-a2c`（`g4Verified=true`）。
3. **同会话同版本按需日报复用（`OD1`，复用 T3 快照）**：
   - `requestId=fix-od1-9c12f35a`，`planVersion=1`，`gatePassed=true`，`toolCalls=1`
   - 复用 `analysisSnapshotId=snap-ecd63122-a2c`，透传 `dataVersion=sdv-8d07cb5a24a24253`、`resultVersion=36553d416e9e7d51`
   - 冻结并校验 Analytics `dataSnapshotId=ds-8eb8b70bfcd04621`，发布 `report_version.id=25`（`versionNo=4`）、`analytics_snapshot_lease.id=17`（`ACTIVE`）、`report_outbox.id=11`（`REPORT_PUBLISHED:25`，`SENT`）、站内信 `notify_inbox_message.id=21`。
4. **上游 ES 补数后同会话按需日报重查（`OD2`）**：
   - 向沙箱索引写入临时测试文档 `temp-backfill-20261206`（高 `docVersion`），同会话 `fix-t3-6dd6b2bd` 再次发起按需日报 `requestId=fix-od2-1b93ce5d`：
   - 探针识别版本变更为 `sdv-0571fae1b3c65ed6`，**拒绝复用旧快照**（`analysisSnapshotId=null`），重查工具（`toolCalls=3`）并产出新 `resultVersion=6822c678504bb7f3`；
   - 冻结新 `dataSnapshotId=ds-8e771cb2951948bd`，发布 `report_version.id=26`（`versionNo=5`）、`analytics_snapshot_lease.id=18`（`ACTIVE`）、`report_outbox.id=12`（`REPORT_PUBLISHED:26`，`SENT`）、站内信 `notify_inbox_message.id=23`。
   - 验收后已清理临时 ES 文档，`P0001` 样本数恢复原值 `60`。
5. **自动周报幂等补跑与 RabbitMQ 队列状态**：
   - `POST /api/ai/report-jobs/weekly/catch-up?referenceDate=2026-11-30` 返回既有 `WEEKLY` `jobId=24`（`versionId=21`，`bizDate=2026-11-29`，`status=PUBLISHED`）。
   - RabbitMQ `/voicemind`：`vm.notification.report-published.q` 为 `messages=0, consumers=1`，所有 `.dlq` 与 `.retry.*` 队列为 `0`。
