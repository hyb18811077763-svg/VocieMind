# 路由智能体验证记录（2026-11-15）

> 只写实际执行过的验证。**未执行**的项目在文末单列，不用"应该没问题"代替。

## 1. 改动清单

新增 `backend/src/main/java/com/xiaomi/eagle/ai/routing/`（12 个类）：

| 文件 | 行数 | 职责 |
| --- | --- | --- |
| `RouteModels.java` | 233+ | 不可变合同：Decision / TaskType / ScopeKind / TimeKind / TimeSpec / MissingField / RouteDraft / RouteInput / Scope / RouteTask / RoutePlan / RouteCoverage / TaskCoverage / PendingRoute / RouteSource / RouteView |
| `RouteDraftParser.java` | 227 | 严格 JSON 解析，16KiB 上限，未知字段/重复键/代码围栏一律拒绝 |
| `RouterPromptProvider.java` | 73 | 类路径 `ai/routing/router-v1.txt` + 版本 + SHA-256 |
| `RouteTextSignals.java` | 193 | ISO 日期、相对日期、对比词、越界动作词 |
| `RoutePlanValidator.java` | 429+ | 目录/时间/任务/预算校验，产出 RoutePlan |
| `RuleRouteResolver.java` | 129+ | 规则任务单，与模型同一校验器 |
| `RouterAgent.java` | 257 | ReActAgent 无工具单次请求 + GatedChatModel + 取消 |
| `RouteExecutionPolicy.java` | 131 | 执行前范围闸门，参数注入或拒绝 |
| `RouteCoverageChecker.java` | 120 | 工具成功证据 + 范围一致 + 带 taskId 的 Claim 才 COMPLETED |
| `RoutingService.java` | 185 | 模型优先/规则兜底/合并 pending/阶段事件 |
| `PendingRouteCodec.java` | 137 | 待澄清计划编解码，复用 `answer_json` |

资源：`backend/src/main/resources/ai/routing/router-v1.txt`（41 行）。

接入改动（9 处）：

- `AiProperties.Routing`（`enabled=false`、`budgetMs=4000`）+ `application.yml` `eagle.ai.routing`；
- `AiDemoService`：`routedAsk(...)`、`nlAsk` 6 参重载、`routing.enabled` 分支（关闭时不进新分支）；
- `AgentScopeAiAnalyzer`：`ask(request, ctx, plan)` + `planPrompt(RoutePlan)`；
- `EagleToolBridge`：执行前过 `RouteExecutionPolicy`；证据范围按工具实际参数与 `windowStart/windowEnd` 归一；事件每个工具只发一次；
- `AnswerDraft.Claim.taskIds` + `AiOutputValidator.validateRouted(...)`；
- `AgentAskResponse.taskEvidence`；`NlResponse.route/pendingRoute`；
- `AiConversationService.pendingRoute(conversationId)`（TTL 15 分钟、跨数据集/版本失效）；
- `AiConversationController`：worker 内取澄清、终态事件只发一次、run extra 记录路由元信息；
- 前端 `useAiAssistant.js`（route 透传）、`AssistantMessage.vue`（范围/未完成项/待补充标签，非红框）。

## 2. 自动化验证（实跑）

```
EAGLE_NACOS_ENABLED=false EAGLE_AI_LIVE_TEST=false EAGLE_NACOS_LIVE_TEST=false \
  mvn -B -f backend/pom.xml test
→ Tests run: 186, Failures: 0, Errors: 0, Skipped: 2, BUILD SUCCESS
```

- 跳过 2 例：`AiLiveEvaluationTest`（真实 DeepSeek）、`NacosLiveConfigTest`（真实 Nacos）。
- 新增路由测试 24 例：
  - `RouterPlanValidationTest` 15 例：三任务顺序与 t1/t2/t3、重复任务去重、未知字段/SQL 字段拒绝、代码围栏与尾随文本拒绝、两商品对比→UNSUPPORTED、未知 SKU→追问、品类不扩成全盘、两日期→一个区间、三日期→DATE_AMBIGUOUS、显式区间、本周从周一起、最近 7 天、系统今天无数据→说明可用日期、文本商品覆盖模型候选、SKU 范围排行被拒、业务动作被拒、规则不猜。
  - `RouterAgentFakeModelTest` 4 例：本机假 HTTP 模型断言请求体带 `eagle-router`、**没有 `tools`**、温度 0.0、只调一次、`ctx.modelCalls()==1`；非法 JSON→`ROUTE_INVALID` 且不再问第二次；预算不足→0 请求；已取消→0 请求。
  - `RouterAnalystFlowTest` 4 例：计划范围注入（模型没传 sku 时注入 `演示护肤精华A` 与 11-06~11-12）；越界 SKU → `AiToolService` 从未被调用、证据为空、覆盖 NONE；两任务只答一个→PARTIAL 且未完成项正确；终态 cancelled 只发一次。
  - `RouterRuleEvaluationTest` 1 例：固定 40 例评测集（`backend/src/test/resources/ai/routing/routing-cases.json`，基础 8 / 复合 8 / 商品品类 8 / 日期 8 / 越界 8），离线规则 **40/40** 符合预期合同（决策 23 READY / 10 NEEDS_CLARIFICATION / 7 UNSUPPORTED），逐例核对决策、任务集合与顺序、ScopeKind、SKU/品类、起止日期。
- 前端：`npm run build` 通过；`node --test test/*.mjs test/*.js tests/*.mjs` → 18 例全通过。

> 以上都是**离线**验证：测试只访问本机假模型（`127.0.0.1` 随机端口），不请求真实 DeepSeek，不发布 Nacos 配置。

## 3. 隔离实例手工验证（端口 18081/18082，内存 H2）

启动方式（不覆盖用户 8080 进程、不共用业务库）：

```bash
EAGLE_AI_ROUTING_ENABLED=true EAGLE_AI_BASE_URL=http://127.0.0.1:18190 EAGLE_AI_API_KEY=local-fake \
EAGLE_NACOS_ENABLED=false java -jar backend/target/eagle-mvp-1.0.0.jar --server.port=18081 \
  "--spring.datasource.url=jdbc:h2:mem:routetest;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
```

模型用本机假 HTTP 服务（`127.0.0.1:18190`）扮演"路由返回任务单 → 分析先发 tool_call → 再返回带 taskIds 的草稿"，**没有产生任何付费模型调用**。

| 场景 | 结果 |
| --- | --- |
| 单任务（精华A最近7天趋势） | `status=OK`、`coverage=COMPLETE`、`t1 COMPLETED evidenceIds=[e1]`、SSE 事件 `started→route_started→route_resolved→tool_started→tool_finished→completed` |
| 复合任务（趋势 + 差评原因 + 建议） | 路由给 2 个任务；`t1 COMPLETED`、`t2 NOT_COMPLETED`、`coverage=PARTIAL`，回答开头写明"本次只完成了部分任务，未完成：差评原因" |
| 缺字段追问（帮我看看最近怎么样） | `status=NEEDS_CLARIFICATION`、`missingFields=[SCOPE]`、Java 生成追问并列出可选商品；`pendingRoute` 落库（含 requestId/routerVersion/datasetVersion/createdAt）；SSE 只有 `completed`，没有 `error`；未调用任何工具 |
| 补信息（同会话下一轮"精华A"） | 复用上轮 pending 范围，重新过完整校验，`scope=演示护肤精华A · 2026-11-06~2026-11-12`，工具实际用该范围 |
| 部分失败 | 模型草稿被证据校验拒（`ANALYSIS_UNAVAILABLE`）→ `status=PARTIAL`，只列已完成的只读查询，不编结论 |
| 取消 | `POST .../runs/{id}/cancel` → run `CANCELLED`、`fallbackReason=用户取消`；SSE 只出现**一条** `cancelled`，取消后不再推送 `route_resolved` |
| 刷新/详情 | `GET /api/ai/sessions/{id}`、`GET .../runs/{requestId}` 都能取到同一份 `route` 与 `taskEvidence`；run extra 里有 routeDecision/routeCoverage/routeSource/routerVersion |
| 关闭路由（18082，`EAGLE_AI_ROUTING_ENABLED=false`） | 无 `route_*` 事件、回答无 `route` 字段、`status=OK`，与改造前行为一致 |

## 4. 预算与版本证据

- 路由子预算 4000ms，**不叠加**：模型总截止 20s、整次 25s 上限未改；路由与分析共用一个 `AiRunContext`（模型 4 次 / 工具 3 次上限不变）。
- 假模型实测：单任务复合请求 `modelCalls=3`（路由 1 + 分析 2）、`toolCalls=1`；路由调用确实计入同一请求。
- 提示词版本 `router-v1` + SHA-256 由 `RouterPromptProvider` 计算，随 `route.routerVersion` 展示；不写入 Nacos。
- 配置快照：路由与分析读同一 `ctx.config()`；`routing` 开关**不在** Nacos runtime schema 内。
- 打包：`backend/target/eagle-mvp-1.0.0.jar` = 108,398,951 bytes（本次路由改动后）。

## 5. 未执行（如实标注）

1. **真实 DeepSeek 路由评测**：需 `EAGLE_ROUTER_LIVE_TEST=true` + 付费调用授权，本次未执行。40 例评测集目前只有**离线规则**结果，不能当作真实模型准确率。
2. **真实 Nacos V1→V2→坏配置→回滚演练**：无专用 Namespace 与发布授权，沿用 `docs/ai-nacos/integration-report.md` 的"集成待验证"。
3. **浏览器人工点检**：前端改动通过构建与既有 18 例 Node 测试，未做逐屏点击（本机无可用真实模型，追问/部分完成卡片用真实服务端响应验证到 JSON 层）。
4. **双商品对比、跨窗口比较、Nacos 热更新路由提示词**：首版明确不支持，不是回归缺陷。

## 6. 已知限制与回退

- 关键限制见 `progress.md`；开关与回退步骤见 README「路由智能体（默认关闭）· 回退」。
- 回退只需 `EAGLE_AI_ROUTING_ENABLED=false` 重启，不改库、不删历史字段。
