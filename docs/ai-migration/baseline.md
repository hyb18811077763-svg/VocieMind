# AgentScope 迁移基线（2026-11-15）

## 环境
- macOS 15.8.3，JDK 17，Spring Boot 3.5.16，Node（Vite 构建）
- Maven：`/Applications/IntelliJ IDEA.app/Contents/plugins/maven-plugin/lib/maven3/bin/mvn`
- 项目不是 Git 仓库，迁移前已在项目外备份：
  `../备份/mvp-agentscope迁移前-20261115-*.tgz`（排除 node_modules / target / logs）

## 迁移前状态
- 后端 140 个 Java 文件、15 个测试类、71 例测试通过（迁移后 78 例）。
- AI 主链路：Python `eagle-ai`（8100）+ 旧 Java `AiClient` 直接 HTTP 调模型。
- 合同测试：`eagle-ai/tests/test_contract.py`、`tests/test_agent.py` 覆盖 /v1/analyze、/v1/agent/ask、7 工具和数字过滤。
- 旧缓存：`ai_report_cache` / `ai_qa_cache` / `ai_explain_cache`，无实现版本字段。

## Python 测试 → Java 映射
| Python | Java |
|---|---|
| test_contract：分析说明结构/数字过滤 | AiOutputValidatorTest、AiDemoServiceTest、AgentScopeFakeModelTest |
| test_agent：工具选择/最多 3 次/证据合并 | AgentScopeToolCallTest、AiToolServiceTest |
| 无数据/闲聊/越界 | AiOfflineEvaluationTest、RuleAiAnalyzer 兜底 |
| 真实模型效果 | AiLiveEvaluationTest（显式开启，默认跳过） |
