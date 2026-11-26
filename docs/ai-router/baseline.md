# 路由智能体 R0 基线（2026-11-15）

> 本文件记录**改造前**的现状与接入范围，用于对照，不代表功能已完成。基线测试数来自本次实际重跑，不沿用历史日志里的旧结论。

## 1. 仓库与备份

- 工程：`/Users/hanyongbo/就业项目/mvp`，**不是 Git 仓库**（`git status` 报 not a repository），未初始化、未推送。
- 改造前源码备份：`备份/mvp-router前-20261115-201243.tgz`（9.0M / 479 entries），排除 `data/`、`.env`、密钥、`node_modules`、`target`。
- 更早的 Nacos 前备份：`备份/mvp-nacos前-20261115-194135.tgz`（8.9M）。

## 2. 改造前的调用图（自然语言问答）

```text
POST /api/ai/sessions/{id}/messages/stream        （SSE，会话入口）
  → AiConversationController
      鉴权 owner(cookie EAGLE_AI_VISITOR) / 幂等 requestId / 会话 busy
      → 捕获同一份配置快照 AiConfigSnapshot、业务基准日、AiRunContext（20s 模型 / 25s 整次）
      → AiRunCoordinator.execute(并发 4、队列 16、等待 1000ms)
      → AiDemoService.nlAsk(text, date, context, history, ctx)
          → 模型可用？AiAgentPort(AgentScopeAiAnalyzer).ask(request, ctx)
                → ReActAgent(eagle-analyst, 7 只读工具, maxIters)
                → GatedChatModel（HTTP 前计数，第 5 次拒绝）
                → EagleToolBridge（预算 / 证据 / 事件）→ AiToolService → AiFactsService
                → AnswerDraft 解析 → AiOutputValidator 逐句证据校验 → 渲染 NlResponse
          → 模型不可用/校验失败：RuleAiAnalyzer 规则回答
      → 落会话消息 / ai_agent_run 终态 / SSE completed
POST /api/ai/nl/ask                                （无会话兼容入口，同样走 nlAsk）
```

固定入口（日报/周报按钮、固定分析说明、预置 QA）**不经过**自然语言问答链路，本次也不改。

## 3. 改造前基线（实跑）

- 后端全量：`mvn -B -f backend/pom.xml test` → **162 例 / 0 失败 / 0 错误 / 2 跳过 / BUILD SUCCESS**。
  - 跳过：`AiLiveEvaluationTest`（需 `EAGLE_AI_LIVE_TEST=true`）、`NacosLiveConfigTest`（需 `EAGLE_NACOS_LIVE_TEST=true`）。
- 前端：`node --test test/*.mjs test/*.js tests/*.mjs` → 18 例通过；`npm run build` 通过。
- 打包：`backend/target/eagle-mvp-1.0.0.jar` = 107,433,532 bytes。
- 端口：`8080=1`（用户自己的旧 jar 进程，本次未触碰）；`18080=0`、`19099=0`；`8100` 无 LISTEN。

## 4. 本次接入范围

| 接入 | 说明 |
| --- | --- |
| `AiDemoService.nlAsk(...)` 6 参重载 | 会话入口与无会话入口都经过这里，路由只挂在这一层 |
| `AiConversationController.execute(...)` | 在 worker 内取 `pendingRoute`、执行路由、落终态、发 SSE |
| `AgentScopeAiAnalyzer.ask(req, ctx, plan)` | 新增带计划重载；旧 `ask(req, ctx)` 完全保留 |
| `EagleToolBridge` | 新增执行前范围闸门 |
| `AiToolService` 的 7 个只读工具 | 参数与返回保持只读口径，未新增写接口 |
| `AiConversationService` | 复用 `answer_json` 存路由元信息与待澄清计划，未新建表 |

暂不接入（保持既有行为）：

- 日报/周报按钮、固定分析说明、预置 QA 等固定任务入口；
- `/api/platform/**` 其它只读统计接口；
- 报告/QA/解释缓存链路（自然语言链路本身没有结果缓存）。

## 5. 基线里已经存在的问题（本次只修与路由相关部分）

- `EagleToolBridge` 同一工具事件可能重复 emit：本次改为"每个工具开始/结束各一次"，并由新测试盯住。
- 自然语言入口用的是无 context 的 `agentEnabled` 判断：本次改为 `agentEnabled(ctx)`，避免 Nacos 热切后上下游不一致。
- 工具底层支持 `category`，但桥接参数曾缺失：本次补齐并通过校验器约束。
