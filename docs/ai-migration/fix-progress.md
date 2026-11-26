# AgentScope 迁移缺陷修复进度（F0～F8）

> 记录方式：每项写「实现文件 / 回归测试 / 执行命令 / 结果」。没有真实执行过的项目一律标未验证，
> 不用「建议手工验证」替代结论，也不把只做了结构检查的测试写成业务通过。

## 0. 基线与约束

- 修复前备份：`备份/mvp-agentscope修复前-20261115-163205.tgz`（64M，排除 node_modules/target/logs/backend/data）。
- 项目非 Git 仓库，直接改工作区，未初始化 Git。
- 离线测试只访问本机假模型或内存 H2；真实 DeepSeek 需 `EAGLE_AI_LIVE_TEST=true` 显式开启。
- 密钥只从环境变量读取，本文件与日志不出现明文。

## 1. D1～D8 修复状态

| 编号 | 修复要点 | 实现文件 | 回归测试 | 状态 |
|---|---|---|---|---|
| D1 | 逐句证据、商品/日期/风险/路径/自造数字全部拒绝 | `ai/AiOutputValidator.java`、`AnswerDraft.java`、`AgentScopeAiAnalyzer.java`、`EagleToolBridge.java` | `EvidenceScopeRegressionTest`(12)、`AiOutputValidatorTest`(7) | 已实现/已验证 |
| D2 | SSE 真正接工具事件、取消传播、断线恢复 | `controller/AiConversationController.java`、`EagleToolBridge`、前端 `useAiAssistant.js`/`aiStream.js` | `AiGlobalBudgetTest`、18080 手工验收 | 已实现/部分已验证 |
| D3 | Agent 失败后纯规则，不再二次请求模型 | `AiDemoService.nlAskRuleOnly` + `AiRunCoordinator.execute`、`PlatformAiFacade` | `AiGlobalBudgetTest.aiFailureDegradesOnceAndRuleBranchRunsOnce` | 已实现/已验证（单测） |
| D4 | 唯一并发门控 + 模型/工具上限 | `AiRunCoordinator`、`AiActiveRunRegistry`、`GatedChatModel`、`AiRunContext` | `AiGlobalBudgetTest`(9)、`GatedChatModelTest`(3) | 已实现/已验证 |
| D5 | 最近 10 轮 / 最近 50 条 / 双游标翻页 / 真实数据版本 | `AiConversationService`、两个 Repository | `ConversationHistoryRegressionTest`(8) | 已实现/已验证 |
| D6 | 缓存按 engine/prompt/dataset 三版本匹配 | `AiGenerationVersion`、`AiCacheStore`、三个缓存实体新增可空列 | `CacheVersionRegressionTest`(4) | 已实现/已验证 |
| D7 | 30 case 真正执行业务链路 | `AiOfflineEvaluationTest`（Spring + 隔离夹具） | 见下方实测输出 | 已实现/已验证（规则分支） |
| D8 | 真实计数/usage/分页/统计 | `AiConversationService.finishRun|runs|stats|detail`、`AiRunController` | `RunAccountingRegressionTest`(5) | 已实现/已验证 |

## 2. 关键机制说明

### 2.1 执行上下文与门控

- `AiRunContext`：`System.nanoTime` 计截止（不设 1 秒赠送），`tryStartModelCall()` / `tryStartToolCall()` 原子占名额，
  取消回调 `onCancel` 返回可注销句柄，`snapshot()` 提供真实 modelCalls/toolCalls/toolTrace/usage/elapsed。
- `AiRunCoordinator`：公平 `Semaphore(4)` + 有界等待（16，最多 1000ms）；拿不到名额立即用纯规则兜底；
  用户取消不进入规则分支；AI 分支返回时若已取消，结果作废（不写成功）。
- `GatedChatModel`：包在 AgentScope `Model` 外层（`ChatModelBase.stream` 是 final，不能继承），
  每次 SDK 请求前占用模型预算，第 5 次直接返回错误流，不再发 HTTP；同时按响应 usage 累计 token，缺失计 `usageMissing`。
- `AiActiveRunRegistry`：仅存本进程活动运行；数据库仍是终态与幂等的唯一依据。

### 2.2 终态原子性

- `AiAgentRunRepository.finishIfRunning(...)`：`where state='RUNNING'` 条件更新并返回影响行数。
- `AiConversationService.completeSuccess(...)`：条件更新成功后才写 ASSISTANT 消息；0 行则直接返回 false，
  调用方不再发 `completed`，因此不存在「取消后仍写成功消息」。
- 删除会话先 `registry.cancelSession` 再软删除，避免删除后后台继续写成功。

### 2.3 缓存版本

- `AiGenerationVersion(engineVersion, promptVersion, datasetVersion)`；engine=`agentscope-2.0.4-fix-v2`，prompt=`fix-v2`，
  dataset 取 `dataset.getDatasetVersion()`（真实 `list_version`，不再用日期区间代替）。
- GET 用 `readXxx`：旧行可读、保留原 `generatedAt`；POST refresh=false 用 `readXxxReusable`：三版本全等才复用，
  旧行 null 版本视为不匹配。

## 3. 实测结果（本机，2026-11-15）

```bash
export EAGLE_MAVEN='/Applications/IntelliJ IDEA.app/Contents/plugins/maven-plugin/lib/maven3/bin/mvn'
```

| 命令 | 结果 |
|---|---|
| `-Dtest='EvidenceScopeRegressionTest,AiOutputValidatorTest' test` | 19/19 通过 |
| `-Dtest='AiGlobalBudgetTest,GatedChatModelTest' test` | 12/12 通过 |
| `-Dtest='CacheVersionRegressionTest' test` | 4/4 通过 |
| `-Dtest='ConversationHistoryRegressionTest' test` | 8/8 通过 |
| `-Dtest='RunAccountingRegressionTest' test` | 5/5 通过 |
| `-Dtest='AiOfflineEvaluationTest' test` | 2/2 通过；实测 `executed=36 ruleOk=20 unsupported=4 modelRequests=0` |
| 全量 `mvn test`（含全部新增回归） | **124 例 / 0 失败 / 1 跳过**（跳过项是 live 评测） |
| `mvn -DskipTests package` | jar 96,525,566 bytes |
| `node --test frontend/test/aiStream.test.js` | 4/4 通过 |
| `npm --prefix frontend run build` | 通过（chunk 体积警告，非错误） |

D1 原三条反例（`EvidenceScopeRegressionTest` 覆盖）：

```text
演示护肤精华B差评率{{e1:/today/badRate}}%   → SKU_MISMATCH
2030-01-01差评率{{e1:/today/badRate}}%      → DATE_MISMATCH
不存在证据支持的严重过敏结论                → UNSUPPORTED_CLAIM / NO_EVIDENCE_LINK
```

### 3.1 18080 端到端实测（新 jar，本机假模型）

| 场景 | 观测 |
|---|---|
| 工具链路 | SSE `started → tool_started → tool_finished → completed`（seq 1..5 单调），run: provider=`agent`、modelCalls=2、toolCalls=1、tokens 21/35、elapsed 4.5s |
| 并发/计费 | `/runs/stats` total=1、aiSucceeded=1、usageMissing=0、p95=4528ms |
| 同一 requestId 重放 | 只回放 `completed`，假模型请求数不变 |
| 用户取消 | 事件 `started → cancelled`，state=CANCELLED、modelCalls=1、errorCode=USER_CANCELLED，取消后假模型无新请求 |
| 端口契约 | `AiAnalyzerPort` / `AiAgentPort` 已删除「无 context 默认实现」，生产调用必须显式传 `AiRunContext` |

## 4. 未验证 / 已知限制

1. **真实 DeepSeek 全量 30 case 未执行**：本机未在测试进程内注入 key，`AiLiveEvaluationTest` 默认跳过；
   需要 `EAGLE_AI_LIVE_TEST=true` 且 key 在环境中单独执行，结果须单独记录，不能与离线结果混写。
2. **SDK 取消只保证本地传播**：`awaitModel` 保存 `Disposable` 并在取消时 dispose，
   供应商服务端是否停止计算不可保证；已在执行的只读 JDBC 查询无法强制中止。
3. **模型选择的准确率未被离线测试证明**：离线用例验证的是规则分支行为与评测集形状，
   模型工具选择质量只能由 live 评测评估。
4. **`empty-2`（不存在的商品）**：规则分支退回全盘总览，不陈述该商品的指标；没有返回 UNSUPPORTED。
   这是保守兜底而非伪造：答案中不含该不存在的商品名与指标。
5. **缓存列采用增量 DDL**：三张缓存表新增 `engine_version/prompt_version/dataset_version` 可空列，
   旧行保持 null；H2 自动建表，未对已有库执行手工迁移脚本。
