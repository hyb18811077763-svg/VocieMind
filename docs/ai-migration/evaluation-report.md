# 评测报告（修复后，2026-11-15）

## 离线（已执行，真实跑业务链路）

- 评测集：`backend/src/test/resources/ai/evaluation-cases.json`，30 case，固定分布
  总览2/单品3/趋势3/负面3/预警3/排名3/动作3/多轮5/无数据3/闲聊2。
- `AiOfflineEvaluationTest.datasetShapeIsFixed()`：校验数量、分组分布、必填字段、`forbiddenClaims` 非空
  （这是**数据集形状测试**，不代表业务通过）。
- `AiOfflineEvaluationTest.allThirtyCasesExecuteThroughBusinessChain()`：30 case 的 **36 个轮次**全部通过
  `AiDemoService.nlAskRuleOnly` 执行真实 Java 取数 + 模板 + 出口校验，实测输出：

  ```text
  [offline-eval] executed=36 ruleOk=20 unsupported=4 modelRequests=0
  ```

  断言：闲聊/提示词注入必须 UNSUPPORTED；无数据日期不得给 OK（或必须明说「暂无」）；
  不存在的商品不得被陈述其指标；每个 case 的禁止结论词不得出现在答案里；
  并要求 `ruleOk < executed`，防止「全规则答对」冒充模型通过。
- 契约与校验：`AiOutputValidatorTest`(7) + `EvidenceScopeRegressionTest`(12)：
  占位符渲染、自造数字、未知证据、跨商品、未知日期、无引用文字、过敏类无依据描述、动作白名单。
- SDK：`AgentScopeFakeModelTest`（真实 SDK + 本地假模型，URL 与 DeepSeek 格式）、
  `AgentScopeToolCallTest`（模型→Toolkit→Java 工具→证据→校验→响应，并断言 tool_started/tool_finished 与 seq 单调）。

## 真实模型（未执行）

- 条件：`EAGLE_AI_LIVE_TEST=true` + key 在环境变量中（命令里不写明文）。
- `AiLiveEvaluationTest` 仍只覆盖少量 case，作为「真链路是否可用」的探针；**全量 30 case live 评测尚未执行**。
- 因此本报告不声称真实模型效果达到或超过 Python 基线；Python 基线结果未保存（服务已退役）。

## 已用本机假模型验证的端到端行为（18080，独立实例）

| 场景 | 观测 |
|---|---|
| 工具调用链路 | SSE 事件 started→tool_started→tool_finished→completed，seq 1..5 单调；run：provider=agent、modelCalls=2、toolCalls=1、inputTokens=21、outputTokens=35、elapsedMs=4562 |
| 同一 requestId 重放 | 只回放 completed，假模型请求数不变（2→2），不重复计费 |
| 用户取消 | 事件 started→cancelled；state=CANCELLED、modelCalls=1、errorCode=USER_CANCELLED；取消后假模型无新请求 |
| 运行分页/统计 | `/runs?page=0&size=2` total=1；`/runs/stats?days=1` aiSucceeded=1、usageMissing=0 |

## 结论

离线合同、证据归属、工具事件顺序、取消传播、计数与 usage 回填全部有执行证据；
真实模型质量、延迟与 30 case live 覆盖率待有 key 时补测，未验证部分不写成功。
