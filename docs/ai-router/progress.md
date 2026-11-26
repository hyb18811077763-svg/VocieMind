# 路由智能体实施进度（R0～R7）

> 逐项标注真实状态。**没有执行的项目就写未执行**，不以"理论够用"代替验证。

| 项 | 状态 | 说明 |
| --- | --- | --- |
| R0 基线与隔离 | 完成 | 非 Git 仓库，已做时间戳备份；基线测试数实跑记录在 `baseline.md` |
| R1 合同/校验/日期/规则兜底 | 完成 | `RouteModels`、`RoutePlanValidator`、`RuleRouteResolver`、`RouteTextSignals`；`RouterPlanValidationTest` 15 例 |
| R2 无工具 RouterAgent | 完成 | `RouterAgent` 走 AgentScope SDK + `GatedChatModel`，`router-v1` 本地提示词；`RouterAgentFakeModelTest` 4 例证明"请求体带路由任务书、无 tools、只调一次、非法 JSON 不重试、无预算不发请求、取消不发请求" |
| R3 计划约束分析与工具补齐 | 完成 | `RouteExecutionPolicy` 在取数前钉范围；`RouterAnalystFlowTest` 4 例（含"模型想查别的商品→业务查询没发生"、覆盖 PARTIAL、取消事件只一次） |
| R4 澄清/覆盖/前端 | 完成 | `PendingRouteCodec` 复用 `answer_json`，TTL 15 分钟、跨数据集/路由版本失效；`RouteCoverageChecker` 三段判定；前端展示范围、未完成项、待补充信息，非红框 |
| R5 配置/统计/兼容 | 完成（真实 Nacos 演练除外） | 路由与分析共享同一 `AiRunContext` 快照与预算；`routing=false` 时旧行为逐字保留（18082 实测）；run extra 记录 routeDecision/coverage/source/routerVersion |
| R6 专项评测 | 部分完成 | 见 `backend/src/test/resources/ai/routing/routing-cases.json`（40 例）与 `RouterRuleEvaluationTest`（离线 40/40）；**真实模型评测未执行**（需授权付费调用） |
| R7 验收/运行/交付 | 完成（真实模型手工流程除外） | 全量测试、前端 build/测试、打包、隔离端口 18081/18082 手工流程；真实 DeepSeek 路由评测未执行 |

## 未完成与原因

1. **真实路由模型评测**（`EAGLE_ROUTER_LIVE_TEST=true`）：需要用户显式授权付费调用，本次未执行；`RouterAgentFakeModelTest` 只证明协议与预算，不证明真实语义理解准确率。
2. **真实 Nacos V1→V2→坏配置→回滚演练**：无专用 Namespace 与发布授权，沿用 `docs/ai-nacos/integration-report.md` 的"集成待验证"结论。
3. **两商品对比、跨窗口比较、任意计算、业务写操作**：首版明确不支持，返回说明或追问，不是缺陷。

## 首版已知限制

- 一句话最多 3 个任务；超过时校验器要求澄清而不是自行截断。
- 一个连续日期窗；两个不同窗口的并列需求需要拆成两轮。
- 路由提示词固定在类路径，Nacos 只能调分析与报告提示词（不扩 schema）。
- 路由子预算 4000ms 不叠加：路由 + 分析共用同一次 20s 模型 / 25s 整次上限。
