# 美妆 MVP · AI 助手界面与数据回显实施文档

面向接手实现的编码 AI / 开发者。按本文改代码即可，不要自行扩大范围。

**目标**：把已上线的全站「分析助手」从右下角窄面板改成与静态预览一致的居中窗口（左侧历史会话、中间对话），回答改为「结论 / 依据 / 原因分析 / 建议动作」四段专业结构，并在回答下方做数据回显（指标卡、迷你图、差评摘录、可折叠来源、跳转）。前端合同不变：仍然只调 `POST /api/ai/nl/ask`。

**视觉与文案以静态预览为准**：`docs/美妆MVP-AI助手静态预览.html`（盒上副本 `/workspace/eagle-docs/美妆MVP-AI助手静态预览.html`）。布局、色板、四段标题、风险等级样式、回显模块顺序与文案语气都按该页实现，不要自行改成另一套设计。预览里标了「示例」的环比、其余商品差评率、近 7 天前 6 个点、差评摘录，在正式环境必须换成 Java 统计数字，不得把示例数据写进接口。

**与已有文档的衔接**：

- `docs/美妆MVP-全站分析助手实施文档.md`：全站入口、只走 `/api/ai/nl/ask`、每次独立请求、不把历史当模型上下文、本机历史、不跟看板筛选、AI 洞察页只保留简报。这些约束全部沿用。该文档里「右下角 420px 无遮罩面板」「还没有 `nlAsk`」已过时，以本文第 2 节的真实代码为准。
- `docs/美妆MVP-AI工具调用改造实施文档.md`：模型先行 + 6 个 Java 只读工具，`NlResponse` 已规划（且代码里已落地）`provider` / `explanationProvider` / `toolCalls` / `suggestedQuestions`，`EAGLE_AI_AGENT_ENABLED` 默认关闭。本文在此之上增加回答结构与 `evidence` 回显块。界面和回显**可以先在规则链路上做，不依赖 agent 开关**。

**确认前不要改代码。** 改之前必须先按第 12 节备份。每个接口写完就地测试并在提交说明里报告结果。代码必须带中文注释，说明「为什么」而不是复述方法名。

---

## 0. 一句话全流程

用户点击右下角「分析助手」→ 居中弹出窗口（遮罩，Esc / 点遮罩 / 收起）→ 左侧按今天 / 昨天 / 更早浏览会话，中间提问或点快捷问题 → 前端仍只调 `POST /api/ai/nl/ask { text, date }`，**不把历史会话传给模型** → Java 取数（agent 开则走工具，关则走规则意图；两条链路都要组装 `evidence`）→ eagle-ai 输出四段结构化 JSON，数字经 `allowed_numbers` 校验，失败则回退同结构模板 → 前端按预览渲染结论与数据回显，并把这一轮追加进当前会话，写入 `localStorage` v2。点左侧历史只回看，不自动请求。

```
右下角 FAB
    └─ 居中窗口（80vw max 1200 × 80vh + 遮罩）
           ├─ 左侧 240px：会话历史（今天 / 昨天 / 更早）
           └─ 中间对话
                  ├─ POST /api/ai/nl/ask  { text, date }     ← 前端合同不变
                  │      Java: 取数 + 组装 evidence（数字只来自统计 / 工具）
                  │      eagle-ai: 结构化说明（conclusion / riskLevel / evidence / causes / actions）
                  └─ 渲染四段回答 + 数据回显 + 写入会话 v2
```

```mermaid
flowchart TD
    A[点击分析助手 FAB] --> B[居中窗口 + 遮罩]
    B --> C{用户动作}
    C -->|新对话 / 输入 / 快捷问题| D[POST /api/ai/nl/ask<br/>只传本轮 text + date]
    C -->|点历史会话| E[回看该会话消息<br/>不发请求]
    C -->|Esc / 遮罩 / 收起| F[回到 FAB<br/>sessionStorage 记住开关]
    D --> G{EAGLE_AI_AGENT_ENABLED<br/>且模型可用?}
    G -->|是| H[eagle-ai /v1/agent/ask<br/>最多 3 次只读工具]
    G -->|否| I[AiIntentResolver 规则链路<br/>含排名回退]
    H --> J[Java 按工具结果组装 evidence]
    I --> K[Java 按 facts 组装 evidence]
    J --> L[eagle-ai 输出四段 JSON<br/>allowed_numbers 校验]
    K --> L
    L -->|校验失败或模型不可用| M[同结构模板回退]
    L -->|OK| N[NlResponse<br/>answer + evidence + 旧字段兼容]
    M --> N
    N --> O[前端渲染四段 + 指标卡 / 图 / 摘录 / 来源 / 跳转<br/>追加到当前会话 v2]
```

---

## 1. 目标与边界

### 1.1 必须做到

- 展开后窗口居中：宽度 `80vw`（最大 `1200px`），高度 `80vh`，圆角 12px，白色卡片，遮罩 `rgba(10, 29, 56, 0.46)`。收起后只留右下角胶囊按钮「分析助手」。
- 左侧历史 240px：顶部「＋ 新对话」，列表按「今天 / 昨天 / 更早」分组，单项显示问题前两行与相对时间，有选中态，悬停显示删除，底部「清空历史」。窗口宽度小于 `900px` 时左侧收成抽屉（预览的 `is-drawer` / `hist-backdrop`）。
- 中间为对话：顶栏标题「分析助手」+「模拟数据 / AI 生成」标签 + 统计日期，右侧「收起」。消息流里用户气泡在右、助手卡片在左。底部 3 条快捷问题、输入框、发送。Enter 发送，Shift+Enter 换行。
- 成功回答固定四段：**结论**（含风险等级 高 / 中 / 低）、**依据**、**原因分析**、**建议动作**，末尾口径脚注，再跟数据回显。
- 数据回显由 Java 组装，数字全部来自统计或工具结果，不来自模型措辞。规则回退与 agent 两条链路都要产出 `evidence`。
- 历史从「单条问答」升级为「会话 → 多条消息」。新键名见第 4 节。旧 v1 必须迁移。点历史只回看。
- 拒答（`UNSUPPORTED`）展示 3 条可点击引导，文案与工具调用文档 8.4 一致，不要画成分析成功。
- 不做流式、登录、后端历史库、导出。

### 1.2 明确不要做

- 不要改前端主合同，不要让助手直打 `8100` 或 `/api/ai/tools/*`。
- 不要把历史消息发给模型或 Java 当多轮上下文。
- 不要把看板 / 分析页当前筛选自动带进提问。
- 不要删除 `POST /api/ai/qa/ask`、简报 `POST /api/ai/reports/generate` 或现有 `/v1/analyze`。
- 不要把预览里的「示例」数字（如口红 24 条、面膜B 31% 等占位）写进正式接口或当成验收锚点。精华A 在 2026-11-12 的 30 / 18 / 9 / 3 / 60% / -33.33 才是真实锚点。
- 不要引入新的 UI 库或状态管理库。用现有 Vue 3 + Element Plus + 已引入的 ECharts。
- 不要做 SSE / WebSocket、邮件、登录。

---

## 2. 现状（已对照真实代码，不要推倒重来）

环境与栈同前两份文档：本机仓库 `/Users/hanyongbo/就业项目/mvp`。frontend 为 Vue 3 + Vite + Element Plus + Hash 路由。backend 为 Spring Boot 3.5.16 / JDK 17，包名 `com.xiaomi.eagle`，端口 8080。eagle-ai 为 FastAPI，`APP_VERSION = "0.4.0"`，默认 `127.0.0.1:8100`。演示数据集区间 2026-10-15 ~ 2026-11-13，默认扫描日在 2026-11-13 当天为 **2026-11-12**。PSI 口径：\((好评 - 差评) / (好评 + 差评) \times 100\)，不含中评，两位 HALF_UP。

### 2.1 前端（助手已经在用，只是形态还是旧面板）

| 位置 | 现状 |
| --- | --- |
| `frontend/src/App.vue` | 已在布局根节点挂 `<AiAssistantPanel />`，并 `provide('dataset')`。不要再往各 view 里各写一份。 |
| `frontend/src/components/AiAssistantPanel.vue` | **已实现**右下角 FAB + 420px × `min(72vh, 640px)` 面板，无遮罩、无 Esc、无左侧历史栏。对话是「一条历史 = 一块问答卡片」竖排。回答渲染 `headline` + 最多 3 条 `points`，指标是小 chip，摘录最多 2 条且只显示 `#id` + 正文。已支持 `UNSUPPORTED` 引导点击、`provider` 文案（`agent`→工具调用，`rule`→规则意图）、「查看该商品差评」跳 `/search`。页脚有独立日期选择器 + 4 条 Q1–Q4 快捷提示。 |
| `frontend/src/composables/useAiAssistant.js` | 模块级单例。历史键 `eagle.beauty.aiAssistant.history.v1`，最多 50 条**单轮问答**。开关存在 `sessionStorage` 键 `eagle.beauty.aiAssistant.open.v1`。`sendQuestion` / `reAsk` / `clearHistory` / `focusEntry` 已有。已保存 `toolCalls`、`suggestedQuestions`。 |
| `frontend/src/api/index.js` 的 `aiApi.nlAsk` | **已接** `POST /api/ai/nl/ask`，90 秒超时的 `nlHttp`，失败不自动 toast。本轮不要改 URL。 |
| `frontend/src/router/index.js` | Hash 路由。`/qa`、`/reports` 已重定向到 `/ai`。 |
| `frontend/src/styles/index.css` | 色板与预览一致：`--eagle-primary #1e6fff`、`--eagle-teal #00b4a6`、`--eagle-good #16a34a`、`--eagle-mid #f59e0b`、`--eagle-bad #ef4444`、`--eagle-bg #f2f4f8`、边框接近 `#e6e9f0` / `#e6eaf2`。助手新样式应对齐这套变量。 |
| `MetricCard.vue` / `ChartPanel.vue` | 看板用的完整指标卡与带标题的卡片图。助手回显是更小的 echo 卡和 140px 迷你图，**不要直接套 ChartPanel**；MetricCard 的环比文案是「较上期」，助手要用「较上日」。 |

### 2.2 评论检索与看板的 query 支持（跳转相关，必须看清）

- **评论检索已支持 query**：`Search.vue` 的 `applyRouteQuery` 读取 `sku`、`sentiment`（好评 / 中评 / 差评）、`startDate`、`endDate`、`tagId`、`keyword`，并在 `route.query` 变化时重新搜索。商品下拉的 `value` 是 `s.code`。`DimensionService` 把 `Option.code` 和 `name` 都写成 `Product.sku`，演示数据里就是中文官方名「演示护肤精华A」，**不是** `externalSkuId`（`beauty-demo-0-a`），也不是简称「精华A」。跳转必须带官方名，否则下拉对不上，结果可能不准。
- **看板不支持 query**：`Dashboard.vue` 只用 `useRouter` 跳到检索，**没有** `useRoute`，也没有读取 `sku` / `startDate` / `endDate`。默认用数据集的 `defaultStartDate`～`defaultEndDate`（约一个月）和 `period=week`。因此「去看板查看」目前无法落到助手里的商品和日期，必须改看板（见第 7 节）。

### 2.3 后端与 eagle-ai

| 位置 | 现状 |
| --- | --- |
| `AiDemoModels.NlResponse` | 已有 `intent`、`headline`、`points`、`answerText`、`metrics`、`quotes`、`sources`、`status`、`provider`（约定已改为 `agent` / `rule`）、`explanationProvider`、`toolCalls`、`suggestedQuestions`、`skuName`、`windowStart` / `windowEnd`、`alertStatus`、`tagDispersion` 等。**尚无**四段回答字段和 `evidence` 回显块。 |
| `AiDemoModels.Quote` | 已有 `id` / `productTitle` / `sentimentLabel` / `content` / `tagName`。`pickQuotes` **没有赋值** `tagName`，也没有评论日期字段。`CommentView` 有 `publishTime` 和 `tags`，可以补。 |
| `AiDemoService.nlAsk` | 开关打开先 `agentAsk`，失败回退 `ruleAsk`。`ruleAsk` 识别不了已返回 `UNSUPPORTED` + 引导，不再 400。`provider` 已写 `rule`。`OVERVIEW` / 未点名商品的 `SKU_STATUS` 调用 `buildFacts(start, end, null, null)`，**多数意图不算较前一日环比**；只有 `TREND` 分支写了 `previous`。 |
| `AiToolService` / `AiToolController` | 工具调用改造已落地 6 个只读工具（含按差评率重排的 `get_sku_ranking`）。规则回退组装 evidence 时应复用，不要再抄一份口径不同的取数。 |
| `eagle-ai/app.py` 的 `/v1/analyze` | 系统提示词仍要求只输出 `{headline, points[3]}`。`parse_model_content` 只抽取这两项。`template_analysis` / `qa_points` 也是标题 + 三条要点。数字过滤走 `allowed_numbers` + `filter_sentences`。 |
| `eagle-ai/agent.py` | `SYSTEM_PROMPT` 同样要求最终 JSON 为 `headline` + 3 条 `points`。尚无 `conclusion` / `riskLevel` / `causes` / `actions`。 |

### 2.4 对照预览与前序文档，代码里与预期不符之处（实现时按本表改，不要忽略）

1. 全站助手文档写的是右下角无遮罩窄面板，且当时「还没有 `nlAsk`」。代码里面板和 `nlAsk` 都已经在，只是形态还不是居中窗口。
2. 快捷提示仍是 Q1–Q4 四条（「哪个商品最该优先处理」等）。预览和拒答引导是固定三条：`今天什么商品问题比较严重`、`精华A今天怎么样`、`口红差评在抱怨什么`。本轮默认 chips 改成预览这三条（第 3 条用预览原文「口红差评主要在抱怨什么」；拒答引导里第三句按工具调用文档保持「口红差评在抱怨什么」，两处不要强行合成一句，以免验收对不上）。
3. 历史仍是 v1 单条问答，不是「会话 → 多条消息」。
4. 回答仍是 `headline` + 3 条 `points`，不是四段结构，也没有风险等级。
5. `NlResponse` 没有 `evidence` 回显块；前端也没有指标卡 / 迷你图 / 来源折叠 / 「去看板查看」。
6. 规则链路在非 TREND 意图下通常没有前一日对比，回显的环比目前算不出来。
7. 摘录缺少日期和标签；现有面板还用 `#id` 展示，预览是「商品 · 日期 · 标签」。
8. 看板不读 query；检索已读，但 sku 必须是官方中文名。
9. 规则意图仍无 `RANKING`。agent 关闭时，「今天什么商品问题比较严重」仍会走 `UNSUPPORTED` + 引导。为了让界面和回显不依赖 agent 开关就能验收这条主问题，本轮要在规则回退里复用 `AiToolService.get_sku_ranking`（按差评率降序，禁止用 PSI 从高到低的默认 `skuRanking`）。
10. 预览为了演示，把环比和部分图表标成「示例」，且评论量 +6 也画成红色。正式实现里这些必须是真数；评论量增减用中性色，不要照抄预览的占位着色。

---

## 3. 界面（必须与静态预览一致）

把 `AiAssistantPanel.vue` 从「右下角小面板」改成预览里的壳，样式类名建议沿用预览（`ai-overlay` / `ai-dialog` / `ai-hist` / `ai-main` / `msg` / `echo` 等），色值与间距按预览 CSS 抄，不要重新设计。

### 3.1 FAB、遮罩、居中窗口

- 收起时：右下角 `24px` 胶囊按钮，文案「分析助手」，左侧 8px 蓝绿渐变圆点，白底，边框 `#e6eaf2`，`z-index: 2400`。展开后隐藏 FAB。
- 展开时：全屏遮罩 `z-index: 2500`，`display: flex; align-items: center; justify-content: center; padding: 24px`。窗口 `width: 80vw; max-width: 1200px; height: 80vh`，白底，圆角 12px，阴影 `0 16px 40px rgba(31,41,55,0.22)`。
- 关闭方式：点顶栏「收起」、点遮罩（只在 `event.target` 是遮罩本身时）、按 Esc。若此时左侧抽屉是打开的，第一次 Esc 只关抽屉，再按才关窗口。
- 展开 / 收起仍用 `sessionStorage` 键 `eagle.beauty.aiAssistant.open.v1`。再打开时回到上次的会话与滚动位置（至少当前会话还在）。
- 宽度 `< 900px`：窗口改为近全屏（预览是 `100vw × 100vh`、去掉圆角）；左侧历史改为抽屉，顶栏出现「☰ 历史」。宽度回到 900px 以上时自动关掉抽屉。
- 不要挡左侧菜单的点选：遮罩盖住的是主区，关闭后菜单可点。不要做预览页里那种「假看板背景」，真实页面本来就在遮罩下面。

### 3.2 左侧历史（240px）

结构按预览：

- 顶部：全宽按钮「＋ 新对话」（蓝浅底 `#f2f7ff`，字 `#1e6fff`）。点击后清空当前选中，中间显示空态，输入框聚焦，**不发请求**。
- 中部可滚动列表：分组标题 11px 灰色「今天」「昨天」「更早」。没有该组则整组不渲染。会话项：标题为该会话**第一条用户问题**（最多两行省略），下方相对时间（今天显示「今天 HH:mm」，昨天显示「昨天 HH:mm」，更早显示「M-D HH:mm」，时区以浏览器本地为准，用户在 Asia/Shanghai）。选中态白底 + 边框 `#c7d8ff`。悬停右侧出现「×」删除该会话（要 `stop` 冒泡，避免同时选中）。空列表文案：「暂无历史。点「新对话」或下方快捷问题开始。」
- 底部：「清空历史」。无记录时禁用。清空前用 `ElMessageBox.confirm`（或 `window.confirm`）确认：「清空全部历史记录？记录只在本机，不会写入服务器。」
- 点某条会话：中间渲染该会话已保存的全部消息，**网络面板不得出现新的 `/ai/nl/ask`**。

### 3.3 中间对话

**顶栏**（不要把日期选择留在页脚，以免破坏预览布局）：

- 左侧：小屏下的「☰ 历史」，标题「分析助手」，标签「模拟数据 / AI 生成」。
- 同一行放紧凑日期选择（Element Plus `el-date-picker`，`value-format=YYYY-MM-DD`，禁用数据集区间外日期）和一句元信息：「统计日期 YYYY-MM-DD · 模拟数据」。默认日期仍是 `dataset.defaultScanDate`（没有则 `defaultEndDate`）。日期只用于下一次提问，不跟看板筛选，也不改写已经完成的历史回答。
- 右侧：「收起」。

**消息流**背景 `#fbfcfe`：

- 空态（无当前会话或当前会话没有消息）用预览文案：标题「从一条问题开始」，正文「我可以按统计日期查看商品排名、单品状态和差评原因。数字来自统计接口，AI 只写说明。」
- 用户消息：右对齐蓝气泡 `#1e6fff`，下方 11px 时间。
- 助手消息：左侧 28px 圆角方块头像，文案「助」，蓝绿渐变。右侧白卡片。卡片顶部标签（工具调用 / 规则意图、意图名、风险相关状态、`NO_DATA`、`MODEL_UNAVAILABLE`、差评点分散、预警已解决等，沿用现有语义）。然后四段（见第 5 节），再口径脚注，再数据回显（见第 6 节）。
- 加载中：在消息流末尾显示「正在根据统计结果生成说明…」，发送中禁用输入和快捷按钮。不要写「正在思考」或模型名。
- 失败（网络或非业务 4xx/5xx）：助手卡片展示接口 `message`，并跟一句「这次没有得到分析结果，统计数字仍以页面图表为准。」可以保留「再问一次」（用该轮当时的 text + date 再发，结果追加到**当前会话**，不覆盖旧消息）。
- `UNSUPPORTED`：展示拒答说明 + 3 条可点击引导。点击后把该文案作为新的 `text` 立即发送（落入当前会话；若当前是空态则新建会话）。
- 新消息追加后滚到会话底部；从左侧点开一条已有会话时，滚到顶部（与预览「先看到结论结构」一致）。

**底栏**：

- 3 条快捷 chips，文案固定为预览三条，点击即发送：
  1. `今天什么商品问题比较严重`
  2. `精华A今天怎么样`
  3. `口红差评主要在抱怨什么`
- 输入框：原生 textarea 或同等样式，高度约 38px，`maxlength=120`，placeholder「例如：今天什么商品问题比较严重」。Enter 发送，Shift+Enter 换行。空内容提示「请先输入问题，或点选快捷问题」，不打接口。
- 发送按钮：实心蓝。提示行：「Enter 发送，Shift+Enter 换行。」不要再放预览那句「本页为静态预览」。
- 旧的 Q1–Q4 不再作为默认 chips。后端 `/api/ai/qa/ask` 仍保留，只是助手不再展示这四个按钮。

### 3.4 组件拆分

不要继续把所有 UI 堆在 600+ 行的 `AiAssistantPanel.vue` 里。建议：

| 文件 | 职责 |
| --- | --- |
| `frontend/src/components/AiAssistantPanel.vue` | 壳：FAB、遮罩、窗口、顶栏、底栏输入、Esc / 遮罩关闭、小屏抽屉开关。挂在 `App.vue` 不变。 |
| `frontend/src/components/assistant/AssistantHistory.vue` | 左侧历史：新对话、分组列表、删除、清空。 |
| `frontend/src/components/assistant/AssistantMessage.vue` | 单条用户气泡或助手卡片：标签、四段结构、脚注、失败态、拒答引导。 |
| `frontend/src/components/assistant/AnswerEvidence.vue` | 数据回显：指标卡、迷你图、摘录、可折叠来源、跳转按钮。 |
| `frontend/src/components/assistant/AssistantMiniChart.vue` | 140px 高的 ECharts 迷你图（bar / line / pie）。优先复用 `useECharts` 的生命周期，或在组件内 init / dispose / resize。不要用 `ChartPanel.vue`。 |
| `frontend/src/composables/useAiAssistant.js` | 继续做模块级单例，但升级为会话模型（第 4 节）。 |

`AnswerEvidence` 的指标卡按预览 `.echo-card` 自己画（18px 加粗数字、11px 环比），不要直接搬看板 `MetricCard`（装饰圆和「较上期」会对不上预览）。

### 3.5 文案（与预览对齐，不要改措辞）

- 口径脚注默认：「口径：统计日期 {windowEnd 或面板日期}，模拟数据。PSI = (好评 − 差评) / (好评 + 差评) × 100，不含中评。」若窗口不是单日，把「统计日期」写成「统计窗口 YYYY-MM-DD 至 YYYY-MM-DD」。
- 风险等级展示：「风险等级 高 / 中 / 低」，样式分别为 `risk--high`（红）、`risk--mid`（橙）、`risk--low`（绿）。
- 回显标题：「数据回显 · 对象 {skuName 或 全盘} · {日期或窗口}」。
- 来源折叠：默认收起，summary 文案「数据来源」，右侧「展开 / 收起」。
- 跳转按钮：「去看板查看」（主按钮描边蓝）、「去评论检索」（次按钮）。
- 加载、空发送、网络失败、闲聊拒答的语气见 3.3。全局「模拟数据 / AI 生成」标签必须保留。

---

## 4. 历史模型：从单条问答升级为会话

### 4.1 存储键与上限

| 键 | 作用 |
| --- | --- |
| `eagle.beauty.aiAssistant.sessions.v2` | 新的会话列表（本轮主存储）。 |
| `eagle.beauty.aiAssistant.history.v1` | 旧键。启动时若 v2 不存在或为空，则迁移；迁移成功后**保留 v1 作为备份，不要立刻删除**，以免中途失败丢记录。后续读写都以 v2 为准。 |
| `eagle.beauty.aiAssistant.open.v1` | 展开状态，仍用 sessionStorage，不变。 |

上限：最多 **50 个会话**。每个会话最多 **40 条消息**（20 轮）。超出时：丢弃最久未更新的会话（正在查看的当前会话除外）；单个会话超出则丢掉最早的消息对，但保留会话标题（第一条用户问题的副本要单独存在 `title` 字段，避免标题被裁掉）。`localStorage` 写入失败（配额或隐私模式）时，内存里继续可用，不要打断提问。

分组用会话的 `updatedAt`（最后一条消息时间）：日历「今天 / 昨天 / 更早」，按浏览器本地时区。

### 4.2 v2 结构

```json
{
  "version": 2,
  "sessions": [
    {
      "id": "本地唯一 id",
      "title": "今天什么商品问题比较严重",
      "createdAt": "2026-11-13T20:28:00.000+08:00",
      "updatedAt": "2026-11-13T20:28:00.000+08:00",
      "date": "2026-11-12",
      "messages": [
        {
          "id": "m1",
          "role": "user",
          "text": "今天什么商品问题比较严重",
          "askedAt": "2026-11-13T20:28:00.000+08:00",
          "date": "2026-11-12"
        },
        {
          "id": "m2",
          "role": "assistant",
          "askedAt": "2026-11-13T20:28:05.000+08:00",
          "status": "OK",
          "intent": "RANKING",
          "provider": "rule",
          "conclusion": "……",
          "riskLevel": "high",
          "evidencePoints": ["……"],
          "causes": ["……"],
          "actions": [{"owner": "品类运营", "priority": "high", "text": "……"}],
          "headline": "（兼容旧字段，等于 conclusion）",
          "points": [],
          "answerText": "",
          "skuName": "演示护肤精华A",
          "windowStart": "2026-11-12",
          "windowEnd": "2026-11-12",
          "metrics": {},
          "quotes": [],
          "disclaimer": "……",
          "toolCalls": [],
          "suggestedQuestions": [],
          "tagDispersion": false,
          "alertStatus": null,
          "evidence": {},
          "errorMessage": null
        }
      ]
    }
  ]
}
```

说明：

- `title` 在创建会话时取第一条用户原话，之后不随追加提问改写（避免历史列表标题跳动）。
- 助手消息要把接口里的结构化字段和 `evidence` 一并落盘，回看才能还原图和指标卡。单条过大时至少保证四段文字、`metrics`、`charts` 的数值序列、最多 3 条摘录和跳转参数能回看；来源里不要存令牌或完整 raw HTTP。
- 成功、`NO_DATA`、`UNSUPPORTED`、`MODEL_UNAVAILABLE`、网络失败都写入会话。失败消息要能看出是失败。
- **仍然每轮独立请求**：`sendQuestion` 只传这一次的 `text` + `date`。不要把 `messages` 发给后端。
- 「再问一次」：用该条用户消息当时的 `text` + `date` 再调 `/nl/ask`，把新的一问一答追加到**当前会话**，不覆盖旧消息，也不改用当前看板筛选。

### 4.3 旧 v1 迁移

v1 是数组，每项是一轮问答（`text` / `date` / `askedAt` / `headline` / `points` / …）。迁移规则：

1. 若 `sessions.v2` 已有 `version===2` 且 `sessions` 为数组（哪怕为空，只要用户已经用过 v2，包括清空后的空数组），不再从 v1 自动灌入。用一个显式标记避免「清空 v2 后又被 v1 救回」：写入 v2 的同时写 `eagle.beauty.aiAssistant.sessions.v2.migrated=1`；有这个标记就不再迁移。
2. 否则读取 v1，每一条变成一个会话：`title=text`，`messages` 为一条 user + 一条 assistant（把原字段搬到助手消息；没有结构化字段就只展示 `headline` / `points`，回显可空）。按 `askedAt` 从新到旧排列，截到 50 个。
3. 解析失败则当作无历史，不要把整个助手打挂。
4. 迁移代码写在 `useAiAssistant.js` 启动时的 `readSessions()`，并加中文注释说明为什么保留 v1。

### 4.4 `useAiAssistant` 要改的状态与方法

在现有单例上扩展，不要新做 Pinia：

- 状态：`sessions`、`currentSessionId`（空字符串表示「新对话」空态）、`history` 计算属性改为「供左侧列表用的会话摘要」，按 `updatedAt` 倒序。
- `sendQuestion`：若当前没有会话，先创建再追加消息；有会话则追加。发送中禁止并行。
- `newSession`：只把 `currentSessionId` 置空并聚焦输入，不删历史。
- `selectSession(id)`：只切换回看。
- `deleteSession(id)`：删除后若删的是当前会话，则选中列表第一条或回到空态。
- `clearHistory`：清空 v2，并写上 migrated 标记，避免 v1 再灌回来。
- 继续导出 `open` / `date` / `text` / `sending` / `hint` / `openAssistant` / `closeAssistant`。
- 默认 `suggestions` 改为第 3.3 节的三条。

---

## 5. 专业回答：结构化输出契约

模型只负责写说明，数字仍必须能在本轮 facts / 工具结果里找到。旧字段 `headline` + `points` 保留做兼容（历史回看、旧模板、其它调用方）。新前端优先渲染四段字段。

### 5.1 模型最终 JSON（`/v1/analyze` 与 `/v1/agent/ask` 共用）

```json
{
  "status": "OK",
  "conclusion": "2026-11-12，问题最集中的商品是演示护肤精华A：当日差评率 60%（18 / 30），PSI 为 -33.33，已进入明显负向区间。",
  "riskLevel": "high",
  "evidence": [
    "演示护肤精华A 当日共 30 条评论，其中差评 18、好评 9、中评 3，差评率 60%。",
    "按口径计算，PSI = (9 - 18) / (9 + 18) × 100 ≈ -33.33，不含中评。",
    "按差评率排序，演示护肤精华A 高于当日其余对比商品。"
  ],
  "causes": [
    "差评主要集中在「刺激过敏」「效果不明显」。"
  ],
  "actions": [
    {"owner": "品类运营", "priority": "high", "text": "当天核查刺激类与效果类差评，对照宣传口径与配方说明是否一致。"},
    {"owner": "客服", "priority": "high", "text": "对敏感肌、刺激投诉先行安抚，并记录可复核的使用情况。"}
  ],
  "skuName": "演示护肤精华A",
  "intent": "RANKING"
}
```

字段约束：

| 字段 | 规则 |
| --- | --- |
| `status` | `OK` / `NO_DATA` / `UNSUPPORTED` / `UNAVAILABLE`（analyze 路径还可被 Java 映射为 `MODEL_UNAVAILABLE`）。 |
| `conclusion` | 一句结论，必须带数据；数据不足就明说「数据不足」或「接口没有给出依据」，禁止「感觉还行」。 |
| `riskLevel` | 只允许 `high` / `medium` / `low`。非法或缺失时由 Java / 模板按第 5.4 节回填，不要让前端猜。 |
| `evidence` | 2～3 条依据，每条都要带数字（`NO_DATA` 和闲聊除外）。 |
| `causes` | 1～3 条。没有标签时写「接口未给出差评标签，无法判断主要槽点」，不要编原因。 |
| `actions` | 1～3 条。`owner` 用业务角色（品类运营 / 客服 / 质检等，必须是中文角色名）。`priority` 为 `high` / `medium` / `low`。`text` 写要做什么，不要空泛。 |
| 闲聊 | `status=UNSUPPORTED`，`conclusion` 用固定句「我只能根据已有统计回答商品、差评和预警问题」，`evidence` / `causes` / `actions` 为空，`suggestedQuestions` 为固定三条（见工具调用文档 8.4）。 |

为兼容旧解析，允许模型同时带 `headline`（等于 `conclusion`）和 `points`。解析器优先读新字段；只有新字段缺失时才把 `headline` 当作结论、把 `points[0/1/2]` 勉强映射为依据 / 原因 / 建议（建议动作的 `owner` 记为「相关同学」、`priority` 为 `medium`）。

### 5.2 提示词要点（可润色不可删意）

在 `app.py` 的 `build_model_messages` 和 `agent.py` 的 `SYSTEM_PROMPT` 中把「只输出 headline + 3 条 points」升级为第 5.1 节的 JSON。必须保留原有硬约束，并补上下面这些：

- 你是美妆评论分析助手。只能解释 facts 或工具结果，禁止查库、禁止心算、禁止使用结果里没有出现过的数字或商品名。
- 使用业务术语：PSI、差评率、环比、预警等级。不要写「感觉」「可能还行」「作为 AI / DeepSeek」。不要写成真实消费者调查，不要给功效承诺。
- 每句结论和依据都要带数据；没有数据就明确写「数据不足」或「接口没有给出依据」。
- 商品名只用清单里的官方名（可在结论里同时出现「精华A」这种已出现过的别名，但回显对象名以官方名为准）。
- 预警 `RESOLVED` 必须写明已解决，不能当待办。`tagDispersion=true` 必须说明差评点分散、不宜单一归因。
- `sampleOk=false` 的商品不能当成「最严重」的首要结论。
- 「今天」等于请求里的 `date`（默认扫描日），不是日历今天。

### 5.3 解析与数字校验

扩展 `parse_model_content`（建议改名为仍被两处调用的共用函数）：

- 抽出 JSON；支持围栏代码块。
- 校验 `conclusion` 或兼容 `headline`；`riskLevel` 归一到三个枚举；列表字段去空串。
- 用本轮 `facts`（analyze）或全部工具 `data`（agent）做 `allowed_numbers` + `filter_sentences`，过滤 `conclusion`、`evidence[]`、`causes[]`、`actions[].text`。过滤后若结论和依据都空，视为失败，回退模板，**不要把原文放行**。
- `UNSUPPORTED` 不应出现统计数字；若出现数字句子，丢掉这些句子，但仍返回拒答 + 引导。
- Java 在组装 `NlResponse` 时再跑一遍现有 `scrub` / `collectNumbers`，与工具调用文档第 4 节一致。任一层失败则回退模板或规则模板。

### 5.4 模板回退也必须是同一结构

`template_analysis` / `qa_points` 以及 agent 侧模板，改为产出 5.1 的字段，而不是只给三条 points。模板里的数字只能从 ctx / facts 取值，禁止手写另一套口径。

风险等级回填（模型缺失或模板路径，按 facts 的窗口末日或对象指标判断，有一条满足即取更高风险）：

| 等级 | 条件（有数据才判断） |
| --- | --- |
| `high` | 差评率 ≥ 50，或 PSI < 0，或存在未解决预警（状态不是 `RESOLVED` / 「已解决」） |
| `medium` | 差评率 ≥ 30，或 PSI < 30 |
| `low` | 其余有数据的情况 |
| 不展示徽章 | `NO_DATA` / `UNSUPPORTED` / 没有任何差评率或 PSI |

建议动作在模板里可以很短，例如「核对对应原话与标签，再决定处置顺序」，`owner` 用「相关同学」。不要在模板里编造没有出现过的责任人和指标。

### 5.5 `NlResponse` 新增的回答字段

在现有类上追加（旧字段保持兼容）：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `conclusion` | String | 结论。同时把同样的文本写入 `headline`，以免旧前端空白。 |
| `riskLevel` | String | `high` / `medium` / `low`。 |
| `evidencePoints` | `List<String>` | 依据。对应模型 JSON 的 `evidence`。不要和回显块重名。 |
| `causes` | `List<String>` | 原因分析。 |
| `actions` | `List<AnswerAction>` | `owner` / `priority` / `text`。 |
| `evidence` | `EvidenceBlock` | 第 6 节的数据回显，由 Java 组装。 |

`points` 兼容填写：`[依据合并或第一条, 原因第一条, 建议第一条]`，最多三条，给尚未升级的展示路径用。`answerText` 可以是四段纯文本拼接，供排障。

新增内部静态类 `AnswerAction`、`EvidenceBlock`、`EvidenceMetric`、`EvidenceChart`、`EvidenceLink`（字段见第 6 节）。

---

## 6. 数据回显：Java 组装 `evidence`

**硬规则：回显里的每一个数字都来自 Java 统计或工具 `data`，禁止从模型句子里反解析数字，也禁止前端自己再算差评率 / PSI / 环比。** 模型只写上面四段说明。规则链路和 agent 链路都要走同一套组装器，避免两套口径。

建议新建 `com.xiaomi.eagle.ai.AiEvidenceAssembler`（或放在 `AiToolService` 的 `toEvidence(...)`），`ruleAsk` 与 `agentAsk` 在取数结束后都调用它。

### 6.1 `EvidenceBlock` 合同

```json
{
  "skuName": "演示护肤精华A",
  "windowStart": "2026-11-12",
  "windowEnd": "2026-11-12",
  "metrics": [
    {
      "key": "totalComments",
      "label": "评论数",
      "value": 30,
      "unit": "条",
      "delta": 6,
      "deltaText": "较上日 +6 条",
      "deltaDirection": "neutral"
    },
    {
      "key": "badCount",
      "label": "差评数",
      "value": 18,
      "unit": "条",
      "delta": 5,
      "deltaText": "较上日 +5 条",
      "deltaDirection": "down"
    },
    {
      "key": "badRate",
      "label": "差评率",
      "value": 60.0,
      "unit": "%",
      "delta": 8.0,
      "deltaText": "较上日 +8.0 个百分点",
      "deltaDirection": "down"
    },
    {
      "key": "psi",
      "label": "PSI",
      "value": -33.33,
      "unit": "",
      "delta": -12.0,
      "deltaText": "较上日 -12.0 个百分点",
      "deltaDirection": "down"
    }
  ],
  "charts": [
    {
      "type": "bar",
      "title": "问题商品 Top3（按差评率）",
      "unit": "%",
      "categories": ["面膜B官方名", "口红官方名", "演示护肤精华A"],
      "series": [
        {"name": "差评率", "data": [0, 0, 60.0]}
      ]
    },
    {
      "type": "line",
      "title": "演示护肤精华A 近 7 天差评率",
      "unit": "%",
      "categories": ["11-06", "11-07", "11-08", "11-09", "11-10", "11-11", "11-12"],
      "series": [
        {"name": "差评率", "data": [null, null, null, null, null, null, 60.0]}
      ]
    }
  ],
  "quotes": [],
  "sources": [],
  "links": [
    {
      "label": "去看板查看",
      "route": "/dashboard",
      "query": {"sku": "演示护肤精华A", "startDate": "2026-11-12", "endDate": "2026-11-12", "period": "day"}
    },
    {
      "label": "去评论检索",
      "route": "/search",
      "query": {"sku": "演示护肤精华A", "sentiment": "差评", "startDate": "2026-11-12", "endDate": "2026-11-12"}
    }
  ]
}
```

上面折线里前 6 天写成 `null` 只是在「还没有把趋势接口接上」时的示意：**正式代码里有数据就必须填真实点，没数据的日期用 `null` 且图上断点（`connectNulls: false`），不要用预览里的 28、32、35 这类示例值，也不要在正式 UI 上再打「示例」标。** 环比同理：能算就展示真值，前一日无数据或越出数据集区间则该指标不出现 `delta` / `deltaText`（前端就不画箭头），**不要用假环比凑四张卡。**

`sources`：agent 路径等于本轮 `toolCalls` 的可读形式（如 `get_sku_ranking(date=2026-11-12, by=badRate)`）；规则路径用已有 `NlResponse.sources`（`api` + `query`）格式化成同样的一行字。不要输出内部令牌、完整 URL 主机或 Header。

`quotes`：最多 3 条，字段在现有 `Quote` 上补 `commentDate`（`yyyy-MM-dd`，来自 `CommentView.publishTime` 的日期部分，没有则用窗口末日）和 `tagName`（从 `tags` 里取一条负向或第一条；没有可空）。前端按预览展示「商品 · 日期 · 标签」+ 原文，**不要再展示评论 #id**（id 仍可留给 key）。

### 6.2 环比口径

- 对比对象是**窗口末日的前一日**（`windowEnd.minusDays(1)`），不是「上期周」或操作系统今天。文案统一「较上日」，与看板 MetricCard 的「较上期」区分。
- 前一日早于数据集 `startDate`、当天无评论（`totalComments` 为空或没有 overview 记录）则**整项不显示环比**，不要写 0，也不要写「较上日 —」。
- 计算：
  - 评论数 / 差评数：`today - previous`，单位「条」，整数。
  - 差评率 / PSI：`today - previous`，单位「个百分点」，一位或两位小数，与现有展示习惯一致（建议一位，如 +8.0）。
- `deltaDirection` 表示**口碑好坏，不是数值正负**：
  - `totalComments`：`neutral`（灰，无红绿）。评论量增加不是风险信号。
  - `badCount`、`badRate`：数值上升为 `down`（红），下降为 `up`（绿），持平不着色。
  - `psi`：数值上升为 `up`（绿），下降为 `down`（红），与 `MetricCard` 的 `higherIsBetter` 一致。
- 为算环比，`ruleAsk` 在 OVERVIEW / SKU_STATUS / RANKING / NEGATIVE_REASON（若有当日总览）也要取前一日 overview，不能再对 `buildFacts` 传入 `prevStart=null` 就结束。agent 路径：优先用工具 `data.previous`；没有则 Java 按同样口径补查一日（只读，算一次普通 overview，不算第 4 次模型工具）。

### 6.3 各意图 / 工具对应的图和卡片

组装时按「本轮实际用到的意图或工具」决定，不按用户原话猜。多工具时按下面合并：排名 + 单品状态可以同时给 Top3 条形和第 1 名（或点名商品）的近 7 天线，这与预览主示例一致。

| 意图或工具 | 指标卡 | 图表 | 摘录 | 跳转对象 |
| --- | --- | --- | --- | --- |
| `RANKING` / `get_sku_ranking` | 第 1 名（`sampleOk=true` 优先）在窗口末日的评论数、差评数、差评率、PSI | **必给** Top3 条形图（横条，按差评率，Y 轴从低到高，与预览一致）；**建议**再给第 1 名近 7 天差评率折线 | 第 1 名差评 2～3 条 | 第 1 名官方名 + 窗口 |
| `SKU_STATUS` / `get_sku_status` | 该商品当日（或窗口汇总）四卡 | 该商品近 7 天差评率折线（`get_trend` 或 `statisticsService.trend`，`period=day`，`periods=7`，含末日） | 该商品差评 | 该商品 + 窗口 |
| `TREND` / `get_trend` | 窗口末日四卡（有 sku 则用该 sku） | 近 7 天或本窗口折线（差评率；有 PSI 也可只画差评率，保持迷你图干净） | 可选 2 条 | 对象 + 窗口 |
| `NEGATIVE_REASON` / `get_negative_reasons` | 有总览则四卡，否则用 `matchedTotal` 等已有指标 | **差评标签占比饼图**（`negativeTags` 的 `negativeCount`，最多 6 个扇区，其余合并为「其他」） | 带标签的差评摘录 | 检索必带 `sentiment=差评` |
| `OVERVIEW` / `get_overview` | 全盘四卡 | 可选全盘近 7 天线；没有趋势数据就只出卡 | 全盘差评 | 看板可不带 sku |
| `ALERT_FOLLOW` / `get_alerts` | 预警对象指标（有则出），加上预警条数 | 可无图；有对象时可附该商品折线 | 对象差评 | 检索带对象；看板带对象 |

近 7 天定义：`windowEnd.minusDays(6)`～`windowEnd`，再与数据集区间取交。缺失日用 `null`，不要补 0（0 会变成「差评率为 0」的假象）。

条形图颜色建议：第 1 名（最差）`#ef4444`，第 2 名 `#f59e0b`，第 3 名 `#94a3b8`，与预览一致。折线主色 `#1e6fff`，末日点可用 `#ef4444` 强调。饼图用现有 `chartBase.color`。

没有对应数据的模块整块不渲染：没有 metrics 不出指标行，没有 charts 不出图区，没有 quotes 不出摘录，没有 links 不出按钮。不要画空白占位或「示例」徽章。

### 6.4 前端怎么画

`AnswerEvidence.vue` 按预览顺序：标题 → 指标卡（一行最多 4 张，`<1100px` 两列，`<640px` 单列）→ 图表区（两列，小屏单列，容器高 140px）→ 摘录 → `<details>` 数据来源 → 跳转。

迷你图只消费 `charts[]` 的 type / title / categories / series，前端不要改数据。窗口 resize 时 `chart.resize()`；组件卸载必须 `dispose`，会话切换时先销毁再画，避免预览脚本里那种残留实例。

跳转使用 `router.push({ path, query })`。点完后**不要自动收起**助手（用户可能还要对照），也不要再请求 `/nl/ask`。

---

## 7. 跳转参数与页面改动

统一用官方商品名 `skuName`（如「演示护肤精华A」）和窗口日期，不要传「精华A」或 `beauty-demo-0-a`（检索下拉对不上）。全盘总览可省略 `sku`。

### 7.1 评论检索：已支持，只需按合同传参

已有 `applyRouteQuery`。助手链接使用：

```
/#/search?sku=演示护肤精华A&sentiment=差评&startDate=2026-11-12&endDate=2026-11-12
```

本轮不必改检索页，除非联调发现官方名和 `s.code` 不一致（目前 `DimensionService` 两者相同）。若不一致，再补一层「用 name 反查 code」，不要在未发生时提前改。

### 7.2 看板：目前不支持 query，必须改

在 `Dashboard.vue` 增加与检索类似的 `applyRouteQuery` + `watch(() => route.query)`：

- 读取 `sku`、`startDate`、`endDate`、`period`。
- 有日期则写入 `filters.startDate` / `endDate`（不要被随后的 `applyDatasetDefaults` 覆盖；默认逻辑只在 query 没有日期时生效）。
- 有 `period` 用它，否则单日窗口时用 `day`，跨度超过 7 天可用 `week`。
- 有 `sku` 则写入 FilterBar 的 `sku`（value 同样是 `Product.sku` 官方名）。
- 应用到筛选后 `load()`。用户之后在看板上改筛选，只影响看板，不回写助手口径。

这是为了落实「去看板查看」，不是把看板筛选同步成助手问题，不违反原约束。

### 7.3 现有「查看该商品差评」

现有按钮与「去评论检索」重复。正式 UI 按预览只保留两个跳转按钮；「再问一次」可留在失败态或卡片底部次要位置，不要挤掉预览里的两个主按钮。

---

## 8. 改动清单

### 8.1 前端

| 文件 | 动作 |
| --- | --- |
| `frontend/src/composables/useAiAssistant.js` | 升级会话 v2、迁移、新对话 / 选中 / 删 / 清空；默认三条快捷提示；保存四段字段和 `evidence`。 |
| `frontend/src/components/AiAssistantPanel.vue` | 改成居中壳；拆出子组件；Esc、遮罩、日期挪到顶栏。 |
| `frontend/src/components/assistant/AssistantHistory.vue` | 新建。 |
| `frontend/src/components/assistant/AssistantMessage.vue` | 新建。兼容只有 `headline` / `points` 的旧历史。 |
| `frontend/src/components/assistant/AnswerEvidence.vue` | 新建。 |
| `frontend/src/components/assistant/AssistantMiniChart.vue` | 新建。 |
| `frontend/src/views/Dashboard.vue` | 读取 route.query 并应用到 FilterBar（第 7.2 节）。 |
| `frontend/src/api/index.js` | **默认不改** `nlAsk`。 |
| `frontend/src/App.vue` / `router/index.js` | 默认不改挂载和路由表。 |
| `frontend/src/styles/index.css` | 仅当需要抽公共变量时微改；助手样式优先放组件 scoped，按预览抄。 |

### 8.2 Java

| 文件 | 动作 |
| --- | --- |
| `ai/AiDemoModels.java` | 新增第 5.5、6.1 节字段和内部类；`Quote` 增加 `commentDate`。旧字段不要删。 |
| `ai/AiEvidenceAssembler.java`（新建） | 根据 facts / 工具 data / 意图组装 `EvidenceBlock`（指标、环比、图、摘录、来源、跳转）。 |
| `ai/AiDemoService.java` | `ruleAsk` / `agentAsk` 结束时调用组装器；为环比补前一日 overview；规则路径增加排名回退（见下）；填充四段字段；`pickQuotes` 补日期和标签。 |
| `ai/AiIntentResolver.java` / `AiQueryParser.java` | 规则路径要能识别「什么商品 / 哪个 / 最严重 / 最差 / 问题大 / 排名」并进入排名回退。不要取代 agent 主路径，只供开关关闭时使用。排序必须调用 `AiToolService` 的差评率降序，禁止默认 PSI 降序。 |
| `ai/AiToolService.java` | 供组装器复用 `get_sku_ranking` / trend / negativeTags，不要复制口径。 |
| `platform/ai/AgentAskResponse.java` | 若 Python 直接回四段字段，在此接收并转给 `NlResponse`。`evidence` 仍由 Java 组装，不信任模型编的图数据。 |
| 单测 | `AiEvidenceAssemblerTest`：精华A 2026-11-12 四卡为 30 / 18 / 60 / -33.33；无前一日则无 delta；排名图第 1 名是演示护肤精华A；禁止出现预览示例数。规则排名回退单测同样钉死顺序。 |

规则路径排名回退（P0 就要有）：当解析为排名类问题，或原话命中上述关键词时，调用与工具相同的 `get_sku_ranking(date, metric=badRate, limit=3)` 取数，再走 narrate / 结构化模板 + evidence。这样关掉 agent 也能回答「今天什么商品问题比较严重」，并出 Top3 图。

### 8.3 eagle-ai

| 文件 | 动作 |
| --- | --- |
| `eagle-ai/app.py` | 升级 `/v1/analyze` 提示词、`parse_model_content`、数字过滤、`template_analysis`，产出第 5 节结构。版本号若有行为变化可记为 0.5.0，文件头与 `APP_VERSION` 一致。 |
| `eagle-ai/agent.py` | 同样升级 `SYSTEM_PROMPT` 与最终 JSON 解析；闲聊结构不变，仍带固定引导。工具循环、超时、令牌逻辑按工具调用文档，不要趁机改。 |
| `eagle-ai/tests/test_contract.py` | 补结构化解析、数字过滤、模板四段、UNSUPPORTED 引导；旧的 30 / 18 / 60 / -33.33、RESOLVED、分散标签用例必须继续通过。 |

Python **仍然禁止连库**。不要在 Python 里画图或计算环比。

---

## 9. 接口字段示例（验收锚点）

请求（前端合同不变）：

```json
POST /api/ai/nl/ask
{"text": "今天什么商品问题比较严重", "date": "2026-11-12"}
```

成功响应（`code === 0` 的 `data`，规则回退时 `provider` 为 `rule`，`toolCalls` 为空；agent 开启则为 `agent` 且 `toolCalls` 含 `get_sku_ranking`）。下面只把精华A 当日数字当作真实锚点，其它对比商品的差评率用注释说明「以接口当时统计为准」，不要把预览示例抄进断言。

```json
{
  "intent": "RANKING",
  "utterance": "今天什么商品问题比较严重",
  "status": "OK",
  "provider": "rule",
  "explanationProvider": "python",
  "conclusion": "2026-11-12，问题最集中的商品是演示护肤精华A：当日差评率 60%（18 / 30），PSI 为 -33.33，已进入明显负向区间。",
  "headline": "2026-11-12，问题最集中的商品是演示护肤精华A：当日差评率 60%（18 / 30），PSI 为 -33.33，已进入明显负向区间。",
  "riskLevel": "high",
  "evidencePoints": [
    "演示护肤精华A 当日共 30 条评论，其中差评 18、好评 9、中评 3，差评率 60%。",
    "按口径计算，PSI = (9 - 18) / (9 + 18) × 100 ≈ -33.33，不含中评。"
  ],
  "causes": ["差评主要集中在接口返回的主要负向标签（以 evidence.quotes / negativeTags 为准）。"],
  "actions": [
    {"owner": "品类运营", "priority": "high", "text": "当天核查演示护肤精华A 的主要差评标签，对照宣传口径。"}
  ],
  "points": [],
  "skuName": "演示护肤精华A",
  "windowStart": "2026-11-12",
  "windowEnd": "2026-11-12",
  "metrics": {
    "totalComments": 30,
    "goodCount": 9,
    "midCount": 3,
    "badCount": 18,
    "badRate": 60.0,
    "psi": -33.33
  },
  "quotes": [],
  "sources": [],
  "toolCalls": [],
  "suggestedQuestions": [],
  "disclaimer": "模拟数据 / AI 生成说明，不代表真实消费者调查或功效结论",
  "tagDispersion": false,
  "evidence": {
    "skuName": "演示护肤精华A",
    "windowStart": "2026-11-12",
    "windowEnd": "2026-11-12",
    "metrics": [
      {"key": "totalComments", "label": "评论数", "value": 30, "unit": "条"},
      {"key": "badCount", "label": "差评数", "value": 18, "unit": "条"},
      {"key": "badRate", "label": "差评率", "value": 60.0, "unit": "%"},
      {"key": "psi", "label": "PSI", "value": -33.33, "unit": ""}
    ],
    "charts": [
      {
        "type": "bar",
        "title": "问题商品 Top3（按差评率）",
        "unit": "%",
        "categories": ["（第3名官方名，以接口为准）", "（第2名官方名，以接口为准）", "演示护肤精华A"],
        "series": [{"name": "差评率", "data": ["（以接口为准）", "（以接口为准）", 60.0]}]
      }
    ],
    "quotes": [],
    "sources": ["规则链路 get_sku_ranking(date=2026-11-12, metric=badRate)"],
    "links": [
      {"label": "去看板查看", "route": "/dashboard", "query": {"sku": "演示护肤精华A", "startDate": "2026-11-12", "endDate": "2026-11-12", "period": "day"}},
      {"label": "去评论检索", "route": "/search", "query": {"sku": "演示护肤精华A", "sentiment": "差评", "startDate": "2026-11-12", "endDate": "2026-11-12"}}
    ]
  }
}
```

「精华A今天怎么样」同一天的四卡数字必须同样是 **30、18、60%、-33.33**（允许 60.0 / 60.00），并应有近 7 天线（当日点为 60）。环比仅在前一日确实有数时出现，本验收不把某个环比值写成死锚点，以免数据重跑后对不上。

闲聊「随便聊聊天」：`status=UNSUPPORTED`，`suggestedQuestions` 恰好为「今天什么商品问题比较严重」「精华A今天怎么样」「口红差评在抱怨什么」，`evidence` 为空或缺失，页面可点击第一条并得到上面的精华A 结论。

---

## 10. 与工具调用文档的实施顺序

工具调用改造可以并行，但**本轮界面与回显不阻塞在 `EAGLE_AI_AGENT_ENABLED` 上**。建议顺序：

1. **先做本对话题的 P0**（居中窗口、会话历史、四段结构、规则链路上的 evidence、规则排名回退、看板 query、v1 迁移）。此时即使 agent 关闭，主路径「今天什么商品问题比较严重」「精华A今天怎么样」也能出专业回答和回显。
2. 工具调用文档的 P0/P1（六个工具、`/v1/agent/ask`、开关默认关）按原计划进行。agent 打开后，同一套 `AiEvidenceAssembler` 改为优先消费工具 `data`，前端不用再改合同。
3. 两边都改 `NlResponse` 时：以本文的 `conclusion` / `evidencePoints` / `evidence` 为准，保留工具调用文档已落地的 `provider` / `toolCalls` / `suggestedQuestions`。不要各加一套互不兼容的字段名。
4. eagle-ai 提示词只升级一次，同时满足「可 function calling」和「最终四段 JSON」。不要先改成新结构再被另一份文档改回 `headline+points`。

若同一周两份文档都要动 `AiDemoService.nlAsk` 和 `app.py`，先合入字段和组装器，再接 agent 开关，减少冲突。

---

## 11. 分阶段实施

必须按阶段交付。代码带中文注释。**每写完一个受影响的 HTTP 接口，立刻用 curl 测一遍**，记下请求、关键字段（30 / 18 / 60 / -33.33、`riskLevel`、`evidence.metrics`）、规则还是 agent。

### P0 — 先在规则链路上把窗口和回显做出来

1. 按第 12 节备份。
2. 前端：居中窗口 + 左侧历史 + 会话 v2 + 迁移 + 三条快捷提示 + Esc / 遮罩；四段渲染（没有新字段时降级为 `headline` / `points`）；`AnswerEvidence` 能画接口已给的 metrics / charts / quotes / sources / links。
3. Java：`NlResponse` 新字段；`AiEvidenceAssembler`；`pickQuotes` 补日期和标签；非 TREND 也算较上日（有数据才给）；规则排名回退（差评率降序）。
4. eagle-ai：`/v1/analyze` 与模板改为四段结构 + 数字校验；旧用例仍通过。
5. `Dashboard.vue` 读取 query。
6. 按第 13 节把能在 agent 关闭时做的验收全部跑完。

P0 结束时，不打开 `EAGLE_AI_AGENT_ENABLED`，问「今天什么商品问题比较严重」也必须点名演示护肤精华A，四卡数字正确，并出现 Top3 条形图。

### P1 — 与工具调用对齐、补齐图表类型

- agent 开启时，evidence 改走工具结果；`toolCalls` 映射为来源行；前端标签显示「工具调用」。
- 差评原因出饼图；单品 / 趋势的近 7 天线在规则和 agent 两条路都稳定。
- `agent.py` 最终 JSON 与 analyze 共用同一解析函数。
- 跳转在已有会话上反复点，看板筛选与助手日期互不污染。

### P2 — 有余力再做（未确认不要提前做）

- 来源行展示更友好的中文说明。
- 会话内「再问一次」的交互打磨、输入框自适应高度。
- 迷你图 resize 在抽屉动画结束后再调一次。
- 不要做流式、不要做后端历史、不要做导出。

---

## 12. 改前备份要求

开始改代码之前，在仓库根目录执行（不要提交备份目录）：

```bash
mkdir -p "采集页面修改前备份/ai-assistant-ui-$(date +%Y%m%d-%H%M%S)"
# 至少备份：
# frontend/src/components/AiAssistantPanel.vue
# frontend/src/composables/useAiAssistant.js
# frontend/src/api/index.js
# frontend/src/App.vue
# frontend/src/views/Dashboard.vue
# frontend/src/views/Search.vue
# backend/src/main/java/com/xiaomi/eagle/ai/
# eagle-ai/app.py
# eagle-ai/agent.py
# eagle-ai/tests/test_contract.py
```

提交说明里写备份路径。没有备份不要开工。

---

## 13. 验收清单

环境：前端常见 `http://localhost:5178` 或 `5173`，Java 8080，eagle-ai 8100。**P0 先关 `EAGLE_AI_AGENT_ENABLED` 验一轮**，再开开关（若工具调用已就绪）验一轮。面板日期或请求 `date` 写死 **2026-11-12**。数字对不上先查日期和进程，不要改口径凑数。每条写成「通过 / 失败 + 证据」。

### 13.1 布局与交互

1. 六页都能看到「分析助手」；点击后窗口居中，尺寸约为 80vw（最大 1200）× 80vh，有半透明遮罩；FAB 隐藏。
2. 点「收起」、点遮罩、按 Esc 都能关上；抽屉打开时第一次 Esc 只关抽屉。
3. 左侧 240px 历史，「＋ 新对话」、分组、选中态、单条删除、清空（有确认）。宽度拖到 900px 以下出现历史抽屉。
4. Enter 发送、Shift+Enter 换行；空发送有提示且不打接口；发送中有「正在根据统计结果生成说明…」。
5. 默认三条快捷问题与预览一致，均走 `/api/ai/nl/ask`，不走 `/ai/qa/ask`。

### 13.2 历史与迁移

6. 连续问两句，同一会话里出现两轮消息；左侧标题仍是第一句。
7. 刷新后会话还在（v2 键）。点历史只回看，网络面板不自动出现 `/nl/ask`。
8. 用一份旧的 `history.v1` 样例（至少 2 条）刷新，能迁到左侧列表；清空后再刷新不会被 v1 重新灌入。
9. 超过上限会被裁剪，当前正在看的会话还在。

### 13.3 四段结构、回显、数字

10. 「精华A今天怎么样」，`status=OK`，结论段可见，风险等级为高，依据里出现 **30 / 18 / 60% / -33.33**（允许 60.0、60.00）。指标卡这四个数字与接口 `evidence.metrics`、以及顶层 `metrics` 一致，不能和模型自己编的对不上。
11. 「今天什么商品问题比较严重」（agent 关闭也要过）：点名演示护肤精华A，四卡数字同上，出现 Top3 条形图且第 1 名为该商品、差评率 60%。不要出现预览里的示例差评率（如随意写死的 31、42），除非接口真实统计恰好等于它们。
12. 近 7 天线：当日点为 60；缺失日不得被画成 0%。
13. 摘录：2～3 条，含商品、日期、标签（有则显示），不是 `#id`。
14. 数据来源默认折叠，展开可见工具名或规则取数接口，无令牌、无完整内部 URL。
15. 「去评论检索」落到差评列表，筛选商品为演示护肤精华A、日期为 2026-11-12。「去看板查看」后看板筛选变为该商品、该日（或该窗口），`period=day`。从助手再问一句，日期仍是面板日期，不会被看板筛选改掉。
16. 前一日无数据的指标不显示环比箭头。有环比时评论量为中性色，差评率上升为红，PSI 上升为绿。

### 13.4 拒答、兜底、回归

17. 「随便聊聊天」：`UNSUPPORTED`，无编造差评率，3 条引导可点；点第一条得到第 11 条的结果。
18. 关掉模型或 Python 不可用：规则 / 模板仍给出四段结构（或至少结论 + 依据）和 evidence 数字，不 500，不编 75% 这种 facts 里没有的数。
19. AI 洞察简报仍可生成 / 查看；首页 `AiBriefCard` 仍只读缓存。`/#/qa` 仍落到简报。
20. 助手可见「模拟数据」声明和口径脚注。

建议 curl：

```bash
curl -sS -X POST http://127.0.0.1:8080/api/ai/nl/ask \
  -H 'Content-Type: application/json' \
  -d '{"text":"今天什么商品问题比较严重","date":"2026-11-12"}'

curl -sS -X POST http://127.0.0.1:8080/api/ai/nl/ask \
  -H 'Content-Type: application/json' \
  -d '{"text":"精华A今天怎么样","date":"2026-11-12"}'
```

单测：`mvn -Dtest=AiEvidenceAssemblerTest,AiIntentResolverTest,AiDemoServiceTest,AiToolServiceTest test`；`python3 -m unittest discover -s tests -v`（在 `eagle-ai/` 下）。

---

## 14. 风险

| 风险 | 为什么会发生 | 对策 |
| --- | --- | --- |
| 模型仍输出旧的 headline + points | 提示词或旧缓存 | 解析兼容旧字段并映射到四段；模板保证结构完整 |
| 模型编环比或编 Top3 数字 | 提示词允许心算 | 回显只信 Java；说明文字再跑数字白名单；禁止前端用模型句子画图 |
| 规则排名误用 PSI 降序 | `skuRanking` 默认越好越靠前 | 必须走 `AiToolService` 按 badRate 重排，单测钉死精华A 第一 |
| 环比在区间第一天或无数时变成 0 | 用 0 填空 | 无前一日则不输出 delta |
| 近 7 天缺日被画成 0% | 用 0 补点 | 用 `null` + `connectNulls: false` |
| 跳到检索却筛不出商品 | 传了「精华A」或 externalSkuId | 链接只用官方 `skuName` |
| 跳到看板没变化 | 看板还不读 query | P0 必须改 `Dashboard.vue` |
| v1 迁移后清空又被灌回 | 空 v2 被当成「未迁移」 | 独立 migrated 标记 |
| localStorage 配额 | 会话里存了图和摘录 | 上限 + 裁剪；写入失败不打断提问 |
| 居中窗口挡住读数 | 这是产品选择 | 必须能快速 Esc 收起；不要再叠加第二层全屏锁 |
| 与工具调用改动抢同一文件 | 两边都改 nlAsk / app.py | 按第 10 节先做组装器和字段，开关默认关 |
| provider 旧历史为 python / java | 字段含义已变 | 前端未知值原文展示；只映射 agent / rule |
| 预览示例被当成真数 | 预览明确标了示例 | 验收只钉精华A 30 / 18 / 60 / -33.33 |

---

## 15. 给实现者的自检清单

- [ ] 已按第 12 节备份，提交说明写了备份路径
- [ ] 未改 `/api/ai/nl/ask` 合同，未让前端打工具接口，未让 Python 连库
- [ ] 居中窗口、遮罩、Esc、左侧 240px 历史、小屏抽屉与预览一致
- [ ] 会话 v2 + v1 迁移 + 点历史不自动请求 + 每轮独立提问
- [ ] 默认三条快捷提示与预览一致；拒答三条引导与工具调用文档一致
- [ ] 回答为四段结构 + 风险等级 + 口径脚注；模板失败也是同结构
- [ ] `evidence` 由 Java 组装；指标卡数字与接口一致；图和摘录不是预览示例数
- [ ] 环比是较上日，无则不展示；评论量为中性色
- [ ] 规则路径在 agent 关闭时也能回答「今天什么商品问题比较严重」并给出 Top3 图
- [ ] 跳转：检索已带官方名和日期；看板已读 query
- [ ] 闲聊拒答可点击；模型关闭仍有结构化说明和回显；简报未坏
- [ ] 每个改动过的接口都有就地 curl / 单测记录
- [ ] 代码带中文注释

---

## 16. 明确不要做（再列一次）

- 不要做流式输出、不要把历史当多轮上下文发给模型、不要登录、不要后端历史库、不要导出。
- 不要删除简报或预置问答后端接口，不要把 AI 洞察改成聊天页。
- 不要把看板筛选自动同步成助手口径。
- 不要把密钥、内部令牌写进仓库、日志、来源行或 localStorage。
- 不要引入新 UI 库；不要把 ChartPanel 整块塞进对话。
- 不要把静态预览里标「示例」的数字当成正式口径。

完成本文后，全站助手的入口和 `/api/ai/nl/ask` 合同不变，但交互升级为预览中的居中会话窗，回答升级为带数据回显的专业四段结构。工具调用开关仍可默认关闭；关掉时规则链路必须能独立演示。
