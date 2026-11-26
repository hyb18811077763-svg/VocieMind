# 美妆 MVP · 全站分析助手实施文档

面向接手实现的编码 AI / 开发者。按本文改代码即可，不要自行扩大范围。

**目标**：AI 洞察的「提问」不再依赖预置问题页。改成全站可唤起的分析助手：点击弹出、可收起、有本机历史。提问走已接通的大模型链路（前端 → Java 取数 → `eagle-ai` / DeepSeek 解释）。

**确认前不要改代码。** 改之前先备份 `frontend/`（以及若动到后端时的对应文件）。本轮以前端为主，后端自然语言接口已存在，默认不改 Java / Python，除非验收时合同不够用（见第 8 节）。

---

## 0. 一句话全流程

用户在任意页面点击右下角「分析助手」→ 弹出面板（可收起，状态保持）→ 输入问题或点快捷提示 → 前端只调 `POST /api/ai/nl/ask`，body 为 `{ text, date }` → Java 用规则识别意图并计算 `facts` → Python（DeepSeek，失败回退模板）只写 `headline` + 三条 `points` → 前端展示结论、依据数字和原话 → 把这一轮问答写入本机历史。刷新页面后历史还在；点历史只是回看，不按当前看板筛选重出全区间总结。

```
任意页面 FAB
    └─ 分析助手面板（可展开 / 收起）
           ├─ 输入或快捷提示
           ├─ POST /api/ai/nl/ask   { text, date }
           │      Java: 意图 + 统计 facts（不把原句丢给模型自由发挥）
           │      eagle-ai: 只解释本次 facts（DeepSeek，失败回模板）
           └─ 渲染回答 + 写入 localStorage 历史
```

---

## 1. 现状（不要推倒重来）

前端是 Vue 3 + Vite + Element Plus + Hash 路由，入口布局在 `frontend/src/App.vue`（侧栏 + 顶栏 + `<router-view />`）。页面：

| 路由 | 页面 | 说明 |
| --- | --- | --- |
| `/#/dashboard` | 美妆舆情看板 | 指标下方已有 `AiBriefCard`，只读日报缓存，不跟筛选重出 |
| `/#/analysis` | 品类与商品分析 | 无助手 |
| `/#/search` | 评论搜索 | 无助手 |
| `/#/warning` | 预警中心 | 无助手 |
| `/#/ai` | AI 洞察 | 两个页签：「简报」+「提问（Q1–Q4 预置按钮）」 |
| `/#/admin` | 基础配置 | 无助手 |

相关文件：

- `frontend/src/App.vue`：全局壳，助手应挂在这里，这样所有页面都能用。
- `frontend/src/views/AiInsight.vue`：简报 + 预置提问，预置问题写死为 Q1–Q4，走 `GET /api/ai/qa` 与 `POST /api/ai/qa/ask`。
- `frontend/src/components/AiBriefCard.vue`：首页一行入口，只读 `GET /api/ai/reports`，点「查看完整简报」进 `/ai?tab=brief`。
- `frontend/src/api/index.js`：已有 `aiApi.getReport / generateReport / getQa / ask`，超时 90 秒的 `aiHttp`。**还没有** `nlAsk`。
- 路由里 `/qa` 会重定向到 `/ai?tab=qa`，`/reports` 到 `/ai?tab=brief`。

后端已具备自然语言入口，前端尚未使用：

- `POST /api/ai/nl/ask`，请求 `NlAskRequest(String text, LocalDate date)`。
- `text` 必填；`date` 可空，服务端回落到数据集默认扫描日（当前演示为 `2026-11-12`）。
- Java `AiIntentResolver` 只做规则识别，五类意图：`OVERVIEW` / `SKU_STATUS` / `TREND` / `NEGATIVE_REASON` / `ALERT_FOLLOW`。识别不了抛业务异常，文案类似：「目前只支持查看总览、某一商品、趋势变化、差评原因、预警跟进。示例：「精华A今天怎么样」「最近差评是不是在上升」」。闲聊（如「随便聊聊天」）必须被拒绝，不能编答案。
- 响应 `AiDemoModels.NlResponse`：`intent`、`utterance`、`headline`、`points`（3 条）、`answerText`、`metrics`、`quotes`、`sources`、`status`（`OK` / `NO_DATA` / `MODEL_UNAVAILABLE`）、`provider`、`disclaimer`、`skuName`、`windowStart` / `windowEnd`、`alertStatus`、`tagDispersion` 等。
- **本接口不落 H2 缓存**，每次现算。数字全部来自 Java 统计接口，模型只写说明。
- 统一响应仍是 `{ code, message, data }`，成功 `code === 0`。

预置问答 `POST /api/ai/qa/ask`（Q1–Q4）和简报 `POST /api/ai/reports/generate` **本轮不要删除**。前端不再把预置问答当作主入口；后端接口可保留，以免旧缓存和简报流程被破坏。

---

## 2. 产品形态（必须按此实现）

### 2.1 全局按钮与面板

- 所有已挂到 `App.vue` 的页面（含看板、分析、搜索、预警、AI 洞察、基础配置）右下角固定显示圆形/胶囊按钮，文案「分析助手」。
- 点击展开右侧（或右下）面板，不要跳路由、不要打开新页。
- 面板可收起：点按钮、点面板上的收起/关闭，回到只剩按钮。再打开时，面板内容和滚动位置尽量保持（至少历史和上次回答还在）。
- 展开/收起状态用 `sessionStorage` 记住，同一浏览器标签刷新后保持；不必跨标签同步。
- 使用 `position: fixed`，`z-index` 高于页面内容与表格，但不挡左侧菜单的点选。不要做全屏遮罩（避免挡住看板读数）；面板本身可有浅阴影。
- 面板建议宽度约 400–440px，高度约 `min(72vh, 640px)`，小屏可贴满右侧。
- 头部：标题「分析助手」、一枚「模拟数据 / AI 生成」标签、收起按钮。
- 中部：历史 + 当前对话（可滚动）。
- 底部：可选日期、输入框、发送按钮；空态或输入区上方放 4 个快捷提示（见 2.3）。
- 输入框支持 Enter 发送、Shift+Enter 换行；发送中禁用输入，展示 loading。
- 必须有空态、加载态、失败态（见第 6 节）。不要做流式打字效果。

### 2.2 提问规则

- **只走** `POST /api/ai/nl/ask`。不要为助手再调 `POST /api/ai/qa/ask`。
- 一次只问一件事。界面上可以连续出现多轮，但每一轮都是独立请求：只把这一次的 `text` + `date` 传给 Java，**不要把历史对话当作多轮上下文发给后端或模型**，以免模型引用上一轮数字或编造新数字。
- `date` 默认用 `dataset.defaultScanDate`（没有则 `defaultEndDate`）。面板里可放一个日期选择，范围限制在数据集 `startDate`–`endDate`。
- **不要把看板 / 分析页当前筛选（品类、渠道、商品、自定义区间）自动带进这次提问。** 助手口径以用户文本 + 面板日期为准，由 Java 解析。这是既有产品约束，不要破。
- 用户没说话就点发送：直接前端提示「请输入要分析的问题」，不打接口。

### 2.3 快捷提示（替代预置问题页）

原 Q1–Q4 不再作为 `/ai` 页的主交互。在助手里做成快捷按钮，**点击后把下面这句话写入输入框并立即按自然语言发送**（走 `/nl/ask`，不是 `/qa/ask`）：

| 原题号 | 发送的 text（不要改措辞，便于验收） |
| --- | --- |
| Q1 | 哪个商品最该优先处理 |
| Q2 | 保湿差评在抱怨什么 |
| Q3 | 11-12 预警该怎么跟 |
| Q4 | 口红差评主要在抱怨什么 |

日期仍用面板当前日期。Q3 文案已含 11-12，Java 会解析日期；不要在前端再改写这句话。

### 2.4 历史记录

- 只做本机历史，**不要**上登录，**不要**新建后端历史库 / 历史接口，**不要**把助手记录写入 H2 的 `AiQaCache`。
- `localStorage` 键名固定：`eagle.beauty.aiAssistant.history.v1`
- 最多保留 **50** 条，超出删除最早的。
- 每条至少包含：

```json
{
  "id": "本地唯一 id",
  "text": "用户原话",
  "date": "2026-11-12",
  "askedAt": "ISO-8601 本机时间",
  "intent": "SKU_STATUS",
  "status": "OK",
  "headline": "……",
  "points": ["……", "……", "……"],
  "answerText": "可选，接口返回则保存",
  "skuName": "演示护肤精华A",
  "windowStart": "2026-11-12",
  "windowEnd": "2026-11-12",
  "metrics": {},
  "quotes": [],
  "disclaimer": "……",
  "provider": "python",
  "errorMessage": null
}
```

- 成功（`code===0` 且有回答）和明确失败（接口拒绝、网络错误、`NO_DATA`）都写入历史，失败条要能看出是失败，并保存 `errorMessage`，不要假装有结论。
- 历史列表在面板内，按时间正序或最新在下（对话习惯：最新在下）。点击某条：滚动并展开该轮问答，**只回看，不再自动请求接口**。
- 提供「清空历史」。提供「再问一次」：仅当用户点了它，才用该条当时的 `text` + `date` 再调一次 `/nl/ask`，结果作为新的一条追加，不覆盖旧记录，也不改用当前看板筛选。
- 不要在历史里存密钥、Cookie、完整 raw HTTP。`quotes` 可以存，便于回看原话；单条过大时至少保证 `headline` / `points` / `metrics` 能回看。

### 2.5 AI 洞察页怎么改

- **保留「简报」**：生成日报 / 周报 / 重新生成、指标、结论、商品对比、原话、预警，逻辑不变。
- **去掉「提问」页签**和 Q1–Q4 按钮。不要留一个空的预置问答区。
- 若还需要引导，在简报页加一句：「要针对某个商品或问题提问，请打开右下角分析助手。」不要再做第二个输入框。
- 路由：`/qa` 改为重定向到 `/ai`（简报），不要再带 `tab=qa`。`/ai?tab=qa` 打开后只显示简报，忽略该参数。
- 侧栏「AI 洞察」保留，描述可改为「日报 / 周报要点」。
- 首页 `AiBriefCard` 保持只读缓存、不跟筛选变化。可选（非必须）：加一个「问助手」按钮，仅负责打开全局面板，不在卡片里做提问。

---

## 3. 前端怎么改（本轮主工作）

建议新增，而不是把 900 多行的 `AiInsight.vue` 再堆大：

| 文件 | 动作 |
| --- | --- |
| `frontend/src/api/index.js` | 给 `aiApi` 增加 `nlAsk: (data) => aiHttp.post('/ai/nl/ask', data)`，继续用 90 秒超时的 `aiHttp`。 |
| `frontend/src/composables/useAiAssistant.js` | 新建。面板开关、当前日期、历史读写、发送、再问一次、清空。可做成模块级单例或 `provide/inject`，保证各页共用同一份状态。 |
| `frontend/src/components/AiAssistantPanel.vue` | 新建。按钮 + 面板 UI。 |
| `frontend/src/App.vue` | 在布局根节点内挂上 `<AiAssistantPanel />`（与 `eagle-main` 平级或放在根 `div` 末尾）。 |
| `frontend/src/views/AiInsight.vue` | 删除提问页签及相关 Q1–Q4 状态/方法（`ask`、`peekFirst`、`questions` 等若只给提问页用则删掉）。简报逻辑原样保留。 |
| `frontend/src/router/index.js` | `/qa` 重定向改为 `/ai`（或 `/ai?tab=brief`）。 |
| `frontend/src/App.vue` 菜单文案 | 「简报与提问：先结论，后证据」改为简报导向文案。 |

实现约束：

1. **错误提示不要重复弹两次。** 现在 `aiHttp` 拦截器失败会 `ElMessage.error`。助手面板自己也要展示错误。二选一：为 `nlAsk` 使用不自动 toast 的实例，只在面板里展示；或保留 toast，面板只显示简短失败条。推荐前者，避免连点快捷提示时刷屏。
2. 展示优先级：`headline` + `points`（最多三条）。没有 `points` 时再退到 `answerText`。底下用紧凑方式展示窗口日期、`skuName`、关键 `metrics`（评论量、差评数、差评率、PSI、预警状态等有则显示）、最多几条 `quotes`。标明「数字来自统计接口」。
3. `status === 'NO_DATA'`：展示接口「没有给出依据」，不要编结论。
4. `status === 'MODEL_UNAVAILABLE'`：可以展示接口数字和兜底说明，并标明模型不可用。
5. `tagDispersion === true` 时给「差评点分散，不宜单一归因」的标记。
6. `alertStatus === 'RESOLVED'`（以及中文「已解决」）必须能看出来是已解决，不能画成待办。
7. 可提供「查看该商品差评」：有 `skuName` 时跳到 `/search`，query 带上 `sku`、`sentiment=差评`、`startDate=windowStart`、`endDate=windowEnd`。这是跳转，不是在助手里重算。
8. 不要引入新的 UI 库。用现有 Element Plus（按钮、输入、日期、tag、loading）+ 现有色板（参考 `styles/index.css`、首页卡片的白底与边框 `#e6eaf2`）。
9. 不要把助手做到每个 `view` 里各写一份。
10. `dataset` 已在 `App.vue` 里 `provide('dataset')`，助手直接 `inject`，不要重复请求。

---

## 4. 后端与 Python（默认不改代码）

全流程里这两段已经存在，实现时先对接，不要重写：

1. Java：`AiDemoController.nlAsk` → `AiDemoService.nlAsk` → `AiIntentResolver.resolve` → 按意图取数组装 facts →（开关打开时）`PlatformAiFacade` / `POST http://127.0.0.1:8100/v1/analyze`。
2. Python：`eagle-ai` 的 `call_model()` 已接 DeepSeek；`EAGLE_PYTHON_AI_USE_MODEL=1` 且已配置 `DEEPSEEK_API_KEY` 时走模型；数字校验失败或请求失败回退规则模板。Python **禁止连库**。
3. Java 需继续带环境变量：`EAGLE_PLATFORM_AI_PROVIDER=python`、`EAGLE_PYTHON_AI_BASE_URL=http://127.0.0.1:8100`、`EAGLE_PLATFORM_AI_REPORTS_VIA_PORT=true`。本轮不要改这些默认值，也不要为了助手去动清洗库开关。

只有出现下面情况才允许动后端，且只做最小补丁，并在实现说明里写清：

- `/nl/ask` 的错误码或空 `text` 处理让前端无法区分「闲聊拒绝」和「服务挂了」；
- 响应缺 `headline` / `points`，导致助手无法展示（此时前端应先用 `answerText` 兜底，仍不够再考虑后端）。

不要新增历史查询 API，不要改意图枚举以外的「自由多轮」，不要接流式（SSE / WebSocket），不要让 Python 直接读 MySQL / H2。

---

## 5. 实现顺序（按此交付，不要只做一半）

**P0-A 助手壳 + 接线（先能在所有页提问）**

- 备份 `frontend/`。
- 增加 `aiApi.nlAsk`、`useAiAssistant`、`AiAssistantPanel`，挂到 `App.vue`。
- 实现展开/收起、输入发送、loading、基本回答渲染、localStorage 历史。
- 此时可以暂时保留 `/ai` 的提问页签，但新助手必须已经能用。

**P0-B 去掉预置提问页**

- 删除 `AiInsight.vue` 提问页签与相关代码。
- 改路由 `/qa`、忽略 `tab=qa`，改侧栏描述。
- 把 Q1–Q4 文案做成助手快捷提示（走 `/nl/ask`）。

**P0-C 体验补全**

- 空态、失败态、`NO_DATA` / 模型不可用 / 闲聊拒绝的文案。
- 清空历史、点击回看、再问一次。
- 日期选择；「查看该商品差评」跳转。
- （可选）首页简报条加「问助手」。

**P0-D 按第 7 节全部验收**，把结果写进提交说明（哪些是浏览器里点过的，哪些只是接口）。

三步可以在一次改动里做完，但验收必须覆盖 A+B+C，不能只交一个按钮。

---

## 6. 文案与状态

- 全局提示保留「模拟数据 / AI 生成」，不要删除现有声明。
- 空态：「问问某个商品、差评原因或预警该怎么跟。例如：精华A今天怎么样。」
- 加载：「正在根据统计结果生成说明…」（不要写「正在思考」「正在调用某某模型」）。
- 闲聊/不支持：展示后端返回的 `message`，不要补一篇分析。
- 网络失败：「这次没有得到分析结果，统计数字仍以页面图表为准。」
- 面板顶部或回答底部可显示当前口径：「分析日期 YYYY-MM-DD」，避免用户以为跟了看板筛选。

---

## 7. 验收（必须实际跑，不要只看代码）

环境：前端开发服务（本机常见为 `http://localhost:5178` 或官方 `http://localhost:5173`）、Java `8080`、`eagle-ai` `8100`，且 Java 已打开 python 分析端口开关。不要为验收去改业务代码开关以外的东西。

1. **全站入口**：在看板、分析、搜索、预警、AI 洞察、基础配置六个页面都能看到「分析助手」按钮；点击打开同一块面板，收起后再打开内容还在。
2. **主路径**：日期选 `2026-11-12`（或默认扫描日就是这一天），问「精华A今天怎么样」。应返回 `status=OK`，结论里能看到 **30** 条评论、差评 **18**、差评率 **60%**（或 `60.00%` / `60.0`）、PSI **-33.33** 一类与 Java 口径一致的数字。文案可以是模型写的，但数字不能是编的。
3. **拒绝闲聊**：问「随便聊聊天」，应失败提示（不生成分析），可出现在历史里但标记为失败。
4. **快捷提示**：分别点 4 个快捷按钮，均走 `/nl/ask`（在浏览器网络面板核对该 URL，而不是 `/ai/qa/ask`）。第四条「口红差评主要在抱怨什么」应能给出口红相关说明；第三条预警类回答若状态为已解决，不得写成待办。
5. **历史**：刷新浏览器后，上述成功提问还在。点击某条只回看，网络面板不应自动再发 `/nl/ask`。点「再问一次」才会新增一条。清空后列表为空，刷新仍为空。
6. **不跟筛选**：在看板改筛选条件后再打开助手，历史和默认日期不变，也不自动重出全区间总结。
7. **预置页已撤**：`/#/ai` 不再出现「提问」页签和 Q1–Q4 按钮；简报仍可生成/查看。访问 `/#/qa` 落到简报，不报错。
8. **简报未坏**：首页 `AiBriefCard` 仍只读缓存；AI 洞察页生成日报/重新生成仍可用。
9. **声明**：助手可见「模拟数据」相关说明。
10. 若 DeepSeek 不可用，应回退模板或给出模型不可用提示，**不能**把整个 Java 服务打挂，也不能编一套对不上的数字。

把每条写成「通过 / 失败 + 证据」（接口 JSON 关键字段或页面现象）。数字对不上就先查是不是没带 `date`、或 Java/Python 没启动，不要改口径去凑数。

---

## 8. 明确不要做

- 不要做流式输出、多轮上下文（把上一轮回答再发给模型）、导出、邮件、登录、ES、把 MySQL 换成主库。
- 不要新建 Python 服务，不要让助手直打 `8100`。
- 不要删除后端 Q1–Q4 / 简报缓存接口，不要把简报页改成聊天页。
- 不要把看板筛选自动同步成助手问题口径。
- 不要把历史存进仓库、文档或聊天记录里的密钥位置；不要打印 `DEEPSEEK_API_KEY`。
- 不要顺手做「数据起伏重分布」或「首页要点轮播改版」（另有文档，未单独确认前不动）。
- 不要引入新的状态管理库；已有 Pinia 可以不用，用 composable 单例即可。

---

## 9. 给实现者的自检清单

- [ ] 已备份 frontend
- [ ] `aiApi.nlAsk` 已接 `POST /api/ai/nl/ask`
- [ ] 助手挂在 `App.vue`，六页都能打开
- [ ] 可收起，刷新后展开状态按 sessionStorage，历史按 localStorage
- [ ] 预置提问页已撤，快捷提示走自然语言接口
- [ ] 「精华A今天怎么样」数字为 30 / 18 / 60% / -33.33
- [ ] 闲聊被拒绝；历史回看不自动重请求
- [ ] 简报与首页入口仍然只读/按按钮生成
- [ ] 验收记录已写清

完成本文后，AI 洞察的「问」在全站助手里完成；「看日报/周报」仍在 AI 洞察页。两条链路不要混成一个接口。
