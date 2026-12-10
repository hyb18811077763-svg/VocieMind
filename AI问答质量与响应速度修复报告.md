# VoiceMind V2.1 AI 问答质量与响应速度修复报告

日期：2026-12-09
依据：`/Users/hanyongbo/Downloads/VoiceMind V2.1 AI 问答质量与响应速度修复文档.md`
基线：`9084598` + 模块化单体 + 泳道对齐 + 联调/租约/续期修复的工作区改动。

## 1. 指标与口径对齐（①）

- **显式页面范围优先**：`RouteScopeGate.decide` 在问句是相对时间（最近 7 天/本周）但页面锁定了 `from/to` 时，按用户显式范围取数，不再悄悄换成系统今天往前 7 天。修复前运行时出现「请求 11-07~11-13，回答 12-02~12-08」。
- **区分真零、分母为零、数据不可用**：沿用 `MetricService` 的 `QueryDataStatus` 与 `MetricContract` 四态；`L6FactsAssembler` 在指标不可用时写 `unknown` 并记契约缺项，不填 0。
- **T1 正文由 Java 从可信事实组装**：
  - 可用时输出「评论总数 T、负面 N、差评率 N/T（分母 T）、负面占已确认 N/C（分母 C）」；
  - 数据不可用时明确写「L6 指标不可用，无法给出可对账的分子/分母」并附缺失原因；
  - 不再出现「共 0 条评论」冒充真零；回答体 `answerText/conclusion` 与 narrative 同步。
- **保留 AnswerGate**：未知数字、跨范围证据仍被拒绝；G4 不因 T1 快路径绕过。

## 2. Harness 证据与总结预算（②）

- `ExecutionBudget` 新增 `reservedToolCalls / reservedModelCalls`，G2 对 Harness 计划保留 1 次工具 + 1 次模型额度。
- `G3ToolSecurityMiddleware`：剩余工具额度触及保留线时，非证据/收口工具返回 `TOOL_BUDGET_RESERVED`；证据查询、`finalize_answer`、按需报告写入仍可继续。
- `G3AgentScopeMiddleware`：剩余模型额度触及保留线后拒绝新增 `agent_spawn`（`MODEL_BUDGET_RESERVED`），把额度留给现有专家追问和最终汇总。
- 原总预算硬上限不变；并发专家与工具仍由同一 `AiRunContext` 原子扣减。

## 3. 缺商品/时间时补问（③）

- 明确问差评率/好评率/趋势/原因/证据/排行等指标，但未给商品且问题不是「整体/全盘/大盘」时，G2 返回 `SKU_MISSING` 补问，不再拿全盘数据冒充该商品。
- 「整体/全盘/所有商品」类问题仍允许全盘范围；页面已给日期时按页面范围，问句具体日期与页面冲突仍返回 `SCOPE_CONFLICT`。
- 沿用既有 draftId/version、会话归属、过期草案重新确认链路。

## 4. 明确 T1 确定性快路径（④）

- `HarnessRouteDraftAgent` 新增 T1 快路径：显式 SKU + 锁定日期 + 数据集 + 明确指标问题（差评率/评论量等）且不含原因/趋势/证据等分析诉求时，直接生成 `OVERVIEW` 草案，阶段一模型 0 调用。
- `AiExecutionKernel` 对 `T1_DIRECT` 跳过模型改写纠错，只用确定性纠正和数据库条件终态；数据不可用时确定性降级，不产生模型调用。
- 复杂问题、多候选商品、需要推理的日期仍走原阶段一模型/规则与 Harness。
- 回退开关：`EAGLE_AI_V2_T1_FAST_PATH_ENABLED=false` 关闭快路径，回到阶段一规划。

## 5. SSE 吞吐优化（⑤）

- `RedisStreamAiEventJournal` 订阅读取从「每 300ms 全量扫描整条 Stream」改为按 Redis Stream 记录 ID 增量读取：
  - 首次订阅从头回放；
  - 后续只读上次记录 ID 之后的事件；
  - 对外仍按事件 seq 游标去重，保留 `Last-Event-ID`、终态补发、跨实例续传和过期游标回退。
- 保留 300ms 轮询周期；若真实并发测量显示延迟或 Redis 读取量仍有瓶颈，再调周期/读取策略。

## 6. 验证

- 后端全量：**863 tests，0 failures，0 errors，3 skipped**。
- 新增/更新测试：
  - `UnifiedHarnessPlanningTest`：显式 T1 快路径 0 模型调用、分析问题仍走阶段一、预算保留线；
  - `RouteScopeRangeTest`：显式页面范围优先于「最近7天」、缺商品指标问题返回 `SKU_MISSING`；
  - `AiV2G4ModelCorrectionTest`：纠正用例改为 Harness 路径，T1 不再调用模型改写；
  - 既有 `AiV2GatesTest`、`HarnessT1T2T3AndOnDemandReportTest`、`AiV2L6MetricAuthorityTest` 继续通过。
- 运行态冒烟（H2、ES 未接通）：
  - 显式请求 2026-11-07~2026-11-13，回答范围已按请求显示；
  - 指标不可用时返回「L6 指标不可用…原因：契约缺失…」，不再返回假 0；
  - `provider=harness-t1_direct`。
- 构建：`mvn package` 三模块 BUILD SUCCESS。

## 7. 仍需真实环境验收

- 接入真实 ES 后，同一 SKU/时间/数据集/版本下 AI 与看板 T/C/N、N/T、N/C 对账；
- 真实 DeepSeek 下重跑明确 T1、复杂 Harness、模糊补问样本，记录受理/首事件/终态耗时、模型与工具次数；
- 低预算、证据不可用、并发专家竞争预算；
- 双实例 SSE 增量读取的延迟、Redis 读取量与断线续传；
- 自动周报、按需日报、Outbox/通知回归。

## 8. 回退

| 开关 | 作用 |
| --- | --- |
| `EAGLE_AI_V2_T1_FAST_PATH_ENABLED=false` | 关闭 T1 快路径，恢复阶段一规划 |
| `EAGLE_AI_V2_LEGACY_PLANNING_ENABLED=true` | 恢复旧 T2/T3 规划策略 |
| `EAGLE_AI_V2_COMPACTION_ENABLED=false` / `EAGLE_AI_CONTEXT_SUMMARY_ENABLED=false` | 关闭执行压缩/摘要读取 |
| `VOICEMIND_AI_REDIS_ENABLED=false` | 回到单实例 SSE |

按数据口径 → 预算 → 补问 → T1 快路径顺序灰度；出现口径偏差先停切流并按记录的范围/版本对账。
