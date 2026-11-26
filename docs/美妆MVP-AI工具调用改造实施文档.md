# 美妆 MVP · AI 工具调用改造实施文档

面向接手实现的编码 AI / 开发者。按本文改代码即可，不要自行扩大范围。

**目标**：自然语言提问改成「先走模型，模型需要什么数据再调用工具，由 Java 只读取数」。解决「今天什么商品问题比较严重」这类现有规则意图识别不了的问题，同时守住「数字只能来自 Java 统计接口、Python 不连库」。

**与已有文档的衔接**：`docs/美妆MVP-全站分析助手实施文档.md` 规定全站助手前端**只走** `POST /api/ai/nl/ask`。本文不改这条前端合同。助手面板、本机历史、快捷提示、不跟看板筛选、不做流式 / 多轮上下文 / 登录 / 后端历史，全部沿用该文档。本轮主工作在 Java 与 `eagle-ai`。

**确认前不要改代码。** 改之前必须先按第 12 节备份。每个接口写完就地测试并在提交说明里报告结果。代码必须带中文注释，说明「为什么」而不是复述方法名。

---

## 0. 一句话全流程

用户在全站助手里提问 → 前端仍然只调 `POST /api/ai/nl/ask { text, date }` → 开关打开时，Java **不再先用规则猜意图**，而是把原话、默认日期、数据区间、商品清单转给 eagle-ai 新接口 `POST /v1/agent/ask` → DeepSeek 通过 function calling 选择工具 → eagle-ai 用 HTTP + 内部令牌调用 Java 只读接口 `/api/ai/tools/*` 取数（前端不直调）→ 结果回给模型，最多 3 次工具调用、总超时约 20 秒 → 模型作答 → Java 用全部工具结果做数字白名单校验，组装现有 `NlResponse` 返回。模型未开、超时或出错时，回退现有 `AiIntentResolver` 规则链路，保证演示不挂。

```
全站分析助手
    └─ POST /api/ai/nl/ask   { text, date }     ← 前端合同不变
           ├─ [EAGLE_AI_AGENT_ENABLED=true]
           │     Java 转发 POST /v1/agent/ask（原话 + 日期 + 区间 + 商品清单）
           │           DeepSeek function calling
           │                 └─ HTTP GET/POST /api/ai/tools/*（只读，本机 + 内部令牌）
           │                       Java 校验参数并取数，不让 Python 连库
           │           数字校验 → NlResponse（provider=agent）
           └─ [开关关闭 / 模型不可用 / 超时 / 失败]
                 回退 AiIntentResolver + 现有取数 + /v1/analyze
                 NlResponse（provider=rule）
```

---

## 1. 目标与边界

### 1.1 要解决的问题

现有链路是「Java 规则分类 → Java 取数 → 模型只解释」。`AiIntentResolver` 只有五类意图：`OVERVIEW` / `SKU_STATUS` / `TREND` / `NEGATIVE_REASON` / `ALERT_FOLLOW`。识别不了就抛 `BusinessException`，文案为「目前只支持查看总览、某一商品、趋势变化、差评原因、预警跟进」，**原句不会送到模型**。

「今天什么商品问题比较严重」同时踩中两个缺口：

- 没有点名商品，也不含「哪个商品 / 怎么样 / 差评 / 预警 / 总览」等现有关键词（`SKU_HINTS` 里是「哪个商品」，没有「什么商品」）；
- 即使勉强进了 `SKU_STATUS` 且未匹配商品，现有逻辑是用 `buildFacts` + `pickPriority` 给出「优先商品」，而 `StatisticsService.skuRanking` / `toRank` 默认按 **PSI 从高到低**（越好越靠前），并不能直接回答「问题最严重」。

所以要补的不是再堆关键词，而是让模型自己决定调哪个只读工具。

### 1.2 必须做到

- 前端继续只调 `POST /api/ai/nl/ask`，body 仍是 `{ text, date }`。
- Python（`eagle-ai`）**禁止连库**，没有 JDBC/SQL/ORM，不配置库密码。所有数字来自 Java 工具接口。
- 回答里出现的数字必须能在**本轮全部工具返回**里找到（沿用 `allowed_numbers` / Java `scrub`）。校验失败则回退模板或规则链路，禁止把编造数字给前端。
- 每个问题最多 **3 次**工具调用，agent 总超时约 **20 秒**。
- 工具全部只读。日期必须落在数据集区间内，商品必须能解析到现存 SKU，枚举值非法直接拒绝。
- 模型未开、超时、HTTP 失败、输出校验失败时，回退现有规则链路，演示不能挂。
- 闲聊（如「随便聊聊天」）必须拒答，并返回 3 个可点击引导问题。
- 相对日期：「今天 / 昨天 / 本周（含最近、这一周、近 7 天）」必须按第 5 节解析；「今天」= 请求里的 `date`，缺省则为 `dataset.defaultScanDate`。

### 1.3 明确不要做

- 不要改前端主合同，不要让助手直打 `8100` 或 `/api/ai/tools/*`。
- 不要做流式（SSE / WebSocket）、多轮上下文（把上一轮回答再发给模型）、登录、后端历史库。本机 `localStorage` 历史保持现状。
- 不要删除 `POST /api/ai/qa/ask`、简报 `POST /api/ai/reports/generate` 或现有 `/v1/analyze`。
- 不要让工具接口调用 `AlertService.scan()`（现有 `ALERT_FOLLOW` 规则分支在没有预警记录时会扫一次，那是写操作；新工具禁止模仿）。
- 不要把看板 / 分析页当前筛选自动带进提问。
- 不要引入新的模型供应商或换掉 `deepseek-chat`。
- 不要把密钥写入仓库、日志或接口响应。

---

## 2. 现状（已对照真实代码，不要推倒重来）

环境与栈：本机仓库 `mvp/`。backend 为 Spring Boot **3.5.16** / JDK 17，包名 `com.xiaomi.eagle`，主库 H2（`jdbc:h2:file:./data/eagle-beauty`），端口 **8080**。eagle-ai 为 Python FastAPI，`APP_VERSION = "0.3.0"`（注意 `app.py` 文件头注释仍写着 0.2.0，改文件时一并改掉），默认 `127.0.0.1:8100`。

数据（`backend/src/main/resources/demo/beauty/数据清单.json` + `维度快照.json`）：5400 条评论、6 个商品、3 个品类（护肤精华 / 粉底液 / 口红），区间 **2026-10-15 ~ 2026-11-13**。`BeautyDemoDatasetService.defaultScanDate` 取「不晚于上海昨天的最后一个有数据日」；在 2026-11-13 当天，默认扫描日是 **2026-11-12**。PSI 口径在 `com.xiaomi.eagle.common.Metrics.psi`：\(\text{PSI}=(好评-差评)/(好评+差评)\times 100\)，中评不进分母，展示两位 HALF_UP。演示护肤精华A 在 11-11 / 11-12 / 11-13 每天 30 条、18 条差评，11-12 差评率 60%、PSI ≈ -33.33。

**商品名注意**：导入时 `BeautyDemoImportService` 把 `Product.title` 和 `Product.sku` 都写成中文名（如「演示护肤精华A」），`externalSkuId` 才是 `beauty-demo-0-a`。`AiIntentResolver` 的别名是：全名、去掉「演示」、再去掉「护肤」（得到「精华A」）、以及 `sku`。工具解析商品必须走同一套规则，并额外认 `externalSkuId`。单测 `AiIntentResolverTest` 里把 `sku` 写成了 `beauty-demo-0-a`，与生产导入不一致，不要照抄到工具实现里。

六个商品：演示护肤精华A / 演示护肤精华B / 演示粉底液A / 演示粉底液B / 演示口红A / 演示口红B。

### 2.1 现有提问链路（规则意图）

| 环节 | 真实位置 | 现状 |
| --- | --- | --- |
| 前端合同 | `frontend/src/api/index.js` 的 `aiApi.nlAsk`；面板在 `AiAssistantPanel.vue`、`useAiAssistant.js` | **已经接好** `POST /api/ai/nl/ask`，超时 90 秒，失败不自动 toast。本轮不要改 URL。 |
| 入口 | `controller/AiDemoController.nlAsk` → `AiDemoService.nlAsk(String text, LocalDate date)` | `text` 为空抛业务异常；`date` 空则 `resolveQaDay` 回落到 `defaultScanDate`。**不落 H2 缓存**。 |
| 意图 | `ai/AiIntentResolver.resolve` / `forQuestion` | 五类规则意图；识别不了抛 `BusinessException`。已能解析 ISO 日期、`M-D` / `M月D日`、**昨天**、**本周/最近/这一周/近 7**。没有单独识别「今天」这个词，没写日期时默认就是 `day`。 |
| 取数 | `AiDemoService.nlAsk` 的 `switch (resolution.intent())` | 复用 `StatisticsService.overview` / `trend` / `skuRanking` / `focusPoints`，`CommentService.page`，`AlertService.records`（预警分支必要时会 `scan`）。私有方法：`buildFacts`、`skuStats`、`negativeTags`、`alertsCovering`、`quotes`、`metricMap`、`isDispersion`、`pickPriority`。 |
| 解释 | `AiDemoService.narrate` → `PlatformAiFacade.analyze` → `PythonAiAnalyzerClient.analyze` | 当 `eagle.platform.ai.reports-via-port=true` **或** `provider=python` 时，NL 入口就会走端口（不是只看 `reports-via-port`）。请求合同是 `platform.ai.AnalyzeRequest`（taskType / intent / utterance / scope / facts / instruction），打 `POST {pythonBaseUrl}{pythonAnalyzePath}`，默认 `http://127.0.0.1:8100/v1/analyze`。Java 侧超时目前写死 **10000 ms**。 |
| 模型 | `eagle-ai/app.py` 的 `call_model` / `invoke_chat` / `template_analysis` | DeepSeek Chat Completions，模型名默认 `deepseek-chat`。开关 `EAGLE_PYTHON_AI_USE_MODEL=1` 且配置 `DEEPSEEK_API_KEY`（或 `EAGLE_PYTHON_AI_API_KEY`）才打模型。`filter_sentences` + `allowed_numbers` 校验数字，失败回退模板。SSL 优先 `/etc/ssl/cert.pem`。当前 `invoke_chat` **没有** tools / function calling。 |
| 响应 | `AiDemoModels.NlResponse` | 已有 `intent`、`utterance`、`headline`、`points`、`answerText`、`metrics`、`quotes`、`sources`、`status`（`OK` / `NO_DATA` / `MODEL_UNAVAILABLE`）、`provider`（现为 `python` / `java`）、`disclaimer`、`skuName`、`windowStart` / `windowEnd`、`alertStatus`、`tagDispersion` 等。尚无 `toolCalls`、`suggestedQuestions`。 |
| 错误 | `controller/RequestErrors` + `common.BusinessException` | 业务异常返回 HTTP 状态（默认 400）+ `{ code, message, data }`。仓库**没有** Spring Security，`WebConfig` 对 `/api/**` CORS 放行 `*`。因此工具接口绝不能「只靠前端不调用」来保密。 |

Java 启动演示环境变量（保持现状，另加第 10 节新开关）：

- `EAGLE_PLATFORM_AI_PROVIDER=python`
- `EAGLE_PYTHON_AI_BASE_URL=http://127.0.0.1:8100`
- `EAGLE_PLATFORM_AI_REPORTS_VIA_PORT=true`

### 2.2 必须避开的两个实现陷阱

1. **不要把 `EAGLE_PYTHON_AI_BASE_URL` 当作 DeepSeek 地址。** `app.py` 的 `_chat_url()` 目前优先读这个变量。它在 Java 侧的含义是「Python 服务地址」（`http://127.0.0.1:8100`）。若 Java 与 Python 共享同一环境，模型请求会打到 eagle-ai 自己。本轮改 `_chat_url()`：只使用 `DEEPSEEK_BASE_URL` 或 `EAGLE_PYTHON_AI_MODEL_BASE_URL`，默认 `https://api.deepseek.com/v1/chat/completions`。Python 调 Java 工具改用新变量 `EAGLE_JAVA_BASE_URL`（默认 `http://127.0.0.1:8080`）。
2. **Java 调 Python 的 10 秒超时不够 agent 用。** 现有 `eagle.platform.ai.timeout-ms` 为 10000，而 Python 单次模型超时默认 20 秒。`/v1/analyze` 可维持 10 秒；`/v1/agent/ask` 必须用单独的 `agent-timeout-ms`，建议 **25000**，略大于 agent 内部 20 秒预算。

---

## 3. 时序

```mermaid
sequenceDiagram
    autonumber
    actor User as 用户
    participant FE as 全站助手前端
    participant Java as Java /api/ai/nl/ask
    participant Py as eagle-ai /v1/agent/ask
    participant DS as DeepSeek
    participant Tool as Java /api/ai/tools/*

    User->>FE: 输入问题（可含今天/昨天/本周）
    FE->>Java: POST /api/ai/nl/ask {text, date}
    alt EAGLE_AI_AGENT_ENABLED=false 或模型未就绪
        Java->>Java: 回退 AiIntentResolver + 现有取数
        Java->>Py: POST /v1/analyze（facts 已算好）
        Py-->>Java: headline + points
        Java-->>FE: NlResponse provider=rule
    else 走工具调用
        Java->>Py: POST /v1/agent/ask（text, date, 区间, 商品清单）
        loop 最多 3 次工具，总超时约 20s
            Py->>DS: Chat Completions + tools
            DS-->>Py: tool_calls 或最终 JSON
            opt 需要数据
                Py->>Tool: POST /api/ai/tools/{name}<br/>Header: X-Eagle-Internal-Token
                Tool->>Tool: 校验日期/商品/枚举（只读）
                Tool-->>Py: ApiResponse.data（facts）
                Py->>DS: 回传 tool 结果
            end
        end
        Py->>Py: allowed_numbers(全部工具结果) 过滤输出
        Py-->>Java: AgentAskResponse
        alt 成功
            Java-->>FE: NlResponse provider=agent
        else 超时 / 失败 / 数字校验空
            Java->>Java: 回退规则链路
            Java-->>FE: NlResponse provider=rule
        else 闲聊拒答
            Java-->>FE: status=UNSUPPORTED + 3 条 suggestedQuestions
        end
    end
    FE->>FE: 渲染回答；拒答时展示可点击引导
```

---

## 4. 原则与硬约束（实现时逐条遵守）

1. **数字只能来自工具结果。** eagle-ai 把本轮每一次工具返回合并进 `facts_union`，用现有 `allowed_numbers` + `filter_sentences` 过滤 headline / points。Java 在组装 `NlResponse` 时再跑一遍 `scrub` / `collectNumbers`（与 `narrate` 相同）。任一层过滤后 headline 与 points 都空，则视为失败并回退，不要把原文放行。
2. **限制轮数与范围。** 最多 3 次成功或失败的工具调用（参数非法也计一次）。agent 内部从收到 `/v1/agent/ask` 起算 20 秒，剩余时间不足 2 秒就不再发起新的模型请求，改为用已有工具结果让模板或模型直接作答；若还没有工具结果，返回 `UNAVAILABLE` 让 Java 回退。工具全部只读，参数由 Java 校验。
3. **必须有兜底。** 下列情况一律回退现有 `AiDemoService.nlAsk` 规则分支（意图识别 + 取数 + `/v1/analyze` 或 Java `AiClient`）：开关关闭、Python 不可达、`modelEnabled=false`、缺密钥、超时、HTTP 非 2xx、模型只闲聊却试图编数字、数字校验失败、工具调用超过上限仍没有可展示结论。回退时 `provider=rule`。规则链路识别不了的问题，不要再抛「目前只支持…」就结束，要带上 3 条引导（见 8.4）。
4. **闲聊拒答靠系统提示词，同时 Java 要能识别并整形。** 模型应返回 `status=UNSUPPORTED`，不要编统计数字。Java 把该状态原样放到 `NlResponse`，`code` 仍为 0（让前端能读到 `suggestedQuestions`）。不要再走 `BusinessException` 400，否则面板只能看到一句报错，点不了引导。
5. **工具接口仅本机 + 内部令牌。** 见第 10 节。前端、浏览器、非回环地址不得调用成功。

---

## 5. 相对日期与商品解析（规则回退和工具共用）

从 `AiIntentResolver` 抽出可复用方法，新建 `com.xiaomi.eagle.ai.AiQueryParser`（或同等名称），规则路径与 `/api/ai/tools/*` 都必须调用它，避免两套口径。

### 5.1 基准日 `day`

- 请求带了 `date`（前端面板日期或工具参数里的绝对日期）→ 用它。
- 否则用 `dataset.defaultScanDate`，再没有则 `defaultEndDate`（已有 `resolveQaDay`）。
- **「今天」= 这个 `day`，不是操作系统日历的今天。** 演示里默认就是 2026-11-12。

### 5.2 文本或工具参数的解析规则

按下面优先级，解析结果必须再经过 `requireInDataset`（区间目前为 2026-10-15 ~ 2026-11-13，以 `datasetService.current()` 为准，不要写死）：

| 用户说法 / 参数 | 窗口 |
| --- | --- |
| `yyyy-MM-dd` | 当天～当天 |
| `M-D` / `M月D日`（已有 `SHORT_DATE`） | 年份用 `day` 的年，当天～当天 |
| 今天 / today | `day`～`day` |
| 昨天 / yesterday | `day.minusDays(1)`～同日 |
| 本周 / 这一周 / 最近 / 近 7 / week | `day.minusDays(6)`～`day` |
| 工具只给 `date` | 当天～当天 |
| 工具给 `startDate`+`endDate` | 该闭区间；`start` 不得晚于 `end` |
| 都没给 | `day`～`day` |

超出区间：Java 返回 `code=400`，message 沿用现有「日期 xxx 超出数据集区间 …，不能编造该日期的数据」。Python 把错误文本作为 tool 结果回给模型，不要自己编一个日期再重试。

### 5.3 商品解析

输入可以是全名「演示护肤精华A」、简称「精华A」、`sku`、或 `externalSkuId`（`beauty-demo-0-a`）。复用并扩展 `AiIntentResolver` 的 `aliases`：最长匹配优先。匹配不到：400，「未找到商品「xxx」」。命中品类词但没有具体商品时，按品类过滤，不要猜是 A 还是 B（与现有 `CATEGORIES` 一致：护肤/精华→护肤精华，粉底→粉底液，口红→口红）。

---

## 6. 首批 6 个工具

工具名（function name）与 Java 路径一一对应。HTTP 统一为：

- 方法：`POST /api/ai/tools/{toolName}`
- Header：`Content-Type: application/json`，`X-Eagle-Internal-Token: <token>`
- Body：工具参数 JSON（可为空对象）
- 响应：现有 `ApiResponse`，成功 `code===0`，业务数据在 `data`。Python 只把 `data` 回给模型（可附带 `source` 字段方便组装 `NlResponse.sources`）。

每个 `data` 必须包含 `windowStart`、`windowEnd`，以及本工具用到的全部数值字段（供白名单收集）。原话最多 3 条，字段与现有 `AiDemoModels.Quote` 一致：`id` / `productTitle` / `sentimentLabel` / `content`。

下面的 JSON Schema 是发给 DeepSeek 的 `tools[].function.parameters`，也是 Java 入参合同。

### 6.1 `get_overview` — 总览

复用 `AiDemoService` 在 `OVERVIEW` 分支的取数：`buildFacts(start, end, null, null)`（或等价地调用 `statisticsService.overview` + `negativeTags` + `quotes`）。

```json
{
  "type": "object",
  "properties": {
    "date": { "type": "string", "description": "单日，如 2026-11-12；也可写今天/昨天。与 startDate/endDate 不要同时用" },
    "startDate": { "type": "string", "description": "窗口开始 yyyy-MM-dd" },
    "endDate": { "type": "string", "description": "窗口结束 yyyy-MM-dd" },
    "category": { "type": "string", "description": "可选，品类名：护肤精华 / 粉底液 / 口红" }
  }
}
```

`data` 建议字段：`today`（`totalComments, goodCount, midCount, badCount, psi, goodRate, badRate`，与现有 `metricMap` 一致）、`negativeTags`、`negativeTagCount`、`tagDispersion`、`quotes`、`windowStart`、`windowEnd`。

Java：`POST /api/ai/tools/get_overview`

### 6.2 `get_sku_status` — 单品状态

复用 `SKU_STATUS` 在「已匹配商品」时的逻辑：`statisticsService.overview(skuScope)` + `negativeTags` + `quotes` + `alertFor(alertsCovering, skuName)`。`sku` **必填**（模型必须给出名称或简称）。

```json
{
  "type": "object",
  "required": ["sku"],
  "properties": {
    "sku": { "type": "string", "description": "商品名或简称，如 演示护肤精华A / 精华A" },
    "date": { "type": "string" },
    "startDate": { "type": "string" },
    "endDate": { "type": "string" }
  }
}
```

`data`：`sku`（解析后的官方名「演示护肤精华A」）、`productId`、`today`（同上）、`negativeTags`、`tagDispersion`、`alertThreshold`、`alertStatus`（没有预警则省略或为 null）、`quotes`、`windowStart`、`windowEnd`。

Java：`POST /api/ai/tools/get_sku_status`

验收锚点：date=2026-11-12、sku=精华A → 30 条、差评 18、差评率 60、PSI -33.33。

### 6.3 `get_trend` — 趋势

复用 `TREND` 分支：`statisticsService.trend`（`period=day`，`periods=天数`）+ 窗口末日 `overview` + 前一日对比（前一日在区间内才给）。

```json
{
  "type": "object",
  "properties": {
    "date": { "type": "string", "description": "若只给当天，默认最近 7 天（含当天），与「最近/本周」一致" },
    "startDate": { "type": "string" },
    "endDate": { "type": "string" },
    "sku": { "type": "string", "description": "可选，不传则全盘" },
    "category": { "type": "string" }
  }
}
```

若模型只传了「今天」且没给区间，本工具默认 `day-6`～`day`，否则「趋势」没有逐点数据。若同时给了 start/end，以它们为准。

`data`：`trend`（数组，每项 `period, totalComments, badRate, psi`）、`today`、`previous`、`previousRange`、`windowStart`、`windowEnd`。

Java：`POST /api/ai/tools/get_trend`

### 6.4 `get_negative_reasons` — 差评原因

复用 `NEGATIVE_REASON`：`commentService.page(..., sentiment=-1, keyword, size=20)` + `negativeTags` + `quotes`。

```json
{
  "type": "object",
  "properties": {
    "date": { "type": "string" },
    "startDate": { "type": "string" },
    "endDate": { "type": "string" },
    "sku": { "type": "string" },
    "category": { "type": "string" },
    "keyword": { "type": "string", "description": "口碑词，如 保湿、包装、气味；没有可不传" }
  }
}
```

`data`：`matchedTotal`、`keyword`、`sku`、`category`、`negativeTags`（`tagName, tagPath, total, negativeCount, negativeRatio`）、`negativeTagCount`、`topNegativeCount`、`tagDispersion`、`quotes`、`windowStart`、`windowEnd`。匹配为 0 时仍返回这些字段（计数为 0），由模型或模板说「没有给出依据」，不要 500。

Java：`POST /api/ai/tools/get_negative_reasons`

### 6.5 `get_alerts` — 预警列表（只读）

复用 `alertsCovering(start, end)`（内部是 `alertService.records(null, 1, 100)` 再按窗口过滤）。**禁止调用 `alertService.scan`。** 可选按商品过滤。

```json
{
  "type": "object",
  "properties": {
    "date": { "type": "string" },
    "startDate": { "type": "string" },
    "endDate": { "type": "string" },
    "sku": { "type": "string" }
  }
}
```

`data`：`alertCount`、`alerts`（`id, targetName, metricName, metricValue, threshold, status, windowStart, windowEnd, message`，与现有 `alertFacts` 一致）、`windowStart`、`windowEnd`。没有记录时 `alertCount=0`、`alerts=[]`，不要编。`status=RESOLVED` 必须原样保留，提示词要求模型写明「已解决」，不得写成待办。

Java：`POST /api/ai/tools/get_alerts`

### 6.6 `get_sku_ranking` — 商品排名（本轮关键新增）

用于「今天什么商品问题比较严重」「哪个最差」。**不要直接使用 `skuRanking` 的默认顺序**（那是 PSI 从高到低）。正确做法：先用现有 `skuStats` / `statisticsService.skuRanking` 取出窗口内各 SKU 指标，再按 `metric` 重排；预警次数来自同一窗口的 `alertsCovering`。

```json
{
  "type": "object",
  "properties": {
    "date": { "type": "string" },
    "startDate": { "type": "string" },
    "endDate": { "type": "string" },
    "metric": {
      "type": "string",
      "enum": ["badRate", "psi", "badCount", "alertCount"],
      "description": "默认 badRate。psi 按升序（越低越差），其余按降序"
    },
    "limit": { "type": "integer", "description": "返回前 N 名，默认 3，最大 6" },
    "category": { "type": "string" }
  }
}
```

排序规则（必须写进代码注释）：

| metric | 顺序 | 并列时的第二键 |
| --- | --- | --- |
| `badRate`（默认） | 差评率降序 | 差评数降序 |
| `psi` | PSI 升序（越小越差） | 差评率降序 |
| `badCount` | 差评数降序 | 差评率降序 |
| `alertCount` | 窗口内命中预警条数降序 | 差评率降序 |

样本过小（`total < 20`，与现有 `MIN_SAMPLE` 一致）的商品仍可出现在列表里，但必须带 `sampleOk=false`，模型不得把它们说成「最严重」的第一结论；优先推荐 `sampleOk=true` 的商品。若全部样本不足，再退回原列表并在 `notice` 里说明。

`data`：

```json
{
  "metric": "badRate",
  "limit": 3,
  "windowStart": "2026-11-12",
  "windowEnd": "2026-11-12",
  "items": [
    {
      "rank": 1,
      "productId": 1,
      "sku": "演示护肤精华A",
      "totalComments": 30,
      "goodCount": 9,
      "midCount": 3,
      "badCount": 18,
      "badRate": 60.0,
      "psi": -33.33,
      "alertCount": 1,
      "sampleOk": true
    }
  ]
}
```

Java：`POST /api/ai/tools/get_sku_ranking`

验收锚点：2026-11-12、metric=badRate → 第 1 名必须是演示护肤精华A，且数字为 30 / 18 / 60 / -33.33（允许 60.0 / 60.00、-33.33）。

---

## 7. Java 改动清单

默认不删现有类。把「取数」从 `nlAsk` 的私有方法里抽到可复用的位置，规则回退与工具接口走同一套数字。

### 7.1 建议新增的文件

| 文件 | 职责 |
| --- | --- |
| `backend/src/main/java/com/xiaomi/eagle/ai/AiQueryParser.java` | 从 `AiIntentResolver` 抽出日期 / 商品 / 品类解析与区间校验，规则和工具共用。 |
| `backend/src/main/java/com/xiaomi/eagle/ai/AiToolService.java` | 六个工具的只读取数；组装 `data`；**禁止 scan**。 |
| `backend/src/main/java/com/xiaomi/eagle/controller/AiToolController.java` | `POST /api/ai/tools/{toolName}`，入参 Map 或专用 record，出参 `ApiResponse`。Swagger 标注「内部接口，前端禁止调用」。 |
| `backend/src/main/java/com/xiaomi/eagle/ai/AiToolAuthInterceptor.java`（或 Filter） | 只拦截 `/api/ai/tools/**`：校验 `X-Eagle-Internal-Token`，并要求 `remoteAddr` 为 `127.0.0.1` / `::1` / `https://example.net/id/pcog`。失败返回 403，不泄露令牌。令牌未配置时直接 503，避免空令牌被绕过。 |
| `backend/src/main/java/com/xiaomi/eagle/platform/ai/AgentAskRequest.java` | Java → Python 的新合同，见 7.3。 |
| `backend/src/main/java/com/xiaomi/eagle/platform/ai/AgentAskResponse.java` | 见 8.5。 |
| `backend/src/test/java/com/xiaomi/eagle/ai/AiQueryParserTest.java` | 今天 / 昨天 / 本周、越界日期、精华A 别名、externalSkuId。 |
| `backend/src/test/java/com/xiaomi/eagle/ai/AiToolServiceTest.java` | 排名顺序、精华A 30/18/60/-33.33、非法参数、get_alerts 不调用 scan。 |

`AiAnalyzerPort` 可增加默认方法 `agentAsk`，或在 `PythonAiAnalyzerClient` / `PlatformAiFacade` 上单独加方法，避免强迫 `LocalAiAnalyzerAdapter` 实现 agent（local 直接返回 `UNAVAILABLE`，触发规则回退）。

### 7.2 需要修改的现有文件

| 文件 | 改动 |
| --- | --- |
| `ai/AiIntentResolver.java` | 解析逻辑改调 `AiQueryParser`；保留五类意图与「识别不了」行为，供回退使用。不要在这里加 RANKING 意图作为主路径（排名走工具）。 |
| `ai/AiDemoService.java` | `nlAsk` 增加分支：开关打开则先 `platformAiFacade.agentAsk(...)`；成功则组装 `NlResponse`（`provider=agent`，填 `toolCalls`、`suggestedQuestions`、用工具结果填 `metrics` / `quotes` / `sources` / `skuName` / 窗口）；失败回退原 `resolve` + `switch`。把 `buildFacts`、`skuStats`、`negativeTags`、`alertsCovering`、`quotes`、`metricMap`、`focusFacts`、`alertFacts`、`isDispersion` 等改为包可见或抽到 `AiToolService` 复用，禁止复制一份口径不同的取数。`ALERT_FOLLOW` 规则回退分支可以保留原 `scan` 行为，但工具路径不能调用它。 |
| `ai/AiDemoModels.NlResponse` | 新增字段，见第 9 节。 |
| `platform/PlatformProperties.Ai` | 新增 `agentEnabled`（默认 false）、`pythonAgentPath`（默认 `/v1/agent/ask`）、`agentTimeoutMs`（默认 25000）、`internalToken`（只从环境变量读）。 |
| `src/main/resources/application.yml` | 按第 10 节加配置，**默认关闭 agent**。不要改 `provider` 与 `reports-via-port` 的默认值。 |
| `platform/ai/PythonAiAnalyzerClient.java` | 新增 `agentAsk(AgentAskRequest)`：URL 用 `pythonAgentPath`，超时用 `agentTimeoutMs`，解析 `AgentAskResponse`。现有 `analyze()` 不要改合同。 |
| `platform/ai/PlatformAiFacade.java` | 增加 `agentAsk` 路由；`status()` 增加 `agentEnabled`、`agentPath`、`agentTimeoutMs`（不要输出令牌）。 |
| `ai/AiIntentResolverTest.java` | 解析抽走后保证旧用例仍通过；可补「今天」显式解析。 |

### 7.3 `POST /v1/agent/ask` 的 Java 请求体

由 `nlAsk` 在调用 Python 前组好，Python 不自己猜商品列表和区间：

```json
{
  "text": "今天什么商品问题比较严重",
  "date": "2026-11-12",
  "dataset": {
    "startDate": "2026-10-15",
    "endDate": "2026-11-13",
    "defaultScanDate": "2026-11-12"
  },
  "products": [
    {
      "productId": 1,
      "skuName": "演示护肤精华A",
      "externalSkuId": "beauty-demo-0-a",
      "category": "护肤精华",
      "aliases": ["演示护肤精华A", "护肤精华A", "精华A"]
    }
  ],
  "categories": ["护肤精华", "粉底液", "口红"],
  "instruction": "只通过工具取数；数字必须来自工具结果；闲聊请拒答并给出引导问题"
}
```

`date` 这里已经是 `resolveQaDay` 之后的基准日。商品清单来自 `productRepository.findAll()` + 品类名，别名用 `AiQueryParser` 生成。

### 7.4 `nlAsk` 伪流程（必须按此写，不要在中途再规则分类一次）

```
text 为空 → 仍抛 BusinessException("text 不能为空")
dataset = datasetService.current()
day = resolveQaDay(dataset, date)
若 agentEnabled 且 provider 为 python：
    调 agentAsk；按 status 分支：
      OK → 校验数字，组装 NlResponse(provider=agent, intent 可为 AGENT 或模型回传的标签)
      UNSUPPORTED → NlResponse(status=UNSUPPORTED, suggestedQuestions 三条, provider=agent)
      其他失败 → 打 warn 日志后进入回退
回退：
    现有 AiIntentResolver.resolve + switch 取数 + narrate
    若 resolve 抛「目前只支持…」，改为返回 status=UNSUPPORTED + 三条引导，不再 400
    provider=rule
```

`intent` 字段：agent 成功时可填模型给出的标签，或统一填 `AGENT`；规则回退仍填五类枚举。前端已有字段，不要改成数组。

---

## 8. eagle-ai 改动清单

建议把工具循环从已经 600 多行的 `app.py` 拆到同目录 `agent.py`，`app.py` 只保留健康检查、`/v1/analyze` 和新路由的转发。版本号改为 **0.4.0**，文件头注释与 `APP_VERSION` 保持一致。

**禁止**：`import sqlite3` / JDBC / 读取 H2 文件 / 配置数据库密码。

### 8.1 新接口 `POST /v1/agent/ask`

入参对应 7.3，出参对应 8.5。`GET /health` 增加 `agentEnabled`（模型开关 + 密钥 + `EAGLE_JAVA_BASE_URL` + 内部令牌是否齐全）。模型未开时本接口直接返回 `status=UNAVAILABLE`，`error=model_disabled`，让 Java 回退，不要空转规则模板假装 agent 成功。

### 8.2 工具循环

1. 系统提示词 + 用户消息（原话 + dataset + 商品清单，不要预取任何统计数字）。
2. 调用 DeepSeek，带上 6 个 tool 的 function schema，`tool_choice=auto`。
3. 若返回 `tool_calls`：对每个 call 向 `EAGLE_JAVA_BASE_URL + /api/ai/tools/{name}` POST 参数，带内部令牌；把 `role=tool` 的结果追加进 messages。累计调用次数（一次模型回复里多个 tool_call 都计数）达到 3 次后，不再发工具，只允许模型基于已有结果作答。
4. 若返回普通 content：按现有 `parse_model_content` 解析 `{headline, points}`，并读取可选的 `status`、`suggestedQuestions`、`skuName`、`intent`。
5. 用本轮全部工具 `data` 做 `allowed_numbers` 过滤。闲聊拒答（`UNSUPPORTED`）不应包含统计数字，可不过滤数字，但必须丢掉任何数字句子。
6. 超时、异常、解析失败、过滤后为空：返回 `UNAVAILABLE`，由 Java 回退。不要在 Python 里自己实现一套意图规则去查库。

**与 `response_format=json_object` 的关系**：现有 `invoke_chat` 强制 `json_object`。function calling 的中间轮次**不要**加 `response_format`，否则可能抑制 `tool_calls`。最终作答轮可以再要求 JSON，或继续从文本里用 `parse_model_content` 抽 JSON。把这一点写进 `invoke_chat` 的注释，并在本机用一次真实请求确认 DeepSeek 会返回 `tool_calls`。

单次模型 HTTP 超时建议 8～10 秒，为多轮和工具调用留出 20 秒总预算。SSL 继续用现有 `_ssl_context()`（`/etc/ssl/cert.pem` 等）。密钥只从环境变量读，日志只打状态码和异常类型，不打响应体、不打密钥、不打令牌。

### 8.3 系统提示词要点（必须包含，可润色不可删意）

- 你是美妆评论分析助手，只能通过工具获取数据，禁止查库、禁止心算、禁止使用工具结果里没有出现过的数字或商品名。
- 可用工具只有这 6 个；需要排名或「哪个 / 什么商品最严重 / 最差 / 问题大」时调用 `get_sku_ranking`（默认 `metric=badRate`）。问某个商品「怎么样」时调用 `get_sku_status`。比较两个商品可以分别调用或用排名。
- 「今天」等于请求里的 `date`（默认扫描日），不是日历今天；「昨天」「本周 / 最近」按约定传给工具，不要自己换算后还用错窗口。
- 商品名只能使用清单里的官方名或别名；只提到品类时用 `category`，不要猜 A 还是 B。
- 最终只输出 JSON：`{"status":"OK","headline":"一句标题","points":["结论","依据","下一步"],"skuName":"可选","intent":"可选"}`。points 恰好三条。
- 预警 `RESOLVED` 必须写明已解决，不能当待办。`tagDispersion=true` 必须说明差评点分散、不宜单一归因。
- `sampleOk=false` 的商品不能当成「最严重」的首要结论。
- 与统计无关的闲聊、要你编造数据区间之外的数字、或要你给功效承诺：`{"status":"UNSUPPORTED","headline":"我只能根据已有统计回答商品、差评和预警问题","points":[],"suggestedQuestions":["今天什么商品问题比较严重","精华A今天怎么样","口红差评在抱怨什么"]}`。引导文案固定这三句，便于验收，不要改措辞。
- 不要写「作为 AI / DeepSeek」，不要写成真实消费者调查。

### 8.4 拒答与引导

三条固定引导（前端将原样作为下一次 `text` 发送）：

1. `今天什么商品问题比较严重`
2. `精华A今天怎么样`
3. `口红差评在抱怨什么`

规则回退也识别不了时，Java 使用**同一组**文案填 `suggestedQuestions`，不要另写一套。

### 8.5 `AgentAskResponse` 字段

```json
{
  "provider": "agent",
  "status": "OK",
  "headline": "……",
  "points": ["……", "……", "……"],
  "disclaimer": "模拟数据 / AI 生成说明，不代表真实消费者调查或功效结论",
  "error": null,
  "skuName": "演示护肤精华A",
  "intent": "RANKING",
  "windowStart": "2026-11-12",
  "windowEnd": "2026-11-12",
  "metrics": { "totalComments": 30, "badCount": 18, "badRate": 60.0, "psi": -33.33 },
  "quotes": [],
  "sources": [{ "api": "POST /api/ai/tools/get_sku_ranking", "query": { "date": "2026-11-12", "metric": "badRate" } }],
  "toolCalls": [
    { "name": "get_sku_ranking", "arguments": { "date": "2026-11-12", "metric": "badRate" }, "ok": true }
  ],
  "suggestedQuestions": [],
  "corrected": false
}
```

`metrics` / `quotes` / `sources` / 窗口应由 Python 根据工具 `data` 汇总（后一次同名字段覆盖前一次，或按「与最终结论最相关的一次」；推荐：排名工具取第 1 名的指标，单品工具取其 `today`）。Java 也可以自己从 `toolCalls` 附带的 data 再组装一遍，但不要两套数字不一致。`toolCalls` 只保留 name / arguments / ok / 可选 errorType，**不要**把完整评论原文再复制一份到轨迹里以外的地方即可，arguments 不要含令牌。

`status` 取值：`OK` / `NO_DATA` / `UNSUPPORTED` / `UNAVAILABLE`。

---

## 9. `NlResponse` 新增字段

在 `AiDemoModels.NlResponse` 上追加（旧字段保持兼容）：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `provider` | String | **改约定**：`agent` = 本轮走了工具调用；`rule` = 回退规则意图链路。不再用这个字段表示 python/java。 |
| `explanationProvider` | String | 谁写的说明：`python` / `java` / `template`。供排查，前端可忽略。 |
| `toolCalls` | `List<ToolCall>` | 轨迹：`name`、`arguments`（Map）、`ok`。规则回退时为空列表或 null。 |
| `suggestedQuestions` | `List<String>` | 拒答时 3 条固定引导；成功回答可为空。 |

新增内部静态类 `ToolCall`（`name` / `arguments` / `ok` 即可）。`intent` 在 agent 路径允许为 `AGENT` 或 `RANKING` 等新标签，前端只做展示，不要按枚举拒绝。

`status` 增加 `UNSUPPORTED`（闲聊 / 超出能力）。已有 `OK` / `NO_DATA` / `MODEL_UNAVAILABLE` 不变；agent 失败回退成功时仍是 `OK` + `provider=rule`；回退也失败且模型不可用时用 `MODEL_UNAVAILABLE`。

---

## 10. 配置开关、环境变量、内部令牌

### 10.1 Java `application.yml`（默认关）

在现有 `eagle.platform.ai` 下追加，不要改现有默认值：

```yaml
eagle:
  platform:
    ai:
      provider: ${EAGLE_PLATFORM_AI_PROVIDER:local}
      reports-via-port: ${EAGLE_PLATFORM_AI_REPORTS_VIA_PORT:false}
      python-base-url: ${EAGLE_PYTHON_AI_BASE_URL:http://127.0.0.1:8100}
      python-analyze-path: /v1/analyze
      timeout-ms: 10000
      agent-enabled: ${EAGLE_AI_AGENT_ENABLED:false}
      python-agent-path: ${EAGLE_PYTHON_AI_AGENT_PATH:/v1/agent/ask}
      agent-timeout-ms: ${EAGLE_AI_AGENT_TIMEOUT_MS:25000}
      internal-token: ${EAGLE_AI_INTERNAL_TOKEN:}
```

演示要打开工具调用时，在启动脚本或本机环境增加（不要把真实令牌写进仓库）：

```bash
export EAGLE_AI_AGENT_ENABLED=true
export EAGLE_AI_INTERNAL_TOKEN='本机随机长令牌'
# 已有
export EAGLE_PLATFORM_AI_PROVIDER=python
export EAGLE_PYTHON_AI_BASE_URL=http://127.0.0.1:8100
export EAGLE_PLATFORM_AI_REPORTS_VIA_PORT=true
```

默认 `false`：行为与改前一致（规则意图 + `/v1/analyze`），只是拒答改为带引导（若实现了 7.4 的拒答整形）。如果希望连拒答文案也完全不变，把「识别不了时改 200 + 引导」放在 P0 但用同一开关控制；**建议即使开关关闭也对 UNSUPPORTED 返回引导**，体验更好，且不依赖模型。

### 10.2 eagle-ai 环境变量

| 变量 | 默认 | 用途 |
| --- | --- | --- |
| `EAGLE_PYTHON_AI_USE_MODEL` | 空 | 已有，`1/true/yes` 才打模型 |
| `DEEPSEEK_API_KEY` 或 `EAGLE_PYTHON_AI_API_KEY` | 空 | 已有，密钥 |
| `EAGLE_PYTHON_AI_MODEL` | `deepseek-chat` | 已有 |
| `DEEPSEEK_BASE_URL` 或 `EAGLE_PYTHON_AI_MODEL_BASE_URL` | `https://api.deepseek.com/v1/chat/completions` | **模型地址**；不再读取 `EAGLE_PYTHON_AI_BASE_URL` |
| `EAGLE_PYTHON_AI_TIMEOUT` | 20 | 仅作为总预算上限的参考；agent 内部总超时默认 20，单次模型调用应更短 |
| `EAGLE_JAVA_BASE_URL` | `http://127.0.0.1:8080` | 工具接口基址 |
| `EAGLE_AI_INTERNAL_TOKEN` | 空 | 与 Java 相同；空则 `/v1/agent/ask` 直接 UNAVAILABLE |
| `EAGLE_AI_AGENT_MAX_TOOL_CALLS` | 3 | 最大工具次数 |
| `EAGLE_AI_AGENT_TIMEOUT` | 20 | agent 总超时（秒） |
| `SSL_CERT_FILE` 等 | 已有逻辑 | 不变，优先 `/etc/ssl/cert.pem` |
| `EAGLE_PYTHON_AI_HOST` / `PORT` | `127.0.0.1` / `8100` | 已有 |

Java 与 Python 必须配置**同一** `EAGLE_AI_INTERNAL_TOKEN`。不要把该值写进 README 示例以外的仓库文件；示例可用占位符。

### 10.3 工具接口访问控制

同时满足才放行：

1. Header `X-Eagle-Internal-Token` 与配置令牌做常量时间比较（`MessageDigest.isEqual`），令牌空白则 503；
2. 对端是本机回环地址。经代理时不要信任任意 `X-Forwarded-For`（演示是本机直连）。

不要在 Filter 里打印 header。不要把 `/api/ai/tools/**` 做成 GET 查询串传令牌。

---

## 11. 前端衔接（小改，合同不变）

主合同不变：`aiApi.nlAsk` → `POST /api/ai/nl/ask`。历史键名、快捷提示原文、不跟筛选等仍遵守全站助手文档。

允许的最小改动（放在 P0，与拒答引导一起验收）：

- `useAiAssistant.js` / `AiAssistantPanel.vue`：当 `data.status==='UNSUPPORTED'` 或返回了 `suggestedQuestions` 时，在面板展示 3 个可点击按钮，点击后把该文案作为 `text` 立即发送。不要把这种响应画成「分析成功」。
- 历史记录可增加 `suggestedQuestions`、`provider`（`agent`/`rule`）、可选 `toolCalls`。点历史仍只回看，不自动重请求。
- `provider` 展示文案：`agent` →「工具调用」，`rule` →「规则意图」。不要向用户暴露 DeepSeek / 令牌 / 内部 URL。
- 前端超时已是 90 秒，不必改。

不要为工具接口写任何前端封装。

---

## 12. 改前备份要求

开始改代码之前，在仓库根目录执行（不要提交备份目录）：

```bash
mkdir -p "采集页面修改前备份/ai-agent-$(date +%Y%m%d-%H%M%S)"
# 以下文件至少备份一份副本
# backend/src/main/java/com/xiaomi/eagle/ai/
# backend/src/main/java/com/xiaomi/eagle/controller/AiDemoController.java
# backend/src/main/java/com/xiaomi/eagle/platform/PlatformProperties.java
# backend/src/main/java/com/xiaomi/eagle/platform/ai/
# backend/src/main/resources/application.yml
# eagle-ai/app.py
# eagle-ai/tests/test_contract.py
# 若动前端：frontend/src/composables/useAiAssistant.js
#          frontend/src/components/AiAssistantPanel.vue
#          frontend/src/api/index.js
```

也可用 `cp -R` 把上述路径拷进备份目录。提交说明里写备份路径。没有备份不要开工。

---

## 13. 分阶段实施

必须按阶段交付并在每阶段结束做对应该阶段的验收。代码带注释；**每写完一个 HTTP 接口，立刻用 curl 测一遍并记录请求、关键响应字段、是否回退**。

### P0 — 排名工具 + 回退 + 引导（先让「问题最严重」能答）

1. 备份。
2. 抽出 `AiQueryParser`，旧的 `AiIntentResolverTest` 全绿。
3. 实现 `get_sku_ranking` + 鉴权拦截器。curl 本机调用：合法令牌 + 2026-11-12 + badRate，第 1 名是演示护肤精华A 且数字正确；无令牌 / 错令牌 → 403；越界日期、非法 metric → 400。
4. 实现 `/v1/agent/ask`：P0 可以先只注册这 1 个工具（加一个「没有合适工具就 UNSUPPORTED」的提示）。确认 DeepSeek 对「今天什么商品问题比较严重」会调 `get_sku_ranking`。
5. `nlAsk` 接上开关、回退、`NlResponse` 新字段。
6. 拒答改为 `UNSUPPORTED` + 3 条固定引导；前端加上可点击引导。
7. 关掉 `EAGLE_AI_AGENT_ENABLED` 或停掉模型，确认「精华A今天怎么样」仍走规则链路并能答出 30 / 18 / 60% / -33.33。

P0 结束时，「今天什么商品问题比较严重」必须能在开关打开、模型可用时答出精华A 和真实数字；模型关掉时不能 500。

### P1 — 六个工具全部接通

注册并实现其余 5 个工具，补齐 Python schema 与 Java 接口。每个工具都要：合法请求、缺参、越界日期、不存在的商品、品类过滤（如有）。`get_alerts` 用单测或 mock 证明**不会**调用 `scan`。把「精华A今天怎么样」「最近差评是不是在上升」「口红差评在抱怨什么」「11-12 预警该怎么跟」走到对应工具（或工具组合）。规则回退路径保持可用。补 `test_contract.py` 的 agent 数字过滤与 UNSUPPORTED 用例（mock 模型与 Java HTTP，不打真实外网也可以，但 P1 验收必须有一次真实 DeepSeek + 真实 Java 取数）。

### P2 — 优化（有余力再做，未确认不要提前做）

- 工具结果缓存（同一问题窗口内几秒短缓存），减少重复取数。
- 一次模型回复里并行调用互不依赖的工具。
- 轨迹在面板里做成可折叠的「本次查询了哪些指标」（仍不暴露内部 URL 令牌）。
- 视效果微调提示词；不要趁机加第 7 个工具或接流式。

---

## 14. 测试与验收清单

环境：前端（常见 `http://localhost:5178` 或 `5173`）、Java 8080、eagle-ai 8100。打开 `EAGLE_PLATFORM_AI_PROVIDER=python`、`EAGLE_PLATFORM_AI_REPORTS_VIA_PORT=true`、`EAGLE_AI_AGENT_ENABLED=true`，两边配置同一内部令牌，`EAGLE_PYTHON_AI_USE_MODEL=1` 且已有 `DEEPSEEK_API_KEY`。默认扫描日按 2026-11-12 测（面板日期也选这一天）。数字对不上先查日期和进程，不要改口径凑数。

每条写成「通过 / 失败 + 证据」（curl JSON 关键字段或面板现象）。

### 14.1 接口级（写完就测）

1. `POST /api/ai/tools/get_sku_ranking`，body `{"date":"2026-11-12","metric":"badRate","limit":3}`，带正确令牌、从 127.0.0.1 调用：`items[0].sku` 为演示护肤精华A，`totalComments=30`，`badCount=18`，`badRate=60`（或 60.0），`psi=-33.33`。
2. 同一接口不带令牌或带错令牌：403；`metric=foo`：400；`date=2025-01-01`：400 且 message 含「超出数据集区间」。
3. `POST /api/ai/tools/get_sku_status`，`{"sku":"精华A","date":"2026-11-12"}`：官方名演示护肤精华A，数字同上。
4. `get_overview` / `get_trend` / `get_negative_reasons` / `get_alerts` 各自至少一次 200 和一次非法参数 400。`get_alerts` 响应里的 `RESOLVED` 不得被改写成待办；服务端日志 / 断点证明未调用 `scan`。
5. 浏览器或非本机地址调用工具接口应失败（至少令牌失败）；前端网络面板在正常提问时**不应**出现 `/api/ai/tools/`。

### 14.2 主路径验收

6. **今天什么商品问题比较严重**（面板日期 2026-11-12，或 date 为空靠默认扫描日）：`code=0`，`status=OK`，`provider=agent`，结论点名演示护肤精华A（或「精华A」），数字为 30 / 18 / 60%（或 60.00%）/ -33.33。`toolCalls` 含 `get_sku_ranking`。
7. **精华A今天怎么样**：`status=OK`，30 / 18 / 60% / -33.33。agent 开启时应走 `get_sku_status`（或先排名再查单品，都可以，但数字必须对）。
8. **闲聊「随便聊聊天」**：`status=UNSUPPORTED`，没有编造的差评率；返回恰好 3 条引导，文案与 8.4 一致；面板可点击，点击第 1 条即发出「今天什么商品问题比较严重」并得到第 6 条的结果。
9. **关掉模型或 `EAGLE_AI_AGENT_ENABLED=false`**：再问「精华A今天怎么样」，`provider=rule`，仍能答出 30 / 18 / 60% / -33.33（走原 `AiIntentResolver` + `/v1/analyze` 或模板），不能 500，不能把 Java 打挂。
10. **工具参数非法被 Java 拒绝**：可通过暂时构造（或单元测试）让模型发出不存在的 sku / 越界日期；Java 返回 400，Python 把错误回给模型或最终回退，前端看不到 500，也不能出现区间外的「假数字」。
11. **数字校验失败回退**：用单测 mock 一段带 facts 之外数字（如 75.00%）的模型输出，断言被过滤或整轮回退模板 / 规则，最终给前端的句子里没有 75。
12. **回归**：全站助手仍只打 `/api/ai/nl/ask`；简报生成、Q1–Q4 后端接口、首页 `AiBriefCard` 只读缓存不受影响；「11-12 预警该怎么跟」若状态为 RESOLVED，不得写成待办；「口红差评在抱怨什么」仍能给出口红相关说明。

### 14.3 建议的 curl 样例（验收时按实际令牌替换，不要把真实令牌贴进仓库）

```bash
# 工具：商品排名（仅本机）
curl -sS -X POST http://127.0.0.1:8080/api/ai/tools/get_sku_ranking \
  -H 'Content-Type: application/json' \
  -H "X-Eagle-Internal-Token: $EAGLE_AI_INTERNAL_TOKEN" \
  -d '{"date":"2026-11-12","metric":"badRate","limit":3}'

# 自然语言（前端同合同）
curl -sS -X POST http://127.0.0.1:8080/api/ai/nl/ask \
  -H 'Content-Type: application/json' \
  -d '{"text":"今天什么商品问题比较严重","date":"2026-11-12"}'
```

单元测试：`backend` 侧 `mvn -Dtest=AiQueryParserTest,AiToolServiceTest,AiIntentResolverTest,AiDemoServiceTest test`；`eagle-ai` 侧 `python3 -m unittest discover -s tests -v`。旧合同测试（`test_contract.py` 里 30/18/60/-33.33、RESOLVED、分散标签）必须继续通过。

---

## 15. 风险

| 风险 | 为什么会发生 | 对策 |
| --- | --- | --- |
| 比现在多 1～2 次模型往返，慢 2～4 秒，token 增加 | function calling 固有成本 | 总超时 20s + Java 25s；超时回退规则；P2 再考虑短缓存 |
| 模型不调工具直接编数字 | 提示词约束弱于规则 | 无工具结果却出现数字 → 过滤后为空 → 回退；禁止无 tools 的「成功」 |
| 模型调错工具或参数非法 | 别名、日期、枚举理解偏差 | Java 强校验；错误回传模型可再试，但次数计入 3 次上限 |
| DeepSeek 在 `json_object` 下不返回 tool_calls | 现有 `invoke_chat` 默认 json_object | 中间轮去掉 response_format，P0 必须实测 |
| `EAGLE_PYTHON_AI_BASE_URL` 被当成模型地址 | 现有 `_chat_url` 的缺陷 | 本轮必须改掉，见 2.2 |
| 工具接口被浏览器或局域网误调 | 无 Spring Security，CORS 很松 | 本机回环 + 内部令牌；空令牌拒绝服务 |
| `skuRanking` 默认顺序被误用 | toRank 按 PSI 从高到低 | 排名工具必须按 metric 重排，写测试钉死精华A 为 badRate 第一 |
| `get_alerts` 误调用 `scan` | 规则分支有先例 | 工具代码禁止依赖该分支；测试保证 |
| 闲聊提示词拒得不干净 | 规则硬、提示词软 | 即使模型没拒，只要没调工具且没有 facts，就按 UNSUPPORTED 处理并给引导 |
| provider 字段含义变化 | 前端历史里可能已存 `python` | 兼容展示：未知值仍原文显示；新值才映射文案 |
| 默认扫描日随「上海昨天」变动 | `defaultScanDate` 算法如此 | 验收时写死面板 date=2026-11-12，不要假设「今天」等于 11-13 |

---

## 16. 给实现者的自检清单

- [ ] 已按第 12 节备份，提交说明写了备份路径
- [ ] 未让 Python 连库，未把密钥 / 令牌写入仓库或日志
- [ ] `EAGLE_AI_AGENT_ENABLED` 默认 false；打开后前端仍只调 `/api/ai/nl/ask`
- [ ] `_chat_url` 不再使用 `EAGLE_PYTHON_AI_BASE_URL`；工具走 `EAGLE_JAVA_BASE_URL`
- [ ] 六个工具均只读，日期 / 商品 / 枚举由 Java 校验；`get_alerts` 不 scan
- [ ] `get_sku_ranking` 不使用 PSI 降序作为「问题严重」默认顺序
- [ ] 最多 3 次工具、agent 约 20s、Java agent 超时约 25s；失败回退规则链路
- [ ] 数字白名单覆盖本轮全部工具结果，失败回退
- [ ] 「今天什么商品问题比较严重」答出精华A 及 30 / 18 / 60% / -33.33
- [ ] 「精华A今天怎么样」同样数字；闲聊拒答且 3 条引导可点击
- [ ] 关掉模型或开关后，规则链路仍能回答「精华A今天怎么样」
- [ ] 非法工具参数被 Java 拒绝；简报与预置问答回归通过
- [ ] 每个新接口都有就地 curl / 单测记录
- [ ] 代码带中文注释

完成本文后，全站助手的入口不变，但「先规则分类再取数」升级为「先模型、再按需向 Java 要数」；规则链路作为兜底保留。两条解释合同（`/v1/analyze` 与 `/v1/agent/ask`）不要混成一个接口。
