# 美妆 MVP · AI 工具调用改造说明（0.4.0）

按 `Downloads/美妆MVP-AI工具调用改造实施文档.md` 实现，范围只到该文档：**自然语言提问从「Java 先规则分类」升级为「模型先选工具、Java 只读取数」**，规则链路完整保留为兜底。前端合同没动，仍只调 `POST /api/ai/nl/ask { text, date }`。

## 备份

改代码前备份：`采集页面修改前备份/ai-agent-20261113-193119`（backend `ai/`、`controller/AiDemoController.java`、`platform/PlatformProperties.java`、`platform/ai/`、`application.yml`、`test/ai/`，eagle-ai `app.py`/`tests`/`README.md`，前端 3 个助手文件）。

## 全链路

```
全站助手 POST /api/ai/nl/ask {text,date}        ← 前端合同不变
   ├─ EAGLE_AI_AGENT_ENABLED=true
   │    Java → POST /v1/agent/ask（原话 + 基准日 + 数据区间 + 商品清单/别名）
   │            DeepSeek function calling（最多 3 次工具）
   │            → POST /api/ai/tools/{name}（本机回环 + X-Eagle-Internal-Token）
   │            → allowed_numbers 过滤 → AgentAskResponse
   │    Java 再次 scrub → NlResponse(provider=agent)
   └─ 关闭 / 超时 / 校验失败 / 闲聊
        回退 AiIntentResolver + /v1/analyze → NlResponse(provider=rule)
```

## 新增与修改

Java（`backend/src/main/java/com/xiaomi/eagle/`）：

| 文件 | 作用 |
| --- | --- |
| `ai/AiQueryParser.java` | 日期 / 商品 / 品类解析与区间校验；规则链路与工具接口唯一口径 |
| `ai/AiToolService.java` | 六个只读工具取数；`sortForMetric()` 单独抽出便于钉死排序 |
| `controller/AiToolController.java` | `POST /api/ai/tools/{toolName}`，标注内部接口 |
| `ai/AiToolAuthInterceptor.java` + `config/AiToolWebConfig.java` | 仅 `/api/ai/tools/**`：本机回环 + 令牌常量时间比较；令牌为空 503 |
| `platform/ai/AgentAskRequest.java` / `AgentAskResponse.java` | Java ↔ Python 新合同 |
| `ai/AiDemoService.java` | `nlAsk` agent 优先 + `agentAsk()`；数字白名单兼容字符串计数与文本内数字；`alertFacts` 补 `id`/`message` |
| `ai/AiDemoModels.java` | `NlResponse` 新增 `explanationProvider` / `toolCalls` / `suggestedQuestions`，`provider` 语义改为 `agent`/`rule` |
| `platform/ai/PythonAiAnalyzerClient.java`、`PlatformAiFacade.java`、`PlatformProperties.java`、`application.yml` | `agentAsk` 调用、独立 25s 超时、四个新配置 |

Python（`eagle-ai/`）：

- `agent.py`（新增）：6 个工具 schema、系统提示词、工具循环（3 次上限 / 20s 预算）、`facts_union` + `allowed_numbers` 过滤、UNSUPPORTED 三条引导。工具回传时清掉 `index` 等字段（否则 DeepSeek 400）；每个 `tool_call_id` 必须有 tool 回复，超限的也要回一条「次数已用完」。
- `app.py`：`/v1/agent/ask` 路由、`/health` 增加 `agentEnabled`/`javaBaseUrl`、版本 0.4.0、`_chat_url()` 不再读 `EAGLE_PYTHON_AI_BASE_URL`、`invoke_chat` 支持 `tools`。
- `tests/test_agent.py`（新增 4 例）：工具往返、75.00% 编造数字被拦、闲聊 3 条引导、没调工具给结论即 UNAVAILABLE。

前端（合同不变的最小改动）：

- `useAiAssistant.js`：历史条目增加 `toolCalls` / `suggestedQuestions`。
- `AiAssistantPanel.vue`：`provider` 展示为「工具调用 / 规则意图」；`status=UNSUPPORTED` 不画成分析成功，改为 3 个可点击引导，点击即作为下一次 `text` 发送。

## 开关与环境变量

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `EAGLE_AI_AGENT_ENABLED` | `false` | 打开才走工具调用；关闭时行为与改前一致 |
| `EAGLE_AI_INTERNAL_TOKEN` | 空 | Java 与 Python 必须同值；空则工具接口 503、agent 直接 UNAVAILABLE |
| `EAGLE_PYTHON_AI_AGENT_PATH` | `/v1/agent/ask` | — |
| `EAGLE_AI_AGENT_TIMEOUT_MS` | `25000` | Java 侧 agent 超时（Python 内部预算 20s） |
| `EAGLE_JAVA_BASE_URL`（Python） | `http://127.0.0.1:8080` | 工具接口基址 |
| `EAGLE_AI_AGENT_MAX_TOOL_CALLS` / `EAGLE_AI_AGENT_TIMEOUT`（Python） | `3` / `20` | 次数与总预算 |

令牌只从环境变量读，不进仓库、日志、响应；演示时本机可从 `openssl rand -hex 24` 生成后同时注入两个进程。

## 验收结果（date=2026-11-12）

| 项 | 结果 |
| --- | --- |
| `get_sku_ranking` 合法请求 | 第 1 名演示护肤精华A，30 / 9 / 3 / 18，差评率 60.0，PSI -33.33，alertCount 1 |
| 无令牌 / 错令牌 | 403 / 403 |
| `metric=foo` | 400「不支持的 metric「foo」…」 |
| `date=2025-01-01` | 400「超出数据集区间 2026-10-15 ~ 2026-11-13」 |
| `sku=精华Z` / 缺 `sku` / 起止倒置 | 400「未找到商品」/「sku 不能为空」/「开始日期不能晚于结束日期」 |
| 其余 5 个工具 | 各 1 次 200，字段齐全 |
| `get_alerts` 不写库 | 调用前后 `/api/alerts/records` 总数不变（1 → 1），空窗口返回 `alertCount=0`、`alerts=[]` |
| 「今天什么商品问题比较严重」 | `provider=agent`、`status=OK`、toolCalls 含 `get_sku_ranking`，metrics 30 / 18 / 60.0 / -33.33 |
| 「精华A今天怎么样」 | `provider=agent`、`status=OK`，走 `get_sku_status`（+`get_alerts`），同样数字 |
| 「最近差评是不是在上升」 | `provider=agent`，走 `get_trend` |
| 「口红差评在抱怨什么」/「11-12 预警该怎么跟」 | `provider=agent`，走 `get_negative_reasons` / `get_alerts` |
| 「随便聊聊天」 | `status=UNSUPPORTED`，无统计数字，3 条引导与文档一致 |
| 关掉 `EAGLE_AI_AGENT_ENABLED` | 「精华A今天怎么样」`provider=rule`，仍答 30 / 18 / 60% / -33.33；闲聊同样给 3 条引导 |
| 前端 | 面板显示「工具调用」标签、3 条要点、指标 chips、原话；拒答时 3 个按钮可点，点击后正常出答案 |
| 前端网络 | 只出现 `/api/ai/nl/ask`，无 `/api/ai/tools/*` |
| 回归 | `/api/ai/reports`（首页只读缓存）、`/api/ai/reports/generate`、`/api/ai/qa/ask Q1` 均 200 |
| 单测 | backend 47 例全绿（新增 `AiQueryParserTest`、`AiToolServiceTest`）；`eagle-ai` 16 例全绿 |

## 已知限制

- `points` 偶尔 2 条：模型自写句子含工具外的计算值会被整句丢弃，属于「宁缺不错」；`headline` 已改成提示词要求不带数字，避免整条被过滤空。
- 本地只有 1 条预警记录（NEW），`RESOLVED` 文案没有真实样本可验；代码与提示词都按「原样保留状态」处理。
- 工具结果未做短缓存（文档 P2 项，未做）。
