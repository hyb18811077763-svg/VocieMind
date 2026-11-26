# 验收矩阵（修复后，2026-11-15）

> 本文件替代修复前的同文件内容：删掉「缓存版本隔离未实现」「token 未回填」「取消只改数据库」等已不成立的描述，
> 每项都换成实际测试名与执行结果。未验证项单独放在最后一节，不写成完成。

## 已实现

- JVM 内 AgentScope 2.0.4（`agentscope-core` + `agentscope-extensions-model-openai`），DeepSeekFormatter。
- 唯一执行门控：`AiRunCoordinator`（公平 Semaphore 4 + 有界等待 16 + 最多 1000ms）+ `AiActiveRunRegistry`（本进程活动运行）。
- 每请求一个 `AiRunContext`：`tryStartModelCall()` 4 次上限、`tryStartToolCall()` 3 次上限、取消回调、真实 snapshot。
- 模型次数在 HTTP 之前拦截：`GatedChatModel implements Model`（`ChatModelBase.stream` 是 final，不能继承覆盖）。
- 证据校验逐句执行：`AiOutputValidator.ValidationScope`（商品别名/允许日期/风险下限）+ `FABRICATED_NUMBER`；
  未知证据、跨商品、未知日期、无引用文字、自造数字整条拒绝。
- 降级只降一次：AI 分支抛错后只执行一次 `ruleWork`；用户取消不进入规则分支。
- SSE：started / tool_started / tool_finished / completed / cancelled / failed，seq 由 context 唯一递增；
  取消优先落库，完成后才发 completed；新增 `GET /runs/{requestId}` 与 `POST /runs/{requestId}/cancel`。
- 历史：最近 10 轮 / 最近 50 条，`(createdAt,id)` 双游标翻页；数据集版本变化后仍可查看，续聊 409。
- 缓存：`AiGenerationVersion(engine,prompt,dataset)`；GET 旧行可读，POST refresh=false 三版本全等才复用。
- 运行记录：真实 modelCalls/toolCalls/toolTrace/usage；`usageMissing>0 && tokens==0` 落 null，不写假 0；
  分页 `total` 来自数据库 count。
- Python 退役：`eagle-ai/`、旧 Java 客户端与内部 HTTP 工具端点已删除，运行时不依赖 Python。

## 已验证（本机真实执行）

| 项 | 命令/方式 | 结果 |
|---|---|---|
| 后端全量测试 | `EAGLE_AI_LIVE_TEST=false "$EAGLE_MAVEN" -B -f backend/pom.xml test` | 124 例 / 0 失败 / 1 跳过（live） |
| 前端解析测试 | `node --test frontend/test/aiStream.test.js` | 5/5 通过（新增 cancelled 终态） |
| 前端构建 | `npm --prefix frontend run build` | 退出 0 |
| D1 三条反例 | `EvidenceScopeRegressionTest` | 全部拒绝：SKU_MISMATCH / DATE_MISMATCH / UNSUPPORTED_CLAIM |
| 合法回答 | `EvidenceScopeRegressionTest`、`AiOutputValidatorTest` | 单品/总览/趋势/排名通过，占位符渲染正确 |
| 全局预算 | `AiGlobalBudgetTest` | 4 并发上限、16 等待、>1s 兜底、取消不降级、许可归还 |
| 模型次数 | `GatedChatModelTest` | 第 5 次不发 HTTP（假模型请求数仍 4），usage 回填 |
| 工具次数 | `AgentScopeToolCallTest` | 事件 started→tool_finished 顺序、seq 严格递增、toolCalls=1、modelCalls≥1 |
| 纯规则兜底 | `AiGlobalBudgetTest` + 18080 实测 | 假模型只收到 1 次请求即回落 rule |
| 取消 | 18080 + 本机假模型（延迟 4s） | 事件 started→cancelled；state=CANCELLED；modelCalls=1；errorCode=USER_CANCELLED；取消后假模型无新请求（received 2→3） |
| 运行查询 | 18080 `GET /sessions/{id}/runs/{requestId}` | 返回 state/provider/计数；跨会话 404 |
| 历史/分页 | `ConversationHistoryRegressionTest` | 11 轮取最近 10 轮、失败轮不配对、>50 条翻页不重漏 |
| 缓存版本 | `CacheVersionRegressionTest` | 旧行 GET 可读、三版本不匹配重生成、refresh 强制 |
| 30 case 业务执行 | `AiOfflineEvaluationTest` | 36 轮全部走 Java 取数+模板+校验；`ruleOk=20 unsupported=4 modelRequests=0` |

## 真实模型

- 修复前 8080 实测两项成功（5.87s / 8.06s），可作为 AgentScope 真链路存在的证据。
- 修复后**未重跑真实模型**：本轮测试路径全部使用本机假模型与无 key 实例，避免把未执行的 live 结果写成通过。
- 全量 30 case live 评测需 `EAGLE_AI_LIVE_TEST=true` 且 key 在环境变量中，结果需单独记录；Python 基线未留存，不声称优于原实现。

## 已知限制（代码层面确认，不是猜测）

- **取消只保证本地传播**：`awaitModel` 持有 `Disposable`，取消时 dispose 订阅；已完成订阅的供应商 HTTP 是否停止计算不可保证。
- **JDBC 不可强杀**：已在执行的只读查询没有中断手段，取消后不再启动后续工具，但线程会自然结束。
- **`GatedChatModel` 只是 Model 装饰器**：模型调用次数按 SDK 真实请求计数，不替换 `maxIters`。
- **规则分支对「不存在的商品」退回全盘总览**（`empty-2`）：答案不含该商品的任何指标，属保守兜底而非伪造；
  未返回 UNSUPPORTED，已在 `fix-progress.md` 记录。
- **缓存三列采用可空增量列**：旧行为 null，H2 自动建表；未对已有库执行手工迁移脚本。
