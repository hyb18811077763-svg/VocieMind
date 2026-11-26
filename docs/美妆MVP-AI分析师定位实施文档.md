# 美妆 MVP · AI 分析师定位实施文档

> 状态：需求已确认，**确认前不要改代码**。本文给其他 AI 直接开工用。
> 预览（必须先打开对照）：`docs/美妆MVP-AI分析师定位静态预览.html`（也在下载目录）。三个场景：看板今日研判 / 预警页 AI 解读 / 追问窗口。布局、字段名、按钮文案、口吻必须与预览一致，不要自行改成「客服助手」话术。
> 核对代码日期：2026-11-13。代码在 `/Users/hanyongbo/就业项目/mvp`。本文「现状」均对照此时仓库，不要按更早文档里的「还没做」来推倒重来。
> 时区：展示给用户的时间用 Asia/Shanghai（UTC+8），不要把带 Z 的时间原样贴到页面上。

---

## 交接说明（必须先读）

把本需求交给其他 AI 时，**下面 6 份要一起给**，缺一份就不要开工：

| 文档 | 作用 | 是否被本文覆盖 |
| --- | --- | --- |
| **本文**《美妆MVP-AI分析师定位实施文档》 | 定位、三层入口、今日研判、AI 解读、追问上下文、口吻与命名、实施顺序 | — |
| 《美妆MVP-AI分析师定位静态预览.html》 | 三个场景的布局与文案基准 | 不替代，实现时对着预览做 |
| 《美妆MVP-AI运营建议规则库初版.md》（已定稿） | 标签映射、动作原文、阈值、精华A 入选 5 条 | **不覆盖**。动作清单仍以规则库 + `action-playbook.yml` 为准，本文不得另编动作 |
| 《美妆MVP-AI运营建议实施文档.md》 | 选择算法、YAML、第 7 个工具、模型只能挑 `actionId` | **不覆盖**，必须遵守 |
| 《美妆MVP-AI工具调用改造实施文档.md》 | 先走模型再调只读工具、数字白名单、agent 开关与回退 | **不覆盖**。追问仍走 `POST /api/ai/nl/ask` |
| 《美妆MVP-AI助手界面与数据回显实施文档.md》 | 居中窗口、左侧会话历史、数据回显合同、跳转 query | **部分覆盖**（见下表） |

另外两份不必作为本轮主输入，但不要与之冲突：

- 《美妆MVP-全站分析助手实施文档.md》：全站入口、只调 `/nl/ask`、本机历史、不跟筛选。这些原则仍在；文案与快捷问题以本文为准。
- 仓库里的 `backend/src/main/resources/ai/action-playbook.yml`：规则库的可运行版本，改动作只改它。

### 本文覆盖（覆盖之前文档里的对应条款）

实现时以本表「改为」为准，不要再按旧文档原句验收：

| 旧约定（助手界面 / 全站助手 / 运营建议） | 本文改为 |
| --- | --- |
| 产品名「分析助手」，FAB 文案「分析助手」，窗口标题「分析助手」 | 「AI 分析师」；窗口标题「AI 分析师 · 追问」 |
| 定位是问答助手，空态「问问某个商品…」，快捷问题是「今天什么商品问题比较严重 / 精华A今天怎么样 / 口红差评在抱怨什么」 | 定位是舆情分析师：主动产出、人来追问。快捷追问改为「为什么精华A 风险最高 / 和前一天比呢 / 哪个动作最先做」（有研判上下文时） |
| 回答四段：结论 / 依据 / 原因分析 / 建议动作 | 研判报告四段：**结论 / 证据 / 影响 / 建议**。数据回显仍保留，建议跟进卡仍按规则库 |
| 新对话、placeholder「例如：今天什么商品问题比较严重」 | 「新追问」、placeholder「追问这条研判…」 |
| `/ai` 页继续叫「AI 洞察」，只保留旧简报三张卡 | P2 改为「研判中心」，展示完整研判与历史日期（方案见第 12 节） |
| 首页 `AiBriefCard` 是指标下方的一行「AI 要点」轮播，点了去 `/ai` 看旧简报 | 替换为筛选条下方、指标卡上方的「今日舆情研判」卡（结论+风险、Top3、分层建议），不跟看板筛选 |

未列出的条款（工具循环、`allowed_numbers`、规则库阈值、回显由 Java 组装、历史只存本机、不把对话历史传给模型等）一律继续有效。

---

## 0. 一句话全流程

AI 从「等人来问的助手」改成「主动产出的舆情分析师」。打开看板就能看到当日研判；在预警行或图表旁可以就地解读；需要深挖时再打开追问窗口，并且带着这条研判的上下文。数字和动作仍由 Java + 规则库给出，模型只写解读文字；模型关掉或超时，用同一结构的模板，演示不能挂。

```mermaid
flowchart TD
  A[进入看板] --> B[GET /api/ai/insight/daily?date=扫描日]
  B -->|有缓存| C[渲染今日舆情研判卡]
  B -->|无缓存| D[展示未生成]
  D --> E[用户点生成今日研判]
  E --> F[POST /api/ai/insight/daily/generate refresh=false]
  C --> G[追问这条研判]
  C --> H[查看完整研判]
  I[预警行或图表卡 AI 解读] --> J[POST /api/ai/insight/explain]
  J --> K[右侧 420px 抽屉：结论/证据/影响/建议 + 指标]
  G --> L[打开追问窗口，带 context]
  K --> L
  L --> M[POST /api/ai/nl/ask 可选 context]
  M --> N{agent 开关}
  N -->|开| O[eagle-ai 调只读工具]
  N -->|关或失败| P[规则意图 + 规则库]
  O --> Q[Java 校验数字与 actionId]
  P --> Q
  Q --> R[研判口吻四段 + 数据回显]
  F --> S[Java 算 Top3 与规则库动作]
  S --> T[模型只写 summary / evidence / impact]
  T -->|失败| U[模板同结构回退]
  T --> V[写入 H2 缓存 DAILY_INSIGHT]
  U --> V
```

---

## 1. 背景与定位变更理由

现有能力已经能回答统计问题、给出规则库建议，并在居中窗口里做数据回显。但主入口仍是右下角「分析助手」聊天窗，用户必须先想好怎么提问，形态上像客服。看板用户（运营、品控）真正要的是：**今天该关注什么、为什么、谁去处理**，而不是再开一轮问答。

底子没有歪：工具调用、四段结构、数据回显、运营建议规则库都是分析师该有的能力。这次改的是**入口、主动产出和口吻**，不是推倒重做取数。

三层能力（按优先级）：

1. **主动洞察**：看板顶部「今日舆情研判」卡，打开就能看，不用提问。
2. **页面内嵌解读**：预警行、看板图表卡旁的「AI 解读」，数据在哪解读就在哪。
3. **追问工具**：居中窗口降为对上述结论的深挖，引导语从「有什么可以帮你」改成「追问这条研判」。

---

## 2. 目标与非目标

### 2.1 必须做到

- 看板在筛选条下方、指标卡上方展示「今日舆情研判」卡：结论 + 风险等级、重点关注商品 Top3、分层建议跟进、追问 / 查看完整研判。
- 首页进入只 **GET 缓存**，不自动打模型、不自动 `generate`。没有缓存就显示「未生成」，由用户点生成。
- 「重新生成」才覆盖缓存；研判日期固定为数据集 `defaultScanDate`（演示里通常是 2026-11-12），**不跟看板筛选**（品类 / 品牌 / 渠道 / 商品 / 周期）。
- 预警行增加「AI 解读」，右侧 420px 抽屉展示该对象的结论 / 证据 / 影响 / 建议 + 指标，底部「继续追问」。
- 追问窗口保持居中 80vw（最大 1200px）× 80vh、左历史 240px、中对话；标题改为「AI 分析师 · 追问」；从研判卡或抽屉跳入时，顶部显示引用条，并把可选 `context` 传给 `/nl/ask`。`context` 只用于补商品 / 日期和展示引用条，**每轮提问仍独立，不把历史消息传给模型**。
- 回答统一用研判报告口吻，禁用客服寒暄。客服只是规则库里的执行部门之一，不能写成客服机器人。
- Top3 由 Java 按差评率 / 预警排序，**禁止**直接使用 `StatisticsService.skuRanking` 的默认顺序（PSI 从高到低，越好越靠前）。
- 建议动作必须来自规则库，模型不得自创 `actionId`。数字必须能在本轮 facts / 工具结果里对得上，对不上就回退模板。
- 模型关闭、超时或校验失败时，仍能生成同一结构的研判（模板），演示不挂。
- 页面标明模拟数据；AI 研判仅供参考，不替代统计数字，也不替代人工决策。

### 2.2 明确不要做

- 不要做流式输出、登录、工单系统、邮件 / 短信通知、把对话历史上后端或写入 H2、导出研判 PDF / Excel。
- 不要让 AI 替代统计：差评率、PSI、排名、预警阈值全部由 Java 计算，模型不准心算、不准编数字。
- 不要把看板筛选同步成研判口径，也不要在进首页时悄悄打模型「预热」。
- 不要新建 Python 服务，不要让前端直打 `8100`，不要让 Python 直连数据库。
- 不要删除现有 `GET /api/ai/reports`、`POST /api/ai/reports/generate`、`POST /api/ai/nl/ask`、Q1–Q4 缓存接口；旧简报缓存（`DAILY` / `WEEKLY`）必须继续可读，避免首页旧入口和 `/ai` 页在 P2 完成前崩掉。
- 不要把预览里「演示粉底液A / 演示口红A」的 **示例**数字（差评率 28%、22% 等）写进接口或正式页面。那两张卡在预览里已标明「示例」，只是布局占位。
- 不要做自动下架、自动工单、医疗诊断或功效承诺。
- 不要扩大工具写权限；工具继续只读。

---

## 3. 现状（已对照真实代码，不要推倒重来）

### 3.1 已经落地、本轮要复用的部分

| 能力 | 现状 |
| --- | --- |
| 全站居中助手 | `AiAssistantPanel.vue` + `useAiAssistant.js` 已是 FAB → 遮罩 → 80vw 居中窗，左历史 240px、中对话，会话存 `eagle.beauty.aiAssistant.sessions.v2`，只调 `POST /api/ai/nl/ask`，不传历史 |
| 结构化回答与回显 | `AssistantMessage.vue` / `AnswerEvidence.vue` 已有结论、风险徽章、分层建议、指标卡、迷你图、摘录、来源、建议跟进卡、跳转。前端已按最多 5 条动作、P0 / P1 / P2 渲染 |
| 工具调用 | `AiToolService` 已有 7 个只读工具（含 `get_sku_ranking` 按差评率、`get_action_playbook`）。`eagle-ai/agent.py` 已实现工具循环。开关 `EAGLE_AI_AGENT_ENABLED` 默认关，失败回退规则意图 |
| 规则库 | `action-playbook.yml` + `ActionPlaybookService` 已按定稿运行；`normalizePriority` 已把 P0 与 high 对齐，不再把 P0 误判成「中」 |
| 简报缓存 | `GET /api/ai/reports?type=DAILY&date=` 只读 H2（`AiReportCache`，唯一键 `report_type + cache_date`）；`POST /api/ai/reports/generate` 在 `refresh=false` 时命中缓存，`refresh=true` 才覆盖。首页 `AiBriefCard` **只 GET、不 generate**，日期用 `defaultScanDate`，不跟筛选 |
| 优先商品算法 | `AiDemoService.pickPriority` 已按「有预警且样本 ≥ 20 > 差评率最高且样本达标 > 其余差评率最高」，**没有**用 PSI 高低当优先商品。`ActionPlaybookService.topSku` 也走差评率排序 |
| 看板跳转 | `Dashboard.vue` 的 `applyRouteQuery()` 已读取助手带来的 `sku` / `startDate` / `endDate` / `period`，前序文档里「看板不读 query」已经过时 |
| `/ai` 页 | `AiInsight.vue` 已去掉提问页签，只做日报 / 周报简报：进页只读缓存，点「生成 / 重新生成」才请求。菜单名仍是「AI 洞察」 |
| 预警页 | `Alert.vue` 已有扫描、列表、600px「核查处置」抽屉，文案与预览接近 |

### 3.2 对照预览，代码里还缺或必须改的地方

| 项 | 现状 | 本轮要求 |
| --- | --- | --- |
| 今日研判卡 | `AiBriefCard` 在指标卡**下方**，是一行「AI 要点 · 日报」轮播，点「查看完整简报」跳到旧 `/ai` 页 | 换成预览里的大卡，放在筛选条下、指标卡上；结构见第 5.1 节 |
| 今日研判接口 | 只有旧 `ReportResponse`（`insights.priority/change/follow` + `headlines`），没有 Top3 列表、没有分层 `actions`、没有 `riskLevel` / `impact` | 新增 `GET /api/ai/insight/daily` 与 `POST .../generate`，缓存类型与旧 `DAILY` 分开，避免污染旧简报 |
| AI 解读 | 预警操作列只有「核查处置」；图表卡没有「AI 解读」；没有抽屉组件，也没有 explain 接口 | 新增解读接口与 420px 抽屉；预警「AI 解读」与「核查处置」并存，不要替换处置流程 |
| 追问上下文 | `NlAskRequest` 只有 `text`、`date`；`sendQuestion` 不传 context；窗口无引用条；快捷问题仍是旧三句开放提问 | 增加可选 `context`、引用条、快捷追问；历史 session 增加 `context` 字段 |
| 命名与口吻 | FAB / 标题仍是「分析助手」；回答小标题仍是「依据 / 原因分析 / 建议动作」；`agent.py` 系统提示仍是「你是美妆评论分析助手」；`app.py` 的 `/v1/analyze` 仍要 `causes`，部门示例仍有「品类运营 / 质检」 | 改名 + 改四段为结论 / 证据 / 影响 / 建议；提示词改分析师口吻 |
| 菜单 `/ai` | 路由 `meta.title` 与菜单是「AI 洞察」，页面是旧三卡简报 | P2 改为「研判中心」（第 12 节）；P0 先不要把旧简报拆掉 |
| 规则回退文案 | `structuredTemplate` 在没有规则库动作时仍可能写出「品类运营 / 质检」 | 模板动作也要优先走规则库；库为空时用「相关同学」，不要回流旧部门名 |
| `AiReportCache.report_type` 长度 | 列长度 **16**。`DAILY_INSIGHT` 为 13，可用；若把 `ALERT:123:...` 拼进该列会超长被截断 | 今日研判用 `DAILY_INSIGHT`；解读缓存**另建表或加长字段**，禁止静默截断 |

### 3.3 预览与实现必须分清的示例数据

预览里以下数字是**验收锚点**（演示护肤精华A，2026-11-12，来自真实统计口径）：

- 评论 30，差评 18，好评 9，中评 3，差评率 60%，PSI ≈ -33.33（口径 `(好评 − 差评) / (好评 + 差评) × 100`，不含中评）
- 与 2026-11-11 持平（评论量、差评率、PSI 环比为 0）
- 已达差评率 40%、样本不少于 20 的预警线
- 18 条差评分散在 9 个负向标签，各 2 条、各占 11.11%
- 规则库入选 5 条：`tolerance-cs-callback-24h`、`tolerance-qc-batch-24h`、`packaging-seal-improve-2w`、`efficacy-detail-rewrite-2w`、`sku-watch-badrate-3d`

预览里 Top3 的第 2、第 3 名（演示粉底液A 差评率 28%、演示口红A 22%）以及追问里「近 7 天差评率」折线，都标了「示例」，**实现时必须换成 Java 算出的真实第 2、第 3 名和真实近 7 日数据**；不够 3 个有评论的商品就少展示，禁止用预览占位数字补齐。

---

## 4. 功能需求（用户故事 + 验收标准）

### US-1 打开看板就能看到今日研判

作为运营，我希望进入美妆舆情看板后，在不用提问的情况下看到当天该优先处理谁、风险有多高、建议谁去跟进。

验收：

- 卡在筛选条下方、四张指标卡上方，标题为「今日舆情研判」，带「研」标和风险徽章。
- 日期为 `defaultScanDate`（演示 2026-11-12），改看板筛选不会让这张卡重新请求或改口径。
- 首次进入只发 `GET /api/ai/insight/daily`，网络面板不应出现 `generate` 或模型调用。
- 有缓存时：结论首句点名演示护肤精华A，并出现 30 / 18 / 60% / -33.33；Top3 第一名是演示护肤精华A，且这四个数字正确；建议区为立即 2 条 P0、短期 2 条 P1、观察 1 条 P1，`actionId` 与规则库一致。
- 无缓存：显示未生成，主按钮为「生成今日研判」；「追问这条研判 / 查看完整研判」禁用。
- 点「重新生成」才发 `POST .../generate` 且 `refresh=true`，生成后 `generatedAt` 更新，再次 GET 读到新内容。
- 模型关闭时也能生成，状态为 `MODEL_UNAVAILABLE` 或等价标记，数字和 5 条动作仍在，页面提示「模型不可用，数字为接口值 / 建议来自规则库」。

### US-2 查看完整研判并可追问

作为运营，我希望看到比卡片更完整的证据与影响，并就这份研判继续追问。

验收：

- 「查看完整研判」打开预览同款完整报告（结论 / 证据 / 影响 / 建议 + 指标 + 脚注），Esc 或点遮罩关闭。
- 「追问这条研判」打开居中窗口，顶部引用条为「基于：2026-11-12 今日舆情研判 · 演示护肤精华A · 风险 高」（日期与对象以实际缓存为准）。
- 快捷问题为三句追问，发送走 `/nl/ask` 并带 `context.source=DAILY_INSIGHT`。

### US-3 预警行就地解读

作为品控，我希望在预警队列里点某一行的「AI 解读」，直接看到这条预警的研判，而不必先组织提问。

验收：

- 操作列同时有「AI 解读」和「核查处置」；点解读打开右侧 420px 抽屉，核查处置仍走原来的 600px 抽屉，互不替换。
- 抽屉标题「AI 解读 · {对象简称或商品名} 预警」，元信息含对象、统计日期、等级、记录状态。
- 正文为结论（含风险）、证据、影响、建议，下方四张指标卡（评论 / 差评 / 差评率 / PSI）。精华A 2026-11-12 的数字与 US-1 相同。
- 记录状态为已解决时，结论必须写明已解决，同时说明指标仍为高风险，不得把已解决写成待办，也不得因已解决就把风险改成低。
- 「继续追问」打开追问窗并带 `context.source=EXPLAIN`。
- 同一对象 + 同一日期再次打开，若已有缓存则不重复打模型（可用 GET 或 POST 命中缓存）。

### US-4 图表卡解读（P2）

作为运营，我希望在「情感趋势 / 讨论热点 / 预警说明」标题旁点「AI 解读」，就这张图的口径得到研判。

验收：看板三张卡右上角有「AI 解读」按钮，打开同一套抽屉，`targetType=CHART`，`chartKey` 分别为 `trend` / `hot` / `alert`。解读必须声明图表口径（例如趋势图是当前筛选的周汇总，不是精华A 单日研判依据），不得把筛选后的全盘数字说成单品数字。

### US-5 追问保持分析师角色

作为运营，我希望追问「为什么风险最高 / 和前一天比呢 / 哪个动作最先做」时，得到研判报告而不是客服式答复。

验收：

- 窗口标题「AI 分析师 · 追问」，FAB「AI 分析师」，「＋ 新追问」，输入框「追问这条研判…」。
- 回答小标题为结论 / 证据 / 影响 / 建议，可带数据回显与建议跟进卡。
- 不出现「您好，我是客服 / 很高兴为您服务 / 请问还需要什么帮助」一类寒暄。
- 建议中的客服只作为执行部门出现，并写明「客服只是执行部门之一」或等价脚注。
- 闲聊（如「随便聊聊天」）仍 `UNSUPPORTED` 并给引导，不编研判。
- 刷新后会话还在；点历史只回看，不自动请求；`context` 随 session 一起保存，回看时引用条还在。

### US-6 旧能力不坏

验收：旧 `GET /api/ai/reports` 与 `/ai` 页生成日报 / 重新生成仍可用；`POST /api/ai/nl/ask` 不带 `context` 的提问仍能答；规则库工具与数字白名单仍有效；看板 query 跳转仍生效。

---

## 5. 页面规格（必须与静态预览一致）

配色与圆角沿用现有 eagle 变量（`--eagle-primary #1e6fff`、`--eagle-teal #00b4a6`、`--eagle-navy #0a1d38` 等），不要另做一套皮肤。

### 5.1 场景一：看板 · 今日舆情研判卡

位置：`FilterBar` 与 `.metric-grid` **之间**（预览如此；现在的 `AiBriefCard` 在指标下方，要挪走并替换）。

结构（从上到下）：

1. **标题行**：左「研」标 + 「今日舆情研判」+ 风险徽章（`风险：高 / 中 / 低`，样式 `risk--high/mid/low`）+ 标签「统计日期 YYYY-MM-DD」。右按钮：「追问这条研判」（实心主按钮）、「查看完整研判」（幽灵按钮）。有缓存后可另加文字按钮「重新生成」，避免误触。
2. **结论条**（`.brief-lead`）：1 段加粗首句 + 展开说明。精华A 示例首句：「**2026-11-12，需要优先处理的是演示护肤精华A。**」
3. **重点关注商品 Top3**：三列卡片。第一名 `is-focus` 红底；序号 1 橙 / 2 黄 / 3 蓝。每张卡：官方商品名、该商品风险徽章、评论 / 差评 / 差评率 / PSI（第 2、第 3 名至少差评率与 PSI）、一行原因。样本不足须标明，且不能排第一。
4. **建议跟进**：标题旁灰色说明「（规则库入选 N 条 · 客服仅为其中一类执行部门）」。三列：立即处理（24 小时内）/ 短期优化（1～2 周）/ 持续观察（3 天，天数以动作为准）。每条：`P0/P1/P2` · 部门：动作文案。
5. **脚注**：生成于 {generatedAt，上海时区}；统计日期；「AI 研判，仅供参考 · 模拟数据」。

状态：

| 状态 | 展示 |
| --- | --- |
| 加载 | 卡片骨架或 `v-loading`，不闪空再跳出来 |
| 未生成 | 标题保留，结论区：「尚未生成 {日期} 的今日舆情研判。」主按钮「生成今日研判」。追问 / 完整研判禁用 |
| 生成失败 | 错误句（用接口 `message` / `modelError`），按钮「重试生成」。不展示编造的 Top3 |
| 已生成，模型不可用 | 正常展示 Java 计算的数字与规则库动作，模板文字填四段，出现「模型不可用，数字为接口值」标签 |
| 空数据（该日无评论） | 结论写「该统计日期没有可用的评论数据，这一轮不做推断。」Top3 与建议为空，风险徽章不展示 |

完整研判：P0 用预览同款居中弹层（约 760px）。内容比卡片多「证据 / 影响」完整段落和 18/9/3 指标。底部再次提供「追问这条研判」。Esc 与点遮罩关闭。P2 也可跳到研判中心同一日期。

宽度 < 1280px 时 Top3 与三层建议改为单列，与预览媒体查询一致。

### 5.2 场景二：预警页 · AI 解读抽屉

- 列表操作列加宽（预览约 148px），增加「AI 解读」（主按钮描边），保留「核查处置」。
- 当前打开的行可加 `is-open` 浅底，非必须但建议有。
- 抽屉：`position: fixed; right: 0; width: 420px; z-index` 高于内容、低于追问窗（预览抽屉 2560，追问遮罩 2500——实现时建议解读抽屉低于追问窗，以便「继续追问」盖在上面）。小屏宽度改为 100%。
- 左侧内容区可加 `padding-right: 442px`，避免表格被挡住。
- 头部：标题「AI 解读 · {简称} 预警」、关闭、元信息（对象、统计日期、等级、记录状态）。
- 正文四段 + 2×2 指标卡 + 口径脚注。
- 底部通栏「继续追问」。
- 状态：加载、失败可重试、无数据（写明接口没有给出该对象当日指标）。不要在抽屉里做核查处置表单。

看板图表卡的解读（P2）复用同一组件 `AiExplainDrawer.vue`，只换标题与 `chartKey`。

### 5.3 场景三：追问窗口

在现有 `AiAssistantPanel` 上改，不要再做第二个全局浮层。

- FAB 文案「AI 分析师」，收起后右下角，展开后隐藏。
- 窗口标题「AI 分析师 · 追问」，右侧「收起」。保留模拟数据标签与「统计日期」。
- 有上下文时，标题下显示引用条（`.ctx-bar`）：`基于：{日期} 今日舆情研判` 或 `基于：{对象} 的 AI 解读`，并列出商品、风险。无上下文时不显示引用条，快捷问题回退为开放提问三句（见 8.3），避免无法提问。
- 左侧：「＋ 新追问」；今天 / 昨天 / 更早；清空历史。空会话引导：「追问这条研判」+「当前上下文是 …」。
- 中间消息：用户气泡；AI 侧头像「研」+ 卡片（四段 + 可选回显）。
- 输入：placeholder「追问这条研判…」，Enter 发送，Shift+Enter 换行，字数上限可继续 120。
- 加载文案：「正在根据统计结果生成研判…」（不要写「正在思考」或模型名）。
- 宽度 < 900px：历史进抽屉，与现有 `is-drawer` 行为一致。

### 5.4 组件拆分建议

| 组件 | 职责 |
| --- | --- |
| `AiDailyInsightCard.vue`（新） | 今日研判卡 + 完整研判弹层。替换 `Dashboard.vue` 里的 `AiBriefCard` |
| `AiExplainDrawer.vue`（新） | 右侧解读抽屉，预警页与图表卡共用 |
| `AiAssistantPanel.vue` 等 | 改名、引用条、快捷追问、打开时接收 context |
| `useAiAssistant.js` | 增加 `openFollowup(context)`、`session.context`、`nlAsk` 带 context |
| `AssistantMessage.vue` | 小标题改为证据 / 影响 / 建议；兼容旧历史里的 `evidencePoints` / `causes` |
| `AiInsight.vue` | P2 改为研判中心；P0 / P1 不要拆掉旧简报 |

`AiBriefCard.vue` 在看板替换后可以保留文件一段时间（以免其它引用），但看板上不再使用。不要同时出现「AI 要点」一行和「今日舆情研判」大卡。

---

## 6. 今日研判生成机制

### 6.1 复用并升级简报缓存，但不要覆盖旧 `DAILY`

现有 `AiReportCache`（`report_type + cache_date` 唯一）和「GET 只读、POST 才生成、refresh 才覆盖」的语义都要保留。旧类型 `DAILY` / `WEEKLY` 继续给 `/ai` 旧简报和任何还在调用 `getReport` 的地方用。

今日研判使用新的 `report_type = DAILY_INSIGHT`（13 个字符，不超过现列长度 16）。在 `AiCacheStore` 增加读 / 写方法，或复用 `readReport/saveReport` 但传入新类型。载荷是第 7 节的 `DailyInsight` JSON，不要把新结构塞进旧 `ReportResponse` 再免强适配，以免旧 `/ai` 页解析失败。

原则：

- `GET /api/ai/insight/daily?date=`：只读缓存，没有则 `data=null`，`code=0`，**不生成、不 scan、不打模型**。
- `POST /api/ai/insight/daily/generate`：`refresh=false`（默认）且有缓存则直接返回（`cached=true`，`generatedAt` 仍是首次生成时间）；`refresh=true` 才重新取数、调模型（或模板）并覆盖。
- `date` 缺省时用 `dataset.defaultScanDate`，必须落在数据集区间内，否则 400。
- 口径始终是「该日全盘商品」，不接收看板的品类 / 品牌 / 渠道 / sku 筛选。
- 首页卡进入只调 GET；只有用户点「生成 / 重新生成」才调 POST。

### 6.2 生成步骤（Java 主导）

对指定 `date`（记为 D）：

1. 取 D 与 D-1（若 D-1 在数据集内）的全盘与分商品指标、D 的预警、优先商品的负向标签与差评摘录。可复用 `AiDemoService.buildFacts` / `skuStats` / `alertsCovering` / `ActionPlaybookService`。
2. **计算 Top3**（见 6.3）和整体 `riskLevel`（按第一名或全盘更严者，规则与现有 `riskLevelOf` 一致：差评率 ≥ 50 或 PSI < 0 或存在未解决预警 → high；差评率 ≥ 30 或 PSI < 30 → medium；其余有数据 → low）。精华A 当日即使用预警记录已是 RESOLVED，差评率 60% 与 PSI -33.33 仍为 **high**。
3. 对第一名调用 `ActionPlaybookService.select(D, D, sku, null)`，得到最多 5 条分层动作（每层最多 2 条，规则见运营建议实施文档）。不要让模型挑动作。
4. 把 facts（指标、Top3 结构化数据、标签分布、环比、预警摘要、动作清单）交给解释层：优先走 eagle-ai `/v1/analyze`（或等价 port），模型**只返回** `summary`（或 `conclusion`）、`evidence[]`、`impact`（一段或 1～3 句）、可选的 Top3 `reason` 润色。**禁止**模型改数字、改排序、改 `actionId`。
5. Java 用 `allowed_numbers` + 日期词校验模型文字；`actionId` 只能是本轮清单里的。失败、超时、模型关闭 → 模板：用 facts 拼接与预览同结构的结论 / 证据 / 影响 / 建议（建议直接用规则库 `text`）。
6. 写入缓存，返回完整 `DailyInsight`。

不要在进首页或 GET 时偷偷执行第 4 步。

### 6.3 Top3 排序（必须写对）

`StatisticsService.skuRanking` 默认按 **PSI 从高到低**，越好越靠前，**不能**把这个列表的前三个直接拿来展示。

实现时：

1. 用已有 `skuStats(D, D)` 取当日各商品指标（它内部虽然先调了 `skuRanking`，但返回的是全量统计字段，排序要自己做）。
2. 统计当日各商品预警条数（`alertsCovering`）。
3. 调用已有 `AiToolService.sortForMetric(stats, alertCounts, "badRate")`：差评率降序，并列差评数降序。建议再加一条：`sampleOk`（`total >= 20`）的商品排在样本不足的前面，与 `pickPriority`、agent「sampleOk=false 不能当最严重」一致。
4. 取前 3 个 `total > 0` 的商品。不足 3 个就返回实际个数。
5. 每条由 Java 填写：`rank`、`sku`（官方全称，如「演示护肤精华A」）、`riskLevel`、`totalComments`、`badCount`、`goodCount`、`midCount`、`badRate`、`psi`、`alertCount`、`sampleOk`、`reason`（模板句，例如「已达预警线 40%。使用耐受（刺痛、泛红）2 条须优先处理；其余负向标签分散。」）。模型可以润色 `reason`，但改完仍要过数字校验；校验失败保留 Java 原句。
6. `focus=true` 仅第一名。

禁止用 PSI 从高到低的默认序，也禁止把「PSI 最高」理解成「问题最严重」。PSI 越小越差；若以后要按 PSI 排序，必须走 `sortForMetric(..., "psi")`（实现已是升序）。

### 6.4 模板结论口径（模型失败时也要用）

与预览一致的要点，数字只从 facts 填：

- 结论：D，需要优先处理的是 {sku}。当日 {total} 条评论中有 {bad} 条差评，差评率 {rate}，PSI 为 {psi}，是否达到差评率 40%、样本不少于 20 的预警线。若差评点分散，写明不宜单一归因；若出现使用耐受（刺痛、泛红并已停用），写明属安全类、应优先处理。
- 证据：评论构成、PSI 计算公式、标签分散情况、与 D-1 的环比（持平就写持平，不要写成好转或恶化）、预警是否触发及当前记录状态。
- 影响：安全类继续出现可能扩大为批次级风险；其他并存问题会持续拉低 PSI；已解决的预警仍要用观察窗确认差评率是否回到 40% 以下。不要把「已解决」写成风险解除。
- 建议：逐条使用规则库动作，分层列出；脚注「AI 建议，仅供参考，不替代人工决策。客服只是执行部门之一。」

---

## 7. 接口定义与示例 JSON

统一包在现有 `ApiResponse` 里：`{ "code": 0, "message": "ok", "data": ... }`。时间字段序列化后，前端按上海时区展示。

### 7.1 `GET /api/ai/insight/daily`

查询参数：`date`（可选，ISO 日期）。

- 有缓存：`data` 为下面的对象，`cached=true`。
- 无缓存：`data=null`。
- 日期越界：`code != 0`，不返回编造数据。

### 7.2 `POST /api/ai/insight/daily/generate`

```json
{ "date": "2026-11-12", "refresh": false }
```

`refresh` 缺省为 false。响应与 GET 成功时相同，新生成时 `cached=false`。

### 7.3 `DailyInsight` 字段

精华A 2026-11-12 的示例（Top3 第 2、第 3 名在真实生成时替换，这里用 `null` 表示「文档不提供示例数字」；实现时不要输出预览里的 28% / 22%）：

```json
{
  "date": "2026-11-12",
  "summary": "2026-11-12，需要优先处理的是演示护肤精华A。当日 30 条评论中有 18 条差评，差评率 60%，PSI 为 -33.33，已达到差评率 40%、样本不少于 20 的预警线。18 条差评分散在 9 个负向标签上，不能归为单一原因；其中使用耐受负向 2 条（刺痛、泛红并已停用）属于安全类，应优先处理。",
  "riskLevel": "high",
  "topSkus": [
    {
      "rank": 1,
      "sku": "演示护肤精华A",
      "focus": true,
      "riskLevel": "high",
      "totalComments": 30,
      "goodCount": 9,
      "midCount": 3,
      "badCount": 18,
      "badRate": 60.0,
      "psi": -33.33,
      "alertCount": 1,
      "sampleOk": true,
      "reason": "已达预警线 40%。使用耐受（刺痛、泛红）2 条须优先处理；其余 8 个负向标签各 2 条，差评点分散。"
    }
  ],
  "actions": [
    {
      "actionId": "tolerance-cs-callback-24h",
      "layer": "immediate",
      "layerLabel": "立即处理",
      "title": "回访刺痛 / 泛红差评用户",
      "owner": "客服",
      "priority": "P0",
      "text": "24小时内回访「刺痛 / 泛红 / 已停用」差评用户，记录购买渠道、可提供的批次或生产日期、使用方法，优先办理退换，并告知停止使用。",
      "watchMetric": "使用耐受负向条数",
      "expectedEffect": "3天内不再新增同类差评（已定稿，可在 YAML 中调整）"
    },
    {
      "actionId": "tolerance-qc-batch-24h",
      "layer": "immediate",
      "layerLabel": "立即处理",
      "title": "核查批次留样与配方",
      "owner": "品控",
      "priority": "P0",
      "text": "品控核查相关批次留样与成分 / 配方说明，评估是否暂停问题批次出货，结果书面同步运营。"
    },
    {
      "actionId": "packaging-seal-improve-2w",
      "layer": "short_term",
      "layerLabel": "短期优化",
      "title": "评估瓶口密封与内衬",
      "owner": "品控",
      "priority": "P1"
    },
    {
      "actionId": "efficacy-detail-rewrite-2w",
      "layer": "short_term",
      "layerLabel": "短期优化",
      "title": "详情页写清功效边界",
      "owner": "商品详情",
      "priority": "P1"
    },
    {
      "actionId": "sku-watch-badrate-3d",
      "layer": "watch",
      "layerLabel": "持续观察",
      "title": "连续 3 天盯差评率、PSI",
      "owner": "运营",
      "priority": "P1",
      "expectedEffect": "3天内差评率降到 40% 以下（已定稿，可在 YAML 中调整，与预警解除线对齐）"
    }
  ],
  "evidence": {
    "points": [
      "演示护肤精华A 当日共 30 条评论，其中差评 18、好评 9、中评 3，差评率 60%。",
      "PSI = (9 − 18) / (9 + 18) × 100 ≈ -33.33，不含中评。",
      "18 条差评分散在 9 个负向标签上，每个标签 2 条，各占 11.11%，不宜单一归因。",
      "与 2026-11-11 相比，评论量、差评率、PSI 均持平，不是单日骤变，而是高风险状态在持续。"
    ],
    "metrics": [
      { "key": "totalComments", "label": "评论", "value": 30, "unit": "条", "delta": 0, "deltaText": "较上日持平", "deltaDirection": "neutral" },
      { "key": "badCount", "label": "差评", "value": 18, "unit": "", "deltaText": "好评 9 · 中评 3" },
      { "key": "badRate", "label": "差评率", "value": 60, "unit": "%", "delta": 0, "deltaText": "预警线 40% · 较上日持平", "deltaDirection": "neutral" },
      { "key": "psi", "label": "PSI", "value": -33.33, "unit": "", "delta": 0, "deltaText": "不含中评 · 较上日持平", "deltaDirection": "neutral" }
    ],
    "quotes": [],
    "actionFollowups": [],
    "sources": [
      "get_sku_ranking · order=badRateDesc · date=2026-11-12",
      "get_sku_status · sku=演示护肤精华A · date=2026-11-12",
      "get_negative_reasons · sku=演示护肤精华A · date=2026-11-12",
      "get_action_playbook · 入选 5 条动作（规则库）"
    ]
  },
  "impact": "使用耐受负向 2 条（刺痛、泛红并已停用）属于安全类，若继续出现可能扩大为批次级风险。同时存在包装渗漏、保湿不达预期等问题，会持续拉低 PSI。预置规则已在该日触发；预警记录当前为已解决，仍建议完成回访与批次核查的闭环，并用 3 天观察窗确认差评率是否回落到 40% 以下。",
  "adviceDisclaimer": "AI 建议，仅供参考，不替代人工决策。",
  "disclaimer": "AI 研判，仅供参考 · 模拟数据 · PSI 不含中评。",
  "generatedAt": "2026-11-13T22:40:00",
  "cached": false,
  "provider": "template",
  "explanationProvider": "java",
  "status": "OK",
  "modelError": null,
  "simulated": true
}
```

说明：

- `provider`：`python`（模型写了通过校验的文字）/ `template`（回退）/ `cache` 不必单独作为一种生成方式，用 `cached` 区分即可。
- `status`：`OK` / `MODEL_UNAVAILABLE` / `NO_DATA` / `ERROR`。
- `actions` 必须带齐 `actionId` / `layer` / `owner` / `priority` / `title` / `text`，原文以 YAML 为准；上面部分 `text` 为节选。
- `evidence` 可复用现有 `EvidenceBlock`（指标、图、摘录、跟进卡、来源、跳转），完整研判和追问都能用。首页卡不必把图全部展开。
- `topSkus` 只放真实计算出的商品。第 2、第 3 名有数据就如实返回，没有就省略，**不要**为了凑三列去造商品。

建议同时提供 `GET /api/ai/insight/daily/dates`（P2 研判中心用）：返回已缓存的日期列表，只读，不生成。

### 7.4 `POST /api/ai/insight/explain`

请求：

```json
{
  "targetType": "ALERT",
  "targetId": "123",
  "sku": "演示护肤精华A",
  "date": "2026-11-12",
  "chartKey": null,
  "refresh": false
}
```

| 字段 | 规则 |
| --- | --- |
| `targetType` | 必填，`ALERT` / `SKU` / `CHART` |
| `targetId` | `ALERT` 时为预警记录 id；`SKU` 时可为 productId，也可只传 `sku` |
| `sku` | 官方名或已有别名（精华A → 演示护肤精华A），Java 解析失败则 400 |
| `date` | 统计日期，缺省用预警窗口日或 `defaultScanDate` |
| `chartKey` | `CHART` 时必填：`trend` / `hot` / `alert` |
| `refresh` | 默认 false，命中缓存则不打模型 |

响应相对 `DailyInsight` 精简，建议字段：`targetType`、`targetId`、`sku`、`date`、`title`（如「AI 解读 · 精华A 预警」）、`summary`、`riskLevel`、`alertLevel`、`alertStatus`、`evidence`（points + metrics + quotes）、`impact`、`actions`（仍是规则库，对象为该 sku）、`disclaimer`、`generatedAt`、`cached`、`provider`、`status`。

按 `targetType + 对象键 + date + chartKey` 缓存。因为 `AiReportCache.report_type` 只有 16 个字符，**不要**把这些键塞进该列。建议新增表 `ai_explain_cache`（或等价实体），唯一键 `(target_type, target_key, cache_date, chart_key)`，`target_key` 存记录 id 或官方 sku。

取数：

- `ALERT`：用记录快照（`factSnapshot` / 窗口 / 状态 / 等级）+ 该 sku 在窗口日的统计与规则库动作。快照缺失时只用窗口日统计，并在证据里写明「历史记录没有保存完整触发快照」。不得拿今天的数去改写历史窗口。
- `SKU`：等同单品状态 + 规则库。
- `CHART`：按当前要解释的图取对应数据，并在结论里声明口径。`trend` 用看板趋势的周期，不要偷偷换成精华A 单日。

也可提供 GET 只读缓存，抽屉打开时先 GET，没有再 POST；与今日研判同一套「不自动生成」习惯。若只做 POST 且 `refresh=false` 命中缓存，也可以，但首页今日研判必须是 GET，不能改成进页就 POST。

### 7.5 追问：扩展 `POST /api/ai/nl/ask`

现有 `NlAskRequest(String text, LocalDate date)` 增加可选 `context`，缺省行为与现在完全一致。

```json
{
  "text": "为什么精华A 风险最高",
  "date": "2026-11-12",
  "context": {
    "source": "DAILY_INSIGHT",
    "refId": "2026-11-12",
    "sku": "演示护肤精华A",
    "date": "2026-11-12",
    "targetType": null,
    "chartKey": null
  }
}
```

`source`：`DAILY_INSIGHT` / `EXPLAIN`。Java 用途仅限：

- `date` / `sku` 用户没说清时，用 context 补全（用户明确说了别的商品或日期，以用户为准）。
- 把该日研判或解读的摘要（已缓存的 summary、Top1、风险、已入选 actionId 列表）作为 facts 的参考字段，便于模型围绕这份研判回答。
- **不要**把 session 里更早的问答发给模型，不要在服务端根据 refId 去「续写多轮对话」。

`NlResponse` 增加可选 `impact`（字符串或字符串列表）。前端优先渲染 `impact`；旧记录只有 `causes` 时，把 `causes` 展示在「影响」段并加一句弱提示，不必强制迁移历史。`conclusion` / `evidencePoints` / `actions` / `evidence` 继续沿用。模型 JSON 新约定见第 9 节。

---

## 8. 追问窗口与历史

### 8.1 打开方式

在 `useAiAssistant.js` 增加 `openFollowup(context)`：`open=true`，写入当前 session 的 `context`（或新建一会话并带上 context），不自动发请求。研判卡、完整研判、解读抽屉的「追问 / 继续追问」都走它。FAB 在已有当前上下文时保留引用条；没有上下文就当普通打开。

「新追问」：清空当前选中，保留同一 `context`（仍是追问这份研判），聚焦输入框，不发请求。若要「与研判无关的新问题」，用户可先关掉引用（可选，P2）或直接改问其它商品；没做关闭引用时，以用户文本里的商品 / 日期为准覆盖补全。

### 8.2 `sessions.v2` 增加 `context`

存储键不变：`eagle.beauty.aiAssistant.sessions.v2`。每个 session 增加可选字段：

```json
{
  "id": "...",
  "title": "为什么精华A 风险最高",
  "createdAt": "...",
  "updatedAt": "...",
  "context": {
    "source": "DAILY_INSIGHT",
    "refId": "2026-11-12",
    "sku": "演示护肤精华A",
    "date": "2026-11-12",
    "label": "2026-11-12 今日舆情研判",
    "riskLevel": "high"
  },
  "messages": []
}
```

旧 session 没有 `context` 时按 `null` 处理，迁移逻辑不用重跑。上限仍是 50 个会话、每个 40 条消息。历史只存本机，不上后端。

`sendQuestion` 在存在 context 时把它放进 `aiApi.nlAsk` 的请求体；`reAsk` 使用该条消息所属 session 的 context + 当时的 text/date。

### 8.3 快捷问题

| 场景 | 三句（点击即发送原文） |
| --- | --- |
| 有今日研判或精华A 解读上下文 | 为什么精华A 风险最高；和前一天比呢；哪个动作最先做 |
| 上下文是其它商品 | 把「精华A」换成该商品已有简称或官方名，不要写错对象 |
| 无上下文（从 FAB 直接打开） | 沿用现在三句：今天什么商品问题比较严重；精华A今天怎么样；口红差评在抱怨什么 |

拒答引导（`AiQueryParser.SUGGESTED_QUESTIONS`）可以保持现有三句，或在有上下文时改为上面的追问三句。不要再引导成客服话术。

---

## 9. 提示词与口吻规范

`eagle-ai/agent.py` 的 `SYSTEM_PROMPT` 和 `app.py` 的 `build_model_messages` 都要改，可润色不可删意。规则链路的 `structuredTemplate`、今日研判 / 解读的 Java 模板必须同一口吻。

必须包含：

- 你是美妆舆情分析师，不是客服机器人。输出研判报告，不要寒暄，不要「请问还需要什么帮助」，不要自称客服或助手（产品名已改为「AI 分析师」）。
- 最终 JSON 使用：`conclusion`、`riskLevel`、`evidence`（数组，即「证据」）、`impact`（一段或数组，即「影响」）、`actions`（只能引用本轮规则库 `actionId`）。不再把「原因分析」当作独立主段落；差评标签分布写在证据里，标签带来的风险写在影响里。
- 为兼容，允许同时带旧字段 `causes`，解析时：有 `impact` 用 `impact`，没有才把 `causes` 拼进影响段。
- 影响段写法：说明若不处理会出现什么（例如安全类可能扩大为批次级风险、PSI 继续走低、观察目标难以达成），要基于本轮数据，禁止恐吓式空话，禁止医疗或功效承诺。
- 客服只是执行部门之一。写建议时不要只催回访而漏掉品控批次核查；需要时明确写「应并行」。
- 已解决的预警必须写明已解决，同时若指标仍越线，风险等级按指标算，不能当成风险解除。
- 继续有效的硬约束：只能解释 facts / 工具结果；禁止查库、心算、使用未出现的数字或商品名；`tagDispersion=true` 必须写不宜单一归因；`sampleOk=false` 不能当最严重；「今天」等于请求里的 date；保留「AI 建议，仅供参考，不替代人工决策」；刺痛 / 泛红按模拟主诉处理，不做医疗诊断。
- 部门只用规则库六个：品控、客服、运营、商品详情、仓配、市场。不要再用「品类运营 / 质检」。

`/v1/analyze` 的 schema 与校验同步增加 `impact`，数字白名单同样过滤影响段。`agent.py` 的 `_filter_actions` 规则不变。

前端 `AssistantMessage.vue`：

- 新回答：结论（风险徽章）/ 证据 / 影响 / 建议。
- 旧历史：有 `causes` 无 `impact` 时，把原因列表放在「影响」标题下，不要留空白卡。
- 「依据」这个词不再作为新回答标题。

---

## 10. 命名改动清单

实现时按表改，避免漏网的「分析助手」：

| 位置 | 现文案 | 改为 |
| --- | --- | --- |
| FAB（`AiAssistantPanel.vue`） | 分析助手 | AI 分析师 |
| 窗口 `aria-label` / 标题 | 分析助手 | AI 分析师 · 追问 |
| 「＋ 新对话」 | 新对话 | 新追问 |
| 输入 placeholder | 例如：今天什么商品问题比较严重 | 追问这条研判… |
| 空态标题 | （现在是能力说明） | 追问这条研判 |
| 加载 | 正在根据统计结果生成说明…（若已是此句，改为下面） | 正在根据统计结果生成研判… |
| `App.vue` 注释 | 全站分析助手 | 全站 AI 分析师（追问入口） |
| `/ai` 菜单与路由 `meta.title` | AI 洞察 | 研判中心（建议 P2 与页面改版一起改；P0 可先不动菜单，以免名实不符） |
| `AiInsight.vue` 引导句 | 请打开右下角「分析助手」 | 请打开右下角「AI 分析师」追问 |
| 研判卡标题 | （新） | 今日舆情研判 |
| 解读按钮 / 抽屉标题 | （新） | AI 解读 / AI 解读 · {对象} 预警 |
| 脚注 | 模拟数据 / AI 生成 | 保留模拟数据，并加「AI 研判，仅供参考」 |
| 代码注释、Swagger `@Tag` | 「AI 洞察入口」等 | 可逐步改为「AI 分析师 / 研判」，不要把对外文案留在「分析助手」 |

不要改项目包名或数据库名。日志里出现 assistant 作为内部模块名可以保留。

---

## 11. `/ai` 页定位（研判中心方案）

现状：`/#/ai` → `AiInsight.vue`，菜单「AI 洞察」。进页只读旧日报 / 周报缓存，按钮「生成日报 / 生成周报 / 重新生成」，展示headline、三行证据（优先商品 / 变化 / 跟进）、商品对比图、原话、预警。提问已迁走。`/reports`、`/qa` 重定向到 `/ai`。

问题：它和首页新的「今日舆情研判」会变成两套结论结构（旧三卡 vs 新四段 + Top3 + 规则库动作），用户会对不上。

建议（P2 实施，P0 不要拆掉该页）：

1. 菜单与 `meta.title` 改为「研判中心」，路由 path 仍是 `/ai`，以免书签失效。`/reports`、`/qa` 继续重定向到这里。
2. 主视图改为完整的 `DailyInsight`（与「查看完整研判」同一套字段）：日期选择、已生成日期列表（`GET .../daily/dates`）、生成 / 重新生成、结论 / 证据 / 影响 / 建议、Top3、分层动作、指标与摘录。点某个历史日期只 GET，不自动重新打模型。
3. 周报不要删：用次级页签或次按钮保留旧 `WEEKLY` 生成与查看，避免已有周报缓存作废。日报主路径以 `DAILY_INSIGHT` 为准，不再把旧 `DAILY` 三卡当默认首页。
4. 页顶保留「模拟数据」声明，并写「要追问这份研判，请打开右下角 AI 分析师」。不要在本页再做一套输入框。
5. 首页「查看完整研判」P2 可以改为打开 `/ai?date=YYYY-MM-DD`；若希望看板不跳走，也可保留弹层并加「在研判中心打开」。

P0 / P1 期间：`/ai` 旧简报继续可用，作为完整研判的临时去处也可以（卡上的「查看完整研判」优先用弹层，避免把用户带回旧三卡造成口吻不一致）。

---

## 12. 改动清单（文件 / 类 / 方法）

### 12.1 前端（建议新增）

| 文件 | 动作 |
| --- | --- |
| `frontend/src/components/AiDailyInsightCard.vue` | 新建。今日研判卡 + 完整研判弹层 + 四种状态 |
| `frontend/src/components/AiExplainDrawer.vue` | 新建。420px 解读抽屉 |
| `frontend/src/composables/useDailyInsight.js`（可选） | 封装 GET / 生成 / 重新生成，避免卡片和研判中心各写一套 |

### 12.2 前端（修改）

| 文件 | 动作 |
| --- | --- |
| `frontend/src/api/index.js` | `aiApi.getDailyInsight`、`generateDailyInsight`、`explainInsight`（及可选 dates）；`nlAsk` 请求体允许 `context` |
| `frontend/src/views/Dashboard.vue` | 用新卡替换 `AiBriefCard`，放到 `FilterBar` 与指标栅格之间。P2 给「情感趋势 / 讨论热点 / 预警说明」的 `ChartPanel` `#extra` 加「AI 解读」 |
| `frontend/src/views/Alert.vue` | 操作列加「AI 解读」，接入抽屉；不要改动核查处置原流程 |
| `frontend/src/components/AiAssistantPanel.vue` | 改名、引用条、快捷追问、空态与 placeholder |
| `frontend/src/composables/useAiAssistant.js` | `openFollowup`、session.context、发送带 context、无/有上下文两套芯片 |
| `frontend/src/components/assistant/AssistantMessage.vue` | 四段标题改为结论 / 证据 / 影响 / 建议，兼容旧 `causes` |
| `frontend/src/components/assistant/AssistantHistory.vue` | 「新追问」 |
| `frontend/src/App.vue` | 注释；P2 改菜单文案 |
| `frontend/src/router/index.js` | P2：`meta.title` 改为「研判中心」 |
| `frontend/src/views/AiInsight.vue` | P2：改为研判中心；P0 只改引导句里的「分析助手」 |

### 12.3 Java（建议新增）

| 文件 | 动作 |
| --- | --- |
| `controller/AiInsightController.java` 或在 `AiDemoController` 增加 `/insight/*` | GET/POST daily、POST explain、可选 GET dates / GET explain |
| `ai/AiInsightService.java` | 组装 Top3、调用规则库、调解释层、模板回退、缓存读写 |
| `ai/AiInsightModels.java` 或扩展 `AiDemoModels` | `DailyInsight`、`InsightSku`、`ExplainRequest/Response`、`AskContext` |
| `entity/AiExplainCache.java` + `repository/AiExplainCacheRepository.java` | 解读缓存。不要复用 16 字符的 `report_type` 去拼预警 id |
| 对应测试 | `AiInsightServiceTest` 等（Top3 顺序、缓存不打模型、refresh 覆盖、模型失败回退、精华A 数字、动作 id） |

### 12.4 Java（修改）

| 文件 | 动作 |
| --- | --- |
| `controller/AiDemoController.java` | `NlAskRequest` 增加 `context`；`nlAsk` 向下传递。Swagger 说明改为分析师 / 追问 |
| `ai/AiDemoService.java` | `nlAsk` / `agentAsk` / `ruleAsk` 读取 context 补 sku/date；模板与 Narrative 增加 `impact`；`structuredTemplate` 去掉「品类运营 / 质检」 |
| `ai/AiDemoModels.NlResponse` | 新增 `impact` |
| `ai/AiCacheStore.java` | 读写 `DAILY_INSIGHT`（可复用 report 方法）+ 解读缓存 |
| `entity/AiReportCache.java` | 不必改长度，只要不把 explain 键写入 `report_type` |
| `ai/AiEvidenceAssembler.java` | 如需为研判 / 解读复用回显块，补装配方法，不要在前端算差评率 |
| `platform/ai/*`（`AnalyzeResponse`、`AgentAskResponse` 等） | 增加 `impact` 字段，保持与 Python 合同一致 |

可复用、尽量不要复制一份的方法：`skuStats`、`pickPriority`、`alertsCovering`、`AiToolService.sortForMetric`、`ActionPlaybookService.select`、`scrub` / `collectNumbers`、`riskLevelOf`。

### 12.5 eagle-ai

| 文件 | 动作 |
| --- | --- |
| `eagle-ai/agent.py` | 系统提示改为舆情分析师；JSON 增加 `impact`；过滤影响段数字；禁止客服寒暄 |
| `eagle-ai/app.py` | `/v1/analyze` 的提示词、解析、模板同步 `impact`；去掉部门示例里的「品类运营 / 质检」 |
| `eagle-ai/tests/test_agent.py`、`tests/test_contract.py` | 更新合同：有 impact、无寒暄、actionId 仍校验 |

---

## 13. 实施顺序

改代码前先按第 14 节备份。每个接口写完就按第 15.1 节就地测试并记录结果，不要攒到最后一起测。

### P0 — 今日研判卡 + 改名 + 追问上下文（先做）

1. 后端 `DailyInsight` 生成 / GET / 缓存 / 模板回退；Top3 按差评率；动作走规则库。
2. 前端替换首页卡，四种状态，完整研判弹层，「生成 / 重新生成」行为正确，进页不自动 generate。
3. FAB、窗口标题、新追问、placeholder、回答四段改名；`openFollowup` + `context` + 引用条 + 快捷追问。
4. `nl/ask` 可选 context；提示词与模板改为研判口吻（至少 Java 模板和前端标题先改完，eagle-ai 提示词尽量在本阶段一起改）。
5. 引导句里的「分析助手」改为「AI 分析师」。不要在本阶段改掉 `/ai` 旧简报页主体。

### P1 — 预警 AI 解读抽屉

1. explain 接口 + 独立缓存表；ALERT 取数与已解决状态处理。
2. `AiExplainDrawer` 接入 `Alert.vue`；与核查处置并存。
3. 「继续追问」带 `EXPLAIN` 上下文。

### P2 — 图表卡解读、研判中心

1. 看板三张卡「AI 解读」，`chartKey=trend|hot|alert`，口径声明清楚。
2. `/ai` 改为研判中心：完整研判 + 历史日期 + 保留周报。
3. 菜单改名；可选：完整研判跳转研判中心。

未确认不要做：多轮真正的对话记忆、流式、导出、邮件、登录后的服务端历史、自动每天定时生成（可以以后用任务做，但本轮不要后台偷偷打模型）。

---

## 14. 改前备份、注释与就地测试要求

### 14.1 改前备份

在动手改文件前，把将要修改的目录或文件复制一份，文件名带时间戳，例如 `AiAssistantPanel.vue.bak.20261113`。至少覆盖：

```
# frontend
frontend/src/components/AiAssistantPanel.vue
frontend/src/composables/useAiAssistant.js
frontend/src/components/assistant/AssistantMessage.vue
frontend/src/components/AiBriefCard.vue
frontend/src/views/Dashboard.vue
frontend/src/views/Alert.vue
frontend/src/views/AiInsight.vue
frontend/src/App.vue
frontend/src/router/index.js
frontend/src/api/index.js

# backend
backend/src/main/java/com/xiaomi/eagle/controller/AiDemoController.java
backend/src/main/java/com/xiaomi/eagle/ai/AiDemoService.java
backend/src/main/java/com/xiaomi/eagle/ai/AiDemoModels.java
backend/src/main/java/com/xiaomi/eagle/ai/AiCacheStore.java
backend/src/main/java/com/xiaomi/eagle/ai/AiEvidenceAssembler.java
backend/src/main/java/com/xiaomi/eagle/entity/AiReportCache.java
backend/src/main/java/com/xiaomi/eagle/platform/ai/

# eagle-ai
eagle-ai/app.py
eagle-ai/agent.py
eagle-ai/tests/test_agent.py
eagle-ai/tests/test_contract.py
```

不要用 `git checkout --` 当作唯一备份，除非实现者明确在独立分支上且用户同意。

### 14.2 代码注释

新类、新接口、缓存类型、Top3 排序、context 的「只补参数不传历史」都要写清为什么，避免下一轮又改回客服助手或按 PSI 从高到低取 Top3。不要写大段空话注释。

### 14.3 每个接口写完就地测试并报告

每完成一个接口，立刻用 curl 或现有测试方式打一次，把请求、关键响应字段、是否命中缓存记下来（不要把内部令牌写进仓库）。建议顺序：

1. `GET /api/ai/insight/daily?date=2026-11-12`（应 `data=null` 或已有缓存；此步不得触发模型日志）
2. `POST /api/ai/insight/daily/generate` `refresh=false`（第一次生成；第二次应 `cached=true` 且 `generatedAt` 不变）
3. 再 GET，内容与 POST 一致
4. `POST` `refresh=true`，`generatedAt` 更新
5. 模型关闭或故意让解释失败，仍返回 Top3 + 5 条动作 + 模板文字
6. `POST /api/ai/insight/explain` 对精华A 预警
7. `POST /api/ai/nl/ask` 带与不带 context 各一次
8. 回归：`GET /api/ai/reports?type=DAILY&date=2026-11-12` 仍可用

把结果写进交付说明，不要只说「自测通过」。

---

## 15. 测试用例与验收清单

### 15.1 接口与缓存

- [ ] 首页加载只发 GET daily，不发 generate，日志里没有模型调用。
- [ ] 无缓存 GET 返回 `data=null`，`code=0`。
- [ ] 第一次 generate（`refresh=false`）写入 `DAILY_INSIGHT`；第二次同样请求命中缓存，不打模型。
- [ ] `refresh=true` 覆盖缓存，`generatedAt` 变化，内容按新一次 facts 生成。
- [ ] 日期缺省等于 `defaultScanDate`；越界日期失败且不写缓存。
- [ ] 改看板筛选再刷新，研判卡日期与内容不变（仍是扫描日全盘）。

### 15.2 数字、Top3、动作

- [ ] 2026-11-12 Top3 **第一名是演示护肤精华A**，评论 30、差评 18、好评 9、中评 3、差评率 60%、PSI ≈ -33.33。
- [ ] 与 11-11 持平，文案不得写成上升或下降。
- [ ] 排序未使用 PSI 从高到低的默认商品榜。可用单元测试固定：人为造一个 PSI 很高但差评率很低的商品，不得排到第一。
- [ ] 样本不足的商品不得作为第一名。
- [ ] 入选动作 5 条及 `actionId` 与规则库一致（见 7.3）；立即层两条为 P0 客服回访与品控查批次；不得只出客服动作。
- [ ] 模型关闭或超时仍能生成，数字与动作不变，文字为模板。
- [ ] 回答和卡片里的数字都能在 facts 中找到；故意让模型输出不存在的数字时被丢掉或整段回退。

### 15.3 页面与追问

- [ ] 研判卡布局与预览一致（位置、标题、Top3、三层建议、两个主操作）。
- [ ] 未生成 / 加载 / 失败 / 已生成状态符合 5.1。
- [ ] 「查看完整研判」四段齐全；「追问这条研判」打开窗口且引用条正确。
- [ ] FAB 文案为「AI 分析师」，标题为「AI 分析师 · 追问」，无「分析助手」对外文案（注释除外）。
- [ ] 回答小标题为结论 / 证据 / 影响 / 建议，无客服寒暄。
- [ ] 不带 context 的旧式提问仍能答；闲聊拒答。
- [ ] 点历史只回看，不自动发请求；刷新后 context 与引用条仍在。
- [ ] 预警「AI 解读」抽屉 420px，与「核查处置」并存；已解决状态表述正确。
- [ ] P2：三张图表卡可解读且口径不错用；研判中心可按日期只读历史缓存。

### 15.4 回归

- [ ] 旧简报 `GET /api/ai/reports` 与 `/ai` 页生成日报 / 重新生成不坏（P2 改版后周报仍能看）。
- [ ] 既有 `/nl/ask`、工具调用、规则库建议、数据回显、看板 query 跳转、评论检索跳转不坏。
- [ ] 页面仍标明模拟数据；不出现真实消费者调查或功效结论的表述。

数字对不上时，先查请求是否带了 `date=2026-11-12`、是否误用了看板筛选、是否拿了 PSI 降序榜，不要改口径凑数。

---

## 16. 风险

| 风险 | 说明 | 对策 |
| --- | --- | --- |
| 进首页打模型导致慢或账单增加 | 违反「主动产出但缓存优先」 | GET 只读；无缓存展示未生成；禁止 hidden prefetch |
| 新旧两套简报互相覆盖 | 若把新结构写入 `DAILY`，旧 `/ai` 页会挂 | 使用独立 `DAILY_INSIGHT`；旧 `DAILY` 只读保留 |
| `report_type` 超长被截断 | 解读键写进 16 字符列会撞缓存或读错 | 解读单独建表 |
| Top3 用错排序 | 直接取 `skuRanking` 会把口碑好的排前面 | 必须 `sortForMetric(..., "badRate")` + 样本优先；加单测 |
| 预览示例数字被写死 | 粉底液 / 口红的 28%、22% 不是验收锚点 | 只用 Java 真值，不够 3 个就少显示 |
| context 变成多轮记忆 | 把整个 session 发给模型，数字和对象会串 | 文档与代码注释写明：只补参数 + 一份已缓存摘要 |
| 口吻回潮 | 提示词或模板仍写「助手 / 品类运营」 | 验收搜索「分析助手」「您好」「品类运营」「质检」 |
| 已解决预警被当成无风险 | 状态与指标不是一回事 | 风险看差评率 / PSI；文案同时写已解决与指标仍越线 |
| 客服角色过重 | 又做成客服 AI | 动作必须分层且含品控 / 运营；脚注写明客服只是部门之一 |
| 缓存与规则库更新不同步 | YAML 改了，旧研判仍是旧动作 | 接受「重新生成才更新」；不要在 GET 时悄悄按新规则改写历史文字却保留旧 generatedAt |

---

## 17. 给实现者的自检清单

- [ ] 已完整阅读静态预览三个场景，对照过布局与文案。
- [ ] 已一起阅读规则库定稿、运营建议实施文档、工具调用文档、助手界面与数据回显文档；未另编动作或改数字口径。
- [ ] 改代码前已备份第 14.1 节列出的文件。
- [ ] 首页不自动 generate；缓存命中不打模型；refresh 才覆盖。
- [ ] Top3 第一名为演示护肤精华A，30 / 18 / 9 / 3 / 60% / -33.33 正确；未使用 PSI 降序默认榜。
- [ ] 5 条 `actionId` 与规则库一致，模型不能自创。
- [ ] 模型关闭仍能出卡。
- [ ] 对外文案已改为 AI 分析师 / 今日舆情研判 / 追问；回答为结论 / 证据 / 影响 / 建议。
- [ ] 追问 context 只补参数，历史不传模型。
- [ ] 预警解读与核查处置并存。
- [ ] 旧简报与旧 `/nl/ask` 不坏。
- [ ] 每个新接口都有就地测试记录。
- [ ] 未做流式、登录、工单、邮件、后端历史、导出。

---

## 18. 明确不要做（再列一次）

不要做流式、登录、工单、邮件、后端对话历史、导出。不要让 AI 替代统计或人工决策。不要进首页自动打模型。不要覆盖旧 `DAILY` 缓存结构。不要把预览里的示例商品数字写进正式接口。不要把客服写成这个功能的主角。不要在未确认时提前做定时任务或真正的多轮记忆。
