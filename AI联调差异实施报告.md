# VoiceMind V2.1 AI 联调差异实施报告

日期：2026-12-09
依据：`/Users/hanyongbo/Downloads/VoiceMind V2.1 AI 联调差异实施文档.md`
基线：`9084598` + 单体回迁 + AI 泳道/联调/租约/质量修复的工作区改动。

## 1. T1 指标对账（①）

本轮复核了 `RouteScopeGate → LocalAnalyticsPort → QueryService/MetricService → L6FactsAssembler → AnswerGate` 的同一冻结范围链路，并修正了代码层可确认的两处偏差：

- **显式页面范围优先**：问句含「最近7天」但页面锁定 `from/to` 时，按页面范围取数。运行时已确认请求 2026-11-07~2026-11-13，回答范围不再漂移到系统今天往前 7 天。
- **数据状态与正文一致**：T1 正文由 Java 从可信事实组装，可用时带 `N/T`、`N/C` 的分子和分母；数据不可用时明确说明「L6 指标不可用」，不写 0；T 为 0 时区分「无样本，差评率 N/A（分母 0）」。
- 保留 `AnswerGate` 对分子/分母/比率/证据范围的校验；`unknown` 与真零不混用。

真实 ES 未接通，因此本轮无法在本地完成 ES 聚合与看板对账；部署环境需固定 SKU、闭区间、数据集、平台、时区与索引版本后复验正常、有样本真零、分母为零、索引不可用四类样本。

## 2. Harness 预算（②）

- 默认预算从 `max-tool-calls=3 / max-model-calls=4` 调整为 **8 / 10**，模型预算 30s、请求预算 45s；仍在解析器上限（12/16）内，硬上限始终生效。
- 保留既有保留额度机制：Harness 计划保留 1 次工具 + 1 次模型给证据补查/最终汇总；G3 在触及保留线时拒绝非必要工具和新增专家。
- `GatedChatModel` 每次真实模型调用打印 `ai.model call requestId count/max`，用于记录阶段一、主控、专家、汇总的实际扣减；最终终态仍记录 modelCalls/toolCalls。
- 复杂趋势归因在 10 次模型预算内可完成「阶段一 + 主控 + 数据/证据专家 + 汇总」，不再必然卡在 4 次上限。

## 3. 共享补问草案（③）

- `application.yml` 默认 `draft-store` 改为 **redis**；`start-monolith.sh` 显式设置 `VOICEMIND_AI_REDIS_ENABLED=true` 与 `EAGLE_AI_V2_DRAFT_STORE=redis`。
- Redis 不可用时仍按现有逻辑降级 MySQL/内存并暴露降级原因；单实例可用 `EAGLE_AI_V2_DRAFT_STORE=memory`。
- 补问规则补充：
  - 明确问差评率/反馈/评价/口碑/表现/趋势/原因/证据/排行等，但未给商品且不是「整体/全盘/大盘」→ `SKU_MISSING`；
  - 分析类意图既无页面日期、也无问句可解析时间 → `DATE_MISSING`；
  - 用户明确要求全盘时按授权执行；问句具体日期与页面冲突仍 `SCOPE_CONFLICT`。
- 沿用 draftId/version、会话归属、过期草案重新确认；跨副本补参走同一 Redis 草案。

## 4. 验证

- 后端全量：**863 tests，0 failures，0 errors，3 skipped**。
- 关键定向测试：
  - `AiV2ProtocolTest`、`AiV2GatesTest`、`AiV2G4ModelCorrectionTest`；
  - `AiV2DraftScopeTest`、`AiV2RedisDraftStoreTest`；
  - `UnifiedHarnessPlanningTest`、`RouteScopeRangeTest`；
  - `AiV2L6MetricAuthorityTest`、`HarnessT1T2T3AndOnDemandReportTest`。
- 运行态冒烟（H2、ES 未接通）：
  - 显式 T1 请求返回范围 2026-11-07~2026-11-13，正文明确说明 L6 指标不可用及缺失原因，不再返回假 0；
  - 请求受理、SSE 与终态正常，`provider=harness-t1_direct`。
- 构建：`mvn package` 三模块 BUILD SUCCESS。

## 5. 仍需部署环境验收

- 真实 ES：同一范围下 ES 聚合、看板、AI 的差评数/分母/差评率一致；
- 真实 DeepSeek：复杂趋势归因在预算内交付趋势、原因、证据；预算耗尽/索引不可用时部分交付并标注缺项；
- 双副本共享 Redis：A 返回草案、B 补参完成 G2/工具/G4/SSE 终态；
- 记录 HTTP 受理、SSE 首事件、可用终态、失败终态延迟，及模型/工具/委派次数；
- 回归 SSE 断线、取消隔离、租约滚动重启、按需日报/自动周报/Outbox。

## 6. 回退

| 配置 | 作用 |
| --- | --- |
| `EAGLE_AI_V2_DRAFT_STORE=memory` | 回退单实例草稿存储（多副本会 409） |
| `EAGLE_AI_MAX_MODEL_CALLS` / `EAGLE_AI_MAX_TOOL_CALLS` | 恢复上一套已验证预算 |
| `EAGLE_AI_V2_T1_FAST_PATH_ENABLED=false` | 关闭 T1 快路径 |
| `EAGLE_AI_V2_LEGACY_PLANNING_ENABLED=true` | 恢复旧 T2/T3 规划 |
| `VOICEMIND_AI_REDIS_ENABLED=false` | 回到单实例 SSE |

共享草案切换/回退时让旧草案自然过期或有序收敛请求路由，避免在途补问丢失。
