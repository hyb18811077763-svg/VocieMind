# VoiceMind V2.1 AI 助手泳道对齐改造报告

日期：2026-12-09
依据：`/Users/hanyongbo/Downloads/VoiceMind V2.1 AI 助手泳道对齐改造文档.md`
基线：仓库 HEAD `9084598` + 上一轮模块化单体回迁的工作区改动（347 条状态记录）。本轮在 `backend` 单体内完成，不再引入独立 AI 服务。

## 1. P0 编排：Java 只判定 T1，其余统一 Harness

- `ExecutionMode` 新增 `HARNESS`；`T2_SINGLE_EXPERT / T3_MULTI_EXPERT` 标记为历史兼容值，仍可反序列化、仍可回放，但执行路径统一进入 Harness。
- `RoutePlanPlanner`：
  - 新增 `isDeterministicDirect`：意图=OVERVIEW、问题不含原因/趋势/对比/风险/原话等分析诉求、商品/日期/数据集/QueryContext 全部冻结，才签发 T1；
  - 按需报告签发只读 Harness 计划（DATA + EVIDENCE + ACTION，写权限仍由 G4 后追加）；
  - 其余分析统一签发 `HARNESS`，白名单为数据/证据/巡检三类只读专家与对应工具。
- `HarnessAnswerEngine`：删除 T2/T3 两套提示词与分支，合并为统一 `HARNESS_CONTROLLER_PROMPT`，由主控按问题与中间结果自选专家；历史 T2/T3 计划同样走这一入口。新请求 provider 为 `harness`，T1 仍为 `harness-t1_direct`。
- `G3AgentScopeMiddleware`：移除 T2 单专家专有拦截与“最多委派一次”的迭代限制；仍按 G2 的专家/工具白名单、并发与全局预算硬上限校验每次 `agent_spawn/agent_send`。
- 回退开关：`EAGLE_AI_V2_LEGACY_PLANNING_ENABLED=true` 恢复旧 T2/T3 规划策略（仅用于灰度回退；历史记录读取不受影响）。

## 2. P1 上下文：摘要与执行压缩分开

- 新增 `ai/context`：
  - `AiConversationSummaryEntity / Repository`：会话滚动摘要，字段含覆盖消息 ID、摘要版本、已压缩消息数；并发推进用 `summary_version` 条件 UPDATE。
  - `AiContextAssembler`：按字符/Token 预算组装「历史摘要 + 有界近期原文 + 当前请求 + 待补字段 + 授权边界」；摘要失败保留旧摘要并继续使用近期原文。
  - 摘要写入在每次成功收尾后触发，超过阈值才推进；失败只记日志，不影响回答。
- `ConversationResultSink` 从进程内环形缓冲改为落 `ai_conversation_message`：USER/ASSISTANT 消息持久化，历史读取走 `AiConversationService` 的真实数据，进程重启后追问仍有上下文。
- `HarnessRouteDraftAgent` 删除 1200 字符截断，改用组装后的上下文；阶段一仍禁用工具与专家委派。
- `HarnessRuntimeFactory`：
  - 接入 AgentScope `CompactionConfig` / 内置压缩中间件，可用 `EAGLE_AI_V2_COMPACTION_ENABLED` 开关；
  - 需求理解（阶段一）支持 `EAGLE_AI_V2_DRAFT_MODEL` 单独模型，留空沿用请求快照模型并在日志记录实际模型。
- 新增迁移 SQL：`backend/src/main/resources/db/ai-context-summary-20261209.sql`。

## 3. P1 身份边界

- 访客模式保持原样：`EAGLE_AI_VISITOR` Cookie → ownerHash，提交/状态/取消/SSE 都校验会话归属。
- 新增 `EAGLE_AI_TRUST_IDENTITY_HEADERS`，默认 `false`：只有显式开启才读取入口注入的 `X-Authenticated-User / X-User`，避免任意客户端自称已认证主体。生产由可信网关注入身份时开启，并要求网关剥离浏览器同名头。
- 幂等命名空间仍为 `(ownerHash, requestId)`，单飞 key 为 `(ownerHash, sessionId)`；Cookie 历史会话未做自动认领，保持现有访问方式。

## 4. P1 SSE 跨副本与故障恢复

- `RedisStreamAiEventJournal` 重写订阅路径：
  - 写入端 seq 由 Redis `INCR vm:ai:seq:{requestId}` 原子分配，跨副本单调；
  - 事件写 `vm:ai:stream:{requestId}`，终态用 `vm:ai:term:{requestId}` SETNX 去重；
  - 订阅端不再只挂进程内监听，而是按游标持续轮询同一 Redis Stream；写入在副本 A、连接在副本 B 时 B 也能收到新事件；
  - 回放与实时读取共用一个游标，按对外 seq 去重；Redis 读写异常回退进程内日志，MySQL 终态仍是权威。
- `RedisAiSessionGate` 增加 `renew`（Lua 归属校验 + expire）；执行器领取任务后续租 600s。Redis 不可用时 `acquire` 返回可重试的 503，而不是静默放行或误报 SESSION_BUSY。
- `AiRequestSseSupport` 保持「snapshot → 回放 → 实时」顺序；终态事件缺失时用 MySQL 状态补 synthetic terminal，断线只回收订阅，不触发执行。
- 回退：`VOICEMIND_AI_REDIS_ENABLED=false` 回到单实例进程内路径；先关闭新读取器，再按持久化状态恢复用户结果。

## 5. 验证

`./scripts/verify-monolith.sh` 全量通过：

- 后端：**848 tests，0 failures，0 errors，3 skipped**（新增 `ContextSummaryTest`、`UnifiedHarnessPlanningTest`，并更新旧三模式测试期望）。
- 前端：**69 tests，0 fail**；`vite build` 成功；`mvn package` 三个模块 BUILD SUCCESS。
- 运行态冒烟（H2，8080）：
  - 建会话 → T1 请求 202 → `provider=harness-t1_direct`、`status=OK`；
  - `/api/ai/sessions/{id}/messages` 返回真实 USER/ASSISTANT 两条消息，证明会话桥已落库；
  - 同会话追问进入统一 Harness，模型不可用时按预期返回 `HARNESS_RESULT_INCOMPLETE`，不会伪造结果。
- 定向命令（文档第 6 节）：

```bash
mvn -pl backend -am -Dtest=AiV2GatesTest,HarnessT1T2T3AndOnDemandReportTest,AiV2ProtocolTest,AiV2G4ModelCorrectionTest,AiV2RedisDraftStoreTest,LocalAnalyticsAndOnDemandReportTest,ContextSummaryTest,UnifiedHarnessPlanningTest -Dsurefire.failIfNoSpecifiedTests=false test
mvn -pl backend -am test
```

## 6. 仍需部署环境验收

- 双 backend 副本 + 共享 Redis：提交到 A、订阅到 B，运行中多次断线重连并跨副本；
- 真实模型：T1 查数、单专家分析、跨专家分析，核对工具调用审计与专家自选行为；
- Redis 中断、进程重启、终态写入失败、游标超过保留期；
- 浏览器入口代理的流式转发、心跳、超时与连接回收；
- 按需日报、自动周报、Outbox 通知，以及调度后台不存在定时日报。

## 7. 回退开关

| 开关 | 默认 | 回退作用 |
| --- | --- | --- |
| `EAGLE_AI_V2_LEGACY_PLANNING_ENABLED` | `false` | 恢复旧 T2/T3 规划策略 |
| `EAGLE_AI_V2_COMPACTION_ENABLED` | `true` | 关闭执行期上下文压缩 |
| `EAGLE_AI_CONTEXT_SUMMARY_ENABLED` | `true` | 关闭摘要读取，仅用有界原文 |
| `EAGLE_AI_CONTEXT_SUMMARY_WRITE_ENABLED` | `true` | 停止推进摘要水位 |
| `EAGLE_AI_TRUST_IDENTITY_HEADERS` | `false` | 关闭入口身份头信任 |
| `VOICEMIND_AI_REDIS_ENABLED` | `false`（单体脚本设 true） | 回到单实例进程内 SSE |
