# 美妆 MVP · AI 运营建议实施文档

面向接手实现的编码 AI / 开发者。按本文改代码即可，不要自行扩大范围，不要改规则库里已经定稿的动作、阈值和部门名称。

**目标**：把《美妆MVP-AI运营建议规则库初版》落成可运行的建议能力。助手在「建议动作」里给出可执行、可分层、可验收的运营建议：建议必须挂在当日真实差评标签上，动作只能从规则库出，模型不得自创。规则回退链路同样用本库生成建议，不依赖 `EAGLE_AI_AGENT_ENABLED`。

**规则库已定稿（2026-11-13）**：YB 已回复「可以」，规则库第 12 节待确认项全部按初稿默认值定稿。阈值、部门、分层限额、品牌信任口径均可在 `action-playbook.yml` 中调整，不必改排序代码。文档与 YAML 中凡涉及这些数字和名称的地方，一律写明「已定稿、可在 YAML 中调整」。

---

## 交接说明（必须先读）

**本文档必须与《美妆MVP-AI运营建议规则库初版.md》一起交给实施方。** 不要只交这一份。规则库是动作清单、阈值、标签映射和精华A 示例的数据来源；本文是如何把规则库落到 YAML、Java、eagle-ai 和前端的施工说明。只拿实施文档、不拿规则库，实施方容易自己编动作，这正好是本轮要禁止的。

两份前置文档与本文的关系：

| 文档 | 管什么 | 和本文的关系 |
| --- | --- | --- |
| `docs/美妆MVP-AI助手界面与数据回显实施文档.md` | 居中窗口、左侧会话历史、四段回答、`evidence` 回显。前端合同仍是 `POST /api/ai/nl/ask`。 | **先做完该文档的 P0，再做本文。** 本文不重做窗口和指标卡，只把第四段升级为分层建议，并在回显里新增「建议跟进」小卡。 |
| `docs/美妆MVP-AI工具调用改造实施文档.md` | 模型先行 + Java 只读工具，数字必须来自工具结果。默认最多 3 次工具调用。 | 本文把工具从 6 个增加到 7 个，新增 `get_action_playbook`。前端合同仍然不变。工具调用上限维持该文档的默认值（`EAGLE_AI_AGENT_MAX_TOOL_CALLS=3`），**不要改成 4**。 |
| `docs/美妆MVP-AI运营建议规则库初版.md`（必须同交） | 10 个问题大类、74 个标签映射、32 条动作、触发 / 排序 / 截断规则、精华A 2026-11-12 入选的 5 个 `actionId`。 | 本文第 5 节的 YAML 是从规则库转写的完整可粘贴文件；动作文案、阈值、部门以规则库为准，冲突时以规则库 + 本文「已定稿」决策为准。 |
| `docs/美妆MVP-AI助手静态预览.html` | 窗口、四段、指标卡与色板。预览里**还没有**分层建议和「建议跟进」卡。 | 新卡的色板、圆角、字号跟上预览现有 `.echo-card` / `.sec`，不要另起一套视觉。 |

**实施顺序**：

1. 界面与数据回显的 P0（居中窗口、四段结构、`evidence`）先完成或确认已在当前仓库落地，见本文第 2 节。
2. 然后做本文 P0：规则库 YAML + Java 选择器 + 规则回退链路的分层建议和「建议跟进」卡。**即使工具调用（agent）未完成或开关关闭，规则回退链路也必须先接规则库**，保证「精华A今天该怎么处理」在模型关掉时也能给出同一组 5 条建议。
3. 本文 P1：把第 7 个工具挂到 `AiToolService` / `AiToolController` / `eagle-ai/agent.py`，并做 `actionId` 白名单校验。
4. 不要等 agent 开关打开才有建议。不要做流式、登录、规则库入库、工单派发。

确认后再开工。改代码前必须按第 12 节备份。每个受影响的 HTTP 接口写完就地测试，并在提交说明里报告请求和关键响应。代码必须带中文注释，说明「为什么」而不是复述方法名。

---

## 0. 一句话全流程

用户提问（例如「精华A今天怎么样，该怎么处理」）→ 前端仍只走 `POST /api/ai/nl/ask { text, date }` → Java 取数（agent 开则模型可调第 7 个工具 `get_action_playbook`，关则规则链路直接调用 `ActionPlaybookService`）→ 该服务按「YAML 规则库 + 当日负向标签统计 + 差评率 / 预警」算出触发的动作清单（每层最多 2 条，合计最多 5 条）→ 模型只能从返回的 `actionId` 里挑选、组合、解释，不能另写动作；校验失败或模型不可用时，由 Java 规则清单回退 → 回答里「建议动作」按立即 / 短期 / 观察三层展示，回显多一张「建议跟进」小卡，并标明「AI 建议，仅供参考」。

```
提问
  └─ POST /api/ai/nl/ask { text, date }          ← 前端合同不变
         ├─ 取数：现有 6 个工具或规则 facts（总览 / 单品 / 趋势 / 差评原因 / 预警 / 排名）
         └─ ActionPlaybookService.select(...)
                读取 classpath:ai/action-playbook.yml
                + 当日差评标签分布 + 差评率 / 预警
                → 触发、排序、分层截断（每层 ≤ 2，合计 ≤ 5）
                → 模型挑选 / 解释，或规则回退直接采用
                   └─ NlResponse.actions 分层
                      + evidence.actionFollowups
                      + adviceDisclaimer
```

```mermaid
flowchart TD
    Q[用户提问] --> NL["POST /api/ai/nl/ask"]
    NL --> DATA["Java 取数：商品 / 日期 / 差评标签 / 差评率 / 预警"]
    DATA --> PB["ActionPlaybookLoader 读取 ai/action-playbook.yml"]
    PB --> MAP["按 tagName 把四级负向标签映射到问题大类"]
    MAP --> TRIG{是否触发?}
    TRIG -->|安全类条数 ≥ safetyMinCount| P0["该类全部 P0 候选"]
    TRIG -->|大类占比或条数达门槛| T2["该类动作进入候选"]
    TRIG -->|差评率达预警线或未解决预警| T3["按权重补入前列大类"]
    P0 --> SEL["ActionPlaybookService 排序并截断：每层最多 2 条，合计最多 5 条"]
    T2 --> SEL
    T3 --> SEL
    SEL --> OUT["返回 actionId 清单 + 触发依据 + omitted"]
    OUT --> M{"模型可用且 EAGLE_AI_AGENT_ENABLED 开?"}
    M -->|是| TOOL["模型可调 get_action_playbook"]
    TOOL --> PICK["模型只从返回的 actionId 中挑选 / 解释"]
    PICK --> VAL{"actionId 都在返回集内?"}
    VAL -->|否，丢弃自创项；若全被丢弃| RULE["规则链路直接采用 Java 入选清单"]
    VAL -->|是| ANS["分层建议 + 建议跟进小卡 + 仅供参考"]
    M -->|否| RULE
    RULE --> ANS
```

---

## 1. 目标与边界

### 1.1 必须做到

- 把规则库落为 `backend/src/main/resources/ai/action-playbook.yml`，启动时加载到内存，**不入库**。修改 YAML 后需重启后端；本轮不要做热更新。
- 启动校验：`tagMapping` 的每个键必须存在于 `backend/src/main/resources/demo/beauty/维度快照.json` 的 `tags[].id`；全部 `actionId` 全局唯一；必填字段不得为空；`owner` 必须落在部门名单里；`layer` / `priority` 必须是合法枚举。未在映射表中的新标签不触发动作，打 warn 日志，不要猜测归类。
- Java 用 `ActionPlaybookService` 按 sku + date 统计当日差评标签分布、计算触发、安全类 P0、差评率达预警线后按权重补入、分层限额、排序，并返回触发依据。
- 新增第 7 个只读工具 `get_action_playbook`，HTTP / 鉴权 / 只读约束与现有 6 个工具相同。本工具自己统计窗口内负向标签，不依赖模型先调 `get_negative_reasons`。
- 规则回退链路直接调用该服务生成 `actions`，不再使用「相关同学，请核对原话」或「品类运营 / 质检」这类空泛模板（没有差评标签时除外）。
- `AiDemoModels.NlResponse` 扩展分层 `actions`，新增 `adviceDisclaimer`；`EvidenceBlock` 新增 `actionFollowups` 与 `disclaimer`。
- eagle-ai 工具清单加入第 7 个工具；提示词要求只能从返回动作中挑选、组合、解释；`actionId` 必须在工具返回集内，数字走现有 `allowed_numbers`；失败由 Java 规则生成。
- 前端把「建议动作」按立即 / 短期 / 观察分层渲染（部门、优先级、目标指标），数据回显新增「建议跟进」小卡，标明「AI 建议，仅供参考」。
- 前端仍只调 `/api/ai/nl/ask`。不要做流式、登录、入库、工单派发。

### 1.2 明确不要做

- 不要改前端主合同，不要让助手直打 `8100` 或 `/api/ai/tools/*`。
- 不要让模型或 Python 直连数据库，不要让模型心算触发阈值或自创 `actionId`。
- 不要把正向 / 提及标签或一至三级体系节点配动作。
- 不要把「品牌信任负向」按真伪 / 假货 P0 处理。不要引入本体系不存在的「过敏」「假货」标签名。不要使用 `TagTaxonomy.java`（那是数码 / 手机标签）。
- 不要把建议写成医疗诊断、功效承诺或下架命令。安全类动作止于回访、记录批次、核查留样、评估是否暂停出货，最终处置由人决定。
- 不要把规则库写入 MySQL / H2，不要做建议工单流转或自动改预警状态，不要调用 `AlertService.scan()`。
- 不要把工具调用上限从 3 改到 4。不要做 YAML 热更新。不要先补一版新静态预览再开工（实现以本文和规则库为准，色板跟上现有预览即可）。
- 不要把预览或其他文档里的示例差评率写进验收数字。精华A 在 2026-11-12 的锚点只有 30 / 18 / 9 / 3 / 60% / -33.33，以及 9 个负向标签各 2 条。

### 1.3 已定稿决策（按规则库初稿默认值，可在 YAML 中调整）

| 项 | 定稿值 | 说明 |
| --- | --- | --- |
| 大类占比门槛 `categorySharePct` | 20 | 该大类占当日差评比（%） |
| 大类条数门槛 `categoryMinCount` | 3 | 该大类当日差评条数 |
| 商品差评率预警线 `skuBadRatePct` | 40 | 与 `BeautyDemoImportService.ensurePresetRule()` 预置预警一致 |
| 最小样本 `skuMinSample` | 20 | 与预置预警最小样本一致 |
| 3 天目标差评率 `targetBadRatePct` | 40 | 观察项的回落目标，与预警解除线对齐 |
| 安全类 `safetyMinCount` | 1 | 使用耐受负向出现即 P0 |
| 部门名称 | 品控 / 客服 / 运营 / 商品详情 / 仓配 / 市场 | 不再用提示词里的「品类运营 / 质检」 |
| 品牌信任 | 不按真伪 P0 | 原文是宣传与体验差距；本大类不设立即处理 |
| 分层限额 | 合计 ≤ 5 条，每层 ≤ 2 条 | 精华A 示例会占满；立即处理名额被安全类占满后，包装 24 小时退换只进 `omitted`，不自动改层，不强制给渗漏保留立即名额 |
| 工具调用上限 | 仍为 3 | 按《工具调用改造实施文档》，`EAGLE_AI_AGENT_MAX_TOOL_CALLS` 默认 3。本工具可凭 sku + date 自行统计，3 次通常够用 |
| 预警记录 | 用「已达预警线」作为触发 | 不编造预警单号；`get_alerts` 有未解决记录则为 `alertOpen=true`，否则当差评率已达标且样本足够时仍视为达到预警线 |
| 静态预览 | 不另出一版再改前端 | 分层建议与跟进卡直接按本文实现 |

以上数字和名称在 YAML 的 `thresholds` / `limits` / `departments` 里集中配置，**已定稿、可在 YAML 中调整**。确认后的改动只改 YAML，不改排序代码。

---

## 2. 现状（已对照真实代码，不要推倒重来）

环境与栈：本机仓库 `/Users/hanyongbo/就业项目/mvp`。backend 为 Spring Boot 3.5.16 / JDK 17，包名 `com.xiaomi.eagle`，主库 H2，端口 8080。eagle-ai 为 FastAPI，`APP_VERSION = "0.5.0"`（界面文档写的是 0.4.0，以代码为准；本轮若改 `agent.py` / `app.py`，版本号与文件头注释保持一致即可，不必单纯为本文升版本）。前端 Vue 3 + Element Plus + 已引入的 ECharts。演示数据集区间 2026-10-15 ~ 2026-11-13，默认扫描日在 2026-11-13 当天为 **2026-11-12**。PSI 口径：\((好评 - 差评) / (好评 + 差评) \times 100\)，不含中评，两位 HALF_UP。

### 2.1 已经落地、本轮要复用的部分

| 位置 | 现状 | 本轮怎么用 |
| --- | --- | --- |
| `frontend/src/components/AiAssistantPanel.vue` 与 `frontend/src/components/assistant/`（`AssistantHistory.vue` / `AssistantMessage.vue` / `AnswerEvidence.vue` / `AssistantMiniChart.vue`） | 居中窗口、左侧会话、四段回答、指标卡 / 迷你图 / 摘录 / 来源 / 跳转已经在代码里。 | 不要重做壳。只改「建议动作」的渲染和回显里新增跟进卡。 |
| `frontend/src/composables/useAiAssistant.js` | 会话历史已是 v2（`eagle.beauty.aiAssistant.sessions.v2`），会把 `actions` 和 `evidence` 写入本机。 | **必须改**：现在 `actions` 被 `slice(0, 3)` 截断，本轮最多 5 条，截断上限要改为 5；同时要持久化 `adviceDisclaimer` 和 `evidence.actionFollowups`。 |
| `aiApi.nlAsk` → `POST /api/ai/nl/ask` | 已接好，超时 90 秒。 | 不要改 URL。 |
| `AiDemoModels.NlResponse` | 已有 `conclusion` / `riskLevel` / `evidencePoints` / `causes` / `actions` / `evidence` / `provider` / `toolCalls` / `suggestedQuestions`。 | 扩展字段，不要另起 `suggestions` / `playbook` 顶层名。 |
| `AiDemoModels.AnswerAction` | **只有** `owner` / `priority` / `text`。 | 追加 `actionId` / `layer` / `layerLabel` / `categoryId` / `categoryName` / `triggerReason` / `watchMetric` / `expectedEffect` / `riskNote` / 可选 `title`。 |
| `AiDemoModels.EvidenceBlock` | 已有 metrics / charts / quotes / sources / links，**没有** `actionFollowups`、`disclaimer`。 | 追加这两个字段。`AiEvidenceAssembler.build(...)` 要能带上跟进卡；空块判断要把跟进卡算进去。 |
| `AiDemoService.nlAsk` / `ruleAsk` / `agentAsk` / `structuredTemplate` | 开关打开先走 agent，失败回退规则。规则链路已有 `RANKING`。模板建议仍是扁平的「品类运营 / 客服 / 质检」，优先级还是 `high` / `medium` / `low`。 | 在组装完 facts / evidence 之后，用 `ActionPlaybookService` 的入选清单覆盖 `actions` 和 `evidence.actionFollowups`。`/v1/analyze` 若仍返回旧动作，以规则库清单为准，不要让旧模板残留。 |
| `AiDemoService.isDispersion` / `negativeTags` / `skuStats` / `alertsCovering` / `metricMap` / `range` / `applyCategory` | 包可见，工具与规则链路已共用。`isDispersion`：标签数 ≥ 4 且最大单标签条数 ≤ `max(3, 差评数 / 5)`。 | 选择器必须调用这些方法，禁止再抄一份口径不同的取数。禁止在新工具里调用 `scan`。 |
| `AiToolService` / `AiToolController` / `AiToolAuthInterceptor` / `config/AiToolWebConfig` | 6 个只读工具已落地。`TOOL_NAMES` 与 `invoke` 的 switch、控制器 Swagger 说明都只列了这 6 个。鉴权是本机回环 + `X-Eagle-Internal-Token`，空令牌 503。 | 在现有机制上加第 7 个名字，不要另起一套鉴权。 |
| `AiQueryParser` | 今天 / 昨天 / 本周、商品别名（全名、精华A、`externalSkuId`）、区间校验。 | 第 7 个工具的日期和 sku 解析必须走它。 |
| `AiToolService.getSkuRanking` | 已按差评率重排，禁止直接用 PSI 从高到低的默认 `skuRanking`。 | 提问未点名商品时，选择器先按 `sampleOk=true` 优先取第 1 名，再对该商品算建议。不要对 6 个商品同时铺开 5 条建议。 |
| `eagle-ai/agent.py` 的 `TOOLS` / `SYSTEM_PROMPT` / `_filter_actions` | 仍写「可用工具只有 6 个」；`actions` 限 1～3 条；`owner` 限定「品类运营 / 客服 / 质检」；`priority` 只接受 `high` / `medium` / `low`；**没有** `actionId` 白名单。 | 必须按第 7 节改。`_filter_actions` 的 3 条上限改为 5，并按返回集过滤 `actionId`。 |
| `platform/ai/AnswerActionDto` / `AgentAskResponse` | DTO 同样只有 `owner` / `priority` / `text`。 | 同步扩展字段，否则模型返回的 `actionId` / `layer` 到不了 Java。 |
| `BeautyDemoImportService.ensurePresetRule()` | 演示护肤精华A、`NEGATIVE_RATIO`、阈值 40%、最小样本 20、窗口 1 天、级别 HIGH。 | 差评率达标的判断与它对齐，但不要编造预警记录 id。 |

### 2.2 对照规则库，代码里必须一起改的不符之处

1. **`normalizePriority` 会把 P0 毁掉。** `AiDemoService.normalizePriority` 目前把入参交给 `normalizeRisk`，只接受 `high` / `medium` / `low`，其它一律变成 `medium`。如果直接把规则库的 `P0` 塞进去，会被改成「中」。本轮必须改这个方法：保留 `P0` / `P1` / `P2`；仅把旧值做兼容映射（`high`→`P0`，`medium` / `mid`→`P1`，`low`→`P2`）。前端新窗口优先显示 P0 / P1 / P2。
2. **标签对不上 YAML 的键。** `entity/Tag` 和 `ViewModels.FocusPoint.tagId` 用的是数据库自增 `Long`，**没有**保存 `beauty-demo-tag-tolerance-negative` 这种 taxonomy id。`CommentView.tags` 是标签名列表（如「使用耐受负向」）。`StatisticsService.focusPoints` 写入的是 `tagName`。选择器必须按 **tagName**（以及工具入参里可能出现的 taxonomy id）去查 `tagMapping`，禁止拿 `FocusPoint.tagId` 去和 YAML 的键做 equals。启动校验对照的是维度快照里的字符串 id，不是数据库主键。
3. **前端会先截成 3 条。** `useAiAssistant.js` 里 `actions: payload.actions.slice(0, 3)`，`toolCalls` 上限是 6。不改这两处，即使后端返回 5 条，历史回看也只剩 3 条；第 7 次工具轨迹也可能被切掉。改为 `actions` 最多 5 条，`toolCalls` 最多 7 条。
4. **`AssistantMessage.vue` 还是扁平列表**，文案是「（优先级：高 / 中 / 低）」，没有层标题，也没有部门 + P0 的展示。要按第 8 节改成三层渲染。缺 `layer` 的旧历史：`P0` / `high` 归入立即，其余归入短期，避免旧记录空白。
5. **规则模板还在用旧部门名。** `structuredTemplate` 在 RANKING / SKU_STATUS 等分支里写「品类运营」「质检」「相关同学」。有规则库入选清单时必须整表替换，不要和旧动作混排。
6. **仓库里还没有** `backend/src/main/resources/ai/`，也没有 `ActionPlaybook*` 类。
7. **不要用错标签体系。** `TagTaxonomy.java` 是数码 / 手机标签，不是本规则库来源。

---

## 3. 统计口径与选择算法（必须与规则库第 5 节一致）

- 窗口默认是请求中的业务日（「今天」= 请求 `date`，缺省为扫描日，通常 2026-11-12），不是操作系统日历今天。解析走 `AiQueryParser`。
- 差评率 = 差评 /（好评 + 中评 + 差评）× 100；PSI =（好评 − 差评）/（好评 + 差评）× 100，不含中评。小数与现有工具一致：差评率、占比保留 2 位，PSI 为 -33.33。
- 大类条数 = 映射到该大类的四级负向标签条数之和；占当日差评比 = 大类条数 / 当日差评数。差评数为 0 则不触发任何动作，返回空清单并说明「没有差评标签，无法给出建议」，不出「建议跟进」卡。
- `tagDispersion` 调用 `AiDemoService.isDispersion`。分散时原因分析必须写「不宜单一归因」，建议动作仍按排序给出，观察项盯总体差评率，而不是只盯一个标签。
- `alertOpen`：若 `alertsCovering`（内部是 `alertService.records`，**禁止 scan**）能拿到该对象的未解决预警则为 true；否则当差评率 ≥ 40% 且样本 ≥ 20 时仍为 true，并在 `alertRule` 里写口径，不要虚构记录 id。
- 全盘提问（没有 sku）：先按 `AiToolService.getSkuRanking`（`metric=badRate`，`sampleOk=true` 优先）取第 1 名，再对该商品做本章计算。
- 只问品类、没有点名商品：对品类合计做同样计算，动作文案写品类名，并建议再下钻到具体 sku。
- `NO_DATA` / 窗口在数据集之外：不给建议动作，也不出「建议跟进」卡。
- `UNSUPPORTED` 闲聊：保持现有 3 条引导，不出规则库动作。
- 有差评但一个负向标签都没有：说明「接口未给出差评标签，无法给出针对性建议」；若差评率或预警已触发，可只出 `sku-watch-badrate-3d`，否则动作列表为空。
- 正向提问（例如「精华A好评在夸什么」）不触发负向动作。

### 3.1 大类如何进入候选

按顺序打标，满足一条即可进入候选（`count = 0` 的大类永远不进入）：

1. **安全类**：`tolerance-safety` 条数 ≥ `safetyMinCount`（1，已定稿、可在 YAML 中调整）。以后若增加真伪类，同样走这一条；**现在不要把 `brand-expectation` 当安全类**。
2. **占比 / 条数门槛**：该大类占当日差评比 ≥ `categorySharePct`（20）或条数 ≥ `categoryMinCount`（3）。
3. **商品级补入**：商品当日评论数 ≥ `skuMinSample`（20），且（差评率 ≥ `skuBadRatePct`（40）或存在未解决预警 / 已达预警线）时，即使各标签都未达第 2 条，也将「排序后的前列大类」补入候选，直到按 3.2 能够凑满动作名额，或没有更多 `count > 0` 的大类为止。

第 3 条是为演示日这种「9 个标签各 2 条、各占 11.11%、全部达不到 20%」的情况准备的。没有这一条，除安全类以外都不会出建议。

### 3.2 动作排序与截断

1. 在候选大类中展开其 YAML 动作。商品级观察动作 `sku-watch-badrate-3d` 在发生「商品级补入」或差评率 ≥ 40% 时加入观察层候选。
2. 排序键，从前到后：层（立即 → 短期 → 观察）；优先级（P0 → P1 → P2）；所属大类权重（权重大的在前）；该大类占差评比降序、条数降序；YAML 中的书写顺序（保证稳定，禁止随机）。
3. 按上面的顺序贪心选取：每层最多 2 条，合计最多 5 条，同一 `actionId` 只出现一次。安全类 P0 优先占立即处理的名额（精华A 示例会占满立即 2 条：客服回访 + 品控核批次）。
4. 因名额已满而未入选的立即处理动作，**不要自动改层**。在 `omitted` 里列出前 3 个未入选动作及原因（例如「立即处理名额已满」）。模型默认不要把 `omitted` 写进回答。
5. 模型可以在入选清单内减少条数，但不得增加，不得换 `actionId`，不得改部门与优先级。规则回退直接采用 Java 截断后的清单。

---

## 4. 规则库存放、完整 YAML 与启动校验

路径：`backend/src/main/resources/ai/action-playbook.yml`（打包进 classpath，启动时由 `ActionPlaybookLoader` 加载，内存保存，**不入库**）。修改 YAML 后需要重启后端才生效。

下面是从规则库转写的**完整文件**，实施时可直接粘贴。共 74 条 `tagMapping`、10 个问题大类 + 1 个商品级跟进、32 个唯一 `actionId`。阈值、部门、限额均为已定稿值，可在 YAML 中调整。

```yaml
version: "beauty-action-playbook-v1"
# 已定稿（2026-11-13），阈值 / 部门 / 限额 / 动作文案均可在本 YAML 中调整，不必改排序代码。
disclaimer: "AI 建议，仅供参考，不替代人工决策。数据为模拟数据，不代表真实消费者调查或安全 / 功效结论。"

# 以下阈值已定稿，可在 YAML 中调整。与预置预警口径对齐：差评率 40%、最小样本 20。
thresholds:
  safetyMinCount: 1
  categorySharePct: 20
  categoryMinCount: 3
  skuBadRatePct: 40
  skuMinSample: 20
  targetBadRatePct: 40
  watchDaysShort: 3
  watchDaysLong: 14

limits:
  maxPerLayer: 2
  maxTotal: 5

# 已定稿：不用「品类运营 / 质检」这套旧词，回答与回显统一用下面六个部门。
departments: [品控, 客服, 运营, 商品详情, 仓配, 市场]

layers:
  immediate: { label: 立即处理, window: 24小时内 }
  short_term: { label: 短期优化, window: 1-2周 }
  watch: { label: 持续观察, window: 3天或2周 }

# 74 个标签节点的全量映射。键必须等于 维度快照.json 的 tags[].id。
# 运行时按 tagName（及可选的 taxonomy id）匹配 FocusPoint / 评论标签，不要用数据库自增 tagId。
# 只有 polarity=NEGATIVE 且 actionable=true 的四级标签会触发动作。
tagMapping:
  beauty-demo-module-0:
    name: 产品
    level: 1
    polarity: NONE
    categoryId: null
    actionable: false
  beauty-demo-module-1:
    name: 销售
    level: 1
    polarity: NONE
    categoryId: null
    actionable: false
  beauty-demo-module-2:
    name: 服务受众
    level: 1
    polarity: NONE
    categoryId: null
    actionable: false
  beauty-demo-module-3:
    name: 品牌宣传
    level: 1
    polarity: NONE
    categoryId: null
    actionable: false
  beauty-demo-group-moisture:
    name: 保湿体验
    level: 2
    polarity: NONE
    categoryId: efficacy-gap
    actionable: false
  beauty-demo-group-texture:
    name: 肤感质地
    level: 2
    polarity: NONE
    categoryId: texture-feel
    actionable: false
  beauty-demo-group-tolerance:
    name: 使用耐受
    level: 2
    polarity: NONE
    categoryId: tolerance-safety
    actionable: false
  beauty-demo-group-scent:
    name: 气味体验
    level: 2
    polarity: NONE
    categoryId: scent
    actionable: false
  beauty-demo-group-packaging:
    name: 美妆包装
    level: 2
    polarity: NONE
    categoryId: packaging-seal
    actionable: false
  beauty-demo-group-coverage:
    name: 遮瑕表现
    level: 2
    polarity: NONE
    categoryId: efficacy-gap
    actionable: false
  beauty-demo-group-lasting:
    name: 持妆表现
    level: 2
    polarity: NONE
    categoryId: shade-lasting
    actionable: false
  beauty-demo-group-shade:
    name: 底妆色号
    level: 2
    polarity: NONE
    categoryId: shade-lasting
    actionable: false
  beauty-demo-group-lipcolor:
    name: 唇妆显色
    level: 2
    polarity: NONE
    categoryId: shade-lasting
    actionable: false
  beauty-demo-group-lipfeel:
    name: 唇部肤感
    level: 2
    polarity: NONE
    categoryId: texture-feel
    actionable: false
  beauty-demo-group-delivery:
    name: 物流运输
    level: 2
    polarity: NONE
    categoryId: logistics
    actionable: false
  beauty-demo-group-price:
    name: 价格体验
    level: 2
    polarity: NONE
    categoryId: price-promo
    actionable: false
  beauty-demo-group-service:
    name: 售后服务
    level: 2
    polarity: NONE
    categoryId: after-sales
    actionable: false
  beauty-demo-group-brand:
    name: 品牌信任
    level: 2
    polarity: NONE
    categoryId: brand-expectation
    actionable: false
  beauty-demo-object-moisture:
    name: 保湿体验评价
    level: 3
    polarity: NONE
    categoryId: efficacy-gap
    actionable: false
  beauty-demo-object-texture:
    name: 肤感质地评价
    level: 3
    polarity: NONE
    categoryId: texture-feel
    actionable: false
  beauty-demo-object-tolerance:
    name: 使用耐受评价
    level: 3
    polarity: NONE
    categoryId: tolerance-safety
    actionable: false
  beauty-demo-object-scent:
    name: 气味体验评价
    level: 3
    polarity: NONE
    categoryId: scent
    actionable: false
  beauty-demo-object-packaging:
    name: 美妆包装评价
    level: 3
    polarity: NONE
    categoryId: packaging-seal
    actionable: false
  beauty-demo-object-coverage:
    name: 遮瑕表现评价
    level: 3
    polarity: NONE
    categoryId: efficacy-gap
    actionable: false
  beauty-demo-object-lasting:
    name: 持妆表现评价
    level: 3
    polarity: NONE
    categoryId: shade-lasting
    actionable: false
  beauty-demo-object-shade:
    name: 底妆色号评价
    level: 3
    polarity: NONE
    categoryId: shade-lasting
    actionable: false
  beauty-demo-object-lipcolor:
    name: 唇妆显色评价
    level: 3
    polarity: NONE
    categoryId: shade-lasting
    actionable: false
  beauty-demo-object-lipfeel:
    name: 唇部肤感评价
    level: 3
    polarity: NONE
    categoryId: texture-feel
    actionable: false
  beauty-demo-object-delivery:
    name: 物流运输评价
    level: 3
    polarity: NONE
    categoryId: logistics
    actionable: false
  beauty-demo-object-price:
    name: 价格体验评价
    level: 3
    polarity: NONE
    categoryId: price-promo
    actionable: false
  beauty-demo-object-service:
    name: 售后服务评价
    level: 3
    polarity: NONE
    categoryId: after-sales
    actionable: false
  beauty-demo-object-brand:
    name: 品牌信任评价
    level: 3
    polarity: NONE
    categoryId: brand-expectation
    actionable: false
  beauty-demo-tag-moisture-negative:
    name: 保湿体验负向
    level: 4
    polarity: NEGATIVE
    categoryId: efficacy-gap
    actionable: true
  beauty-demo-tag-moisture-none:
    name: 保湿体验提及
    level: 4
    polarity: NONE
    categoryId: efficacy-gap
    actionable: false
  beauty-demo-tag-moisture-positive:
    name: 保湿体验正向
    level: 4
    polarity: POSITIVE
    categoryId: efficacy-gap
    actionable: false
  beauty-demo-tag-texture-negative:
    name: 肤感质地负向
    level: 4
    polarity: NEGATIVE
    categoryId: texture-feel
    actionable: true
  beauty-demo-tag-texture-none:
    name: 肤感质地提及
    level: 4
    polarity: NONE
    categoryId: texture-feel
    actionable: false
  beauty-demo-tag-texture-positive:
    name: 肤感质地正向
    level: 4
    polarity: POSITIVE
    categoryId: texture-feel
    actionable: false
  beauty-demo-tag-tolerance-negative:
    name: 使用耐受负向
    level: 4
    polarity: NEGATIVE
    categoryId: tolerance-safety
    actionable: true
  beauty-demo-tag-tolerance-none:
    name: 使用耐受提及
    level: 4
    polarity: NONE
    categoryId: tolerance-safety
    actionable: false
  beauty-demo-tag-tolerance-positive:
    name: 使用耐受正向
    level: 4
    polarity: POSITIVE
    categoryId: tolerance-safety
    actionable: false
  beauty-demo-tag-scent-negative:
    name: 气味体验负向
    level: 4
    polarity: NEGATIVE
    categoryId: scent
    actionable: true
  beauty-demo-tag-scent-none:
    name: 气味体验提及
    level: 4
    polarity: NONE
    categoryId: scent
    actionable: false
  beauty-demo-tag-scent-positive:
    name: 气味体验正向
    level: 4
    polarity: POSITIVE
    categoryId: scent
    actionable: false
  beauty-demo-tag-packaging-negative:
    name: 美妆包装负向
    level: 4
    polarity: NEGATIVE
    categoryId: packaging-seal
    actionable: true
  beauty-demo-tag-packaging-none:
    name: 美妆包装提及
    level: 4
    polarity: NONE
    categoryId: packaging-seal
    actionable: false
  beauty-demo-tag-packaging-positive:
    name: 美妆包装正向
    level: 4
    polarity: POSITIVE
    categoryId: packaging-seal
    actionable: false
  beauty-demo-tag-coverage-negative:
    name: 遮瑕表现负向
    level: 4
    polarity: NEGATIVE
    categoryId: efficacy-gap
    actionable: true
  beauty-demo-tag-coverage-none:
    name: 遮瑕表现提及
    level: 4
    polarity: NONE
    categoryId: efficacy-gap
    actionable: false
  beauty-demo-tag-coverage-positive:
    name: 遮瑕表现正向
    level: 4
    polarity: POSITIVE
    categoryId: efficacy-gap
    actionable: false
  beauty-demo-tag-lasting-negative:
    name: 持妆表现负向
    level: 4
    polarity: NEGATIVE
    categoryId: shade-lasting
    actionable: true
  beauty-demo-tag-lasting-none:
    name: 持妆表现提及
    level: 4
    polarity: NONE
    categoryId: shade-lasting
    actionable: false
  beauty-demo-tag-lasting-positive:
    name: 持妆表现正向
    level: 4
    polarity: POSITIVE
    categoryId: shade-lasting
    actionable: false
  beauty-demo-tag-shade-negative:
    name: 底妆色号负向
    level: 4
    polarity: NEGATIVE
    categoryId: shade-lasting
    actionable: true
  beauty-demo-tag-shade-none:
    name: 底妆色号提及
    level: 4
    polarity: NONE
    categoryId: shade-lasting
    actionable: false
  beauty-demo-tag-shade-positive:
    name: 底妆色号正向
    level: 4
    polarity: POSITIVE
    categoryId: shade-lasting
    actionable: false
  beauty-demo-tag-lipcolor-negative:
    name: 唇妆显色负向
    level: 4
    polarity: NEGATIVE
    categoryId: shade-lasting
    actionable: true
  beauty-demo-tag-lipcolor-none:
    name: 唇妆显色提及
    level: 4
    polarity: NONE
    categoryId: shade-lasting
    actionable: false
  beauty-demo-tag-lipcolor-positive:
    name: 唇妆显色正向
    level: 4
    polarity: POSITIVE
    categoryId: shade-lasting
    actionable: false
  beauty-demo-tag-lipfeel-negative:
    name: 唇部肤感负向
    level: 4
    polarity: NEGATIVE
    categoryId: texture-feel
    actionable: true
  beauty-demo-tag-lipfeel-none:
    name: 唇部肤感提及
    level: 4
    polarity: NONE
    categoryId: texture-feel
    actionable: false
  beauty-demo-tag-lipfeel-positive:
    name: 唇部肤感正向
    level: 4
    polarity: POSITIVE
    categoryId: texture-feel
    actionable: false
  beauty-demo-tag-delivery-negative:
    name: 物流运输负向
    level: 4
    polarity: NEGATIVE
    categoryId: logistics
    actionable: true
  beauty-demo-tag-delivery-none:
    name: 物流运输提及
    level: 4
    polarity: NONE
    categoryId: logistics
    actionable: false
  beauty-demo-tag-delivery-positive:
    name: 物流运输正向
    level: 4
    polarity: POSITIVE
    categoryId: logistics
    actionable: false
  beauty-demo-tag-price-negative:
    name: 价格体验负向
    level: 4
    polarity: NEGATIVE
    categoryId: price-promo
    actionable: true
  beauty-demo-tag-price-none:
    name: 价格体验提及
    level: 4
    polarity: NONE
    categoryId: price-promo
    actionable: false
  beauty-demo-tag-price-positive:
    name: 价格体验正向
    level: 4
    polarity: POSITIVE
    categoryId: price-promo
    actionable: false
  beauty-demo-tag-service-negative:
    name: 售后服务负向
    level: 4
    polarity: NEGATIVE
    categoryId: after-sales
    actionable: true
  beauty-demo-tag-service-none:
    name: 售后服务提及
    level: 4
    polarity: NONE
    categoryId: after-sales
    actionable: false
  beauty-demo-tag-service-positive:
    name: 售后服务正向
    level: 4
    polarity: POSITIVE
    categoryId: after-sales
    actionable: false
  beauty-demo-tag-brand-negative:
    name: 品牌信任负向
    level: 4
    polarity: NEGATIVE
    categoryId: brand-expectation
    actionable: true
  beauty-demo-tag-brand-none:
    name: 品牌信任提及
    level: 4
    polarity: NONE
    categoryId: brand-expectation
    actionable: false
  beauty-demo-tag-brand-positive:
    name: 品牌信任正向
    level: 4
    polarity: POSITIVE
    categoryId: brand-expectation
    actionable: false

categories:
  - id: tolerance-safety
    name: 使用安全与耐受
    safety: true
    weight: 100
    actions:
      - actionId: tolerance-cs-callback-24h
        layer: immediate
        owner: 客服
        priority: P0
        title: 回访刺痛 / 泛红差评用户
        text: 24小时内回访「刺痛 / 泛红 / 已停用」差评用户，记录购买渠道、可提供的批次或生产日期、使用方法，优先办理退换，并告知停止使用。
        watchMetric: 使用耐受负向条数
        expectedEffect: 3天内不再新增同类差评（已定稿，可在 YAML 中调整）
        riskNote: 这是模拟评论中的主诉，回访时不要做医疗诊断，不要承诺「安全无刺激」。
      - actionId: tolerance-qc-batch-24h
        layer: immediate
        owner: 品控
        priority: P0
        title: 核查批次留样与配方
        text: 品控核查相关批次留样与成分 / 配方说明，评估是否暂停问题批次出货，结果书面同步运营。
        watchMetric: 是否完成批次核查
        expectedEffect: 3天内差评率由当前值向 40% 回落（已定稿，可在 YAML 中调整）
        riskNote: 暂停出货由人工决策，AI 只建议评估，不自动下架。
      - actionId: tolerance-detail-warning-2w
        layer: short_term
        owner: 商品详情
        priority: P1
        title: 详情页补充耐受提示
        text: 详情页与包装补充「敏感肌谨慎使用 / 先在小范围试涂」等提示，核对宣传是否暗示「温和无刺激」。
        watchMetric: 2周内使用耐受负向占差评比
        expectedEffect: 2周内使用耐受负向占差评比下降（已定稿，可在 YAML 中调整）
        riskNote: 不得改写成功效承诺。
      - actionId: tolerance-watch-3d
        layer: watch
        owner: 运营
        priority: P0
        title: 连续 3 天盯耐受差评
        text: 连续 3 天盯使用耐受负向条数、差评率和未解决预警。
        watchMetric: 差评率、使用耐受负向条数
        expectedEffect: 3天内差评率降到 40% 以下，耐受负向不再新增（已定稿，可在 YAML 中调整）
        riskNote: 若条数继续增加，应升级人工处置，而不是继续「观察」。

  - id: packaging-seal
    name: 包装与密封
    safety: false
    weight: 90
    actions:
      - actionId: packaging-return-24h
        layer: immediate
        owner: 客服
        priority: P1
        title: 渗漏差评优先退换
        text: 为「密封不严 / 渗漏」差评优先办理退换，登记物流单与外盒、瓶口情况。
        watchMetric: 24小时内渗漏类工单是否办结
        expectedEffect: 24小时内渗漏类工单办结（已定稿，可在 YAML 中调整）
        riskNote: 与物流外盒压损分开登记，不要混为一谈。
      - actionId: packaging-wh-check-24h
        layer: immediate
        owner: 仓配
        priority: P1
        title: 抽检在库包装密封
        text: 仓配抽检在库与待发包装，排查密封件与装箱挤压。
        watchMetric: 抽检不合格件数
        expectedEffect: 完成抽检并记录不合格件数（已定稿，可在 YAML 中调整）
        riskNote: 抽检范围由仓配决定，AI 不定仓位。
      - actionId: packaging-seal-improve-2w
        layer: short_term
        owner: 品控
        priority: P1
        title: 评估瓶口密封与内衬
        text: 品控评估瓶口 / 管体密封与内衬方案，必要时改包装工艺。
        watchMetric: 2周内美妆包装负向占比
        expectedEffect: 2周内美妆包装负向占比下降（已定稿，可在 YAML 中调整）
        riskNote: 改包装需验证，不在演示里承诺完成日期。
      - actionId: packaging-watch-14d
        layer: watch
        owner: 运营
        priority: P2
        title: 连续 2 周盯包装负向
        text: 连续 2 周盯包装负向条数与占比。
        watchMetric: 包装负向占差评比
        expectedEffect: 包装负向占差评比回落（已定稿，可在 YAML 中调整）
        riskNote: ""

  - id: efficacy-gap
    name: 功效不达预期
    safety: false
    weight: 80
    actions:
      - actionId: efficacy-cs-expectation-24h
        layer: immediate
        owner: 客服
        priority: P1
        title: 功效差评做预期管理
        text: 客服对「保湿不够 / 遮瑕不够」差评做预期管理回复，说明用法与适用边界，避免加码承诺效果。动作文案按实际出现的标签选：精华写保湿，粉底写遮瑕，两者都有则都写。
        watchMetric: 该类差评是否已回复
        expectedEffect: 该类差评完成回复（已定稿，可在 YAML 中调整）
        riskNote: 禁止承诺「一定补水 / 一定遮住」。
      - actionId: efficacy-detail-rewrite-2w
        layer: short_term
        owner: 商品详情
        priority: P1
        title: 详情页写清功效边界
        text: 商品详情、主图卖点写清适用边界（如保湿需配合后续护肤、遮瑕覆盖程度），下调无法被评论支撑的功效表述。
        watchMetric: 2周内保湿 / 遮瑕负向占比
        expectedEffect: 2周内保湿 / 遮瑕负向占比下降（已定稿，可在 YAML 中调整）
        riskNote: 不得写成新的功效结论。
      - actionId: efficacy-watch-14d
        layer: watch
        owner: 运营
        priority: P2
        title: 连续 2 周盯功效负向
        text: 改版后 2 周盯该类占差评比。
        watchMetric: 功效类占差评比
        expectedEffect: 功效类占差评比回落（已定稿，可在 YAML 中调整）
        riskNote: ""

  - id: logistics
    name: 物流运输
    safety: false
    weight: 70
    actions:
      - actionId: logistics-compensate-24h
        layer: immediate
        owner: 客服
        priority: P1
        title: 延误压损补发或退换
        text: 对「配送延误 / 外盒压损」出具说明并办理补发或退换。
        watchMetric: 24小时内物流投诉是否办结
        expectedEffect: 24小时内物流投诉办结（已定稿，可在 YAML 中调整）
        riskNote: 外盒压损不要记到包装密封上。
      - actionId: logistics-pack-upgrade-2w
        layer: short_term
        owner: 仓配
        priority: P1
        title: 评估外盒抗压与承运
        text: 仓配评估外盒抗压、填充与承运商时效考核。
        watchMetric: 2周内物流负向占比
        expectedEffect: 2周内物流负向占比下降（已定稿，可在 YAML 中调整）
        riskNote: ""
      - actionId: logistics-watch-14d
        layer: watch
        owner: 运营
        priority: P2
        title: 连续 2 周盯物流负向
        text: 连续 2 周盯物流负向条数与配送时效。
        watchMetric: 物流负向占比
        expectedEffect: 物流负向占比回落（已定稿，可在 YAML 中调整）
        riskNote: ""

  - id: after-sales
    name: 售后服务
    safety: false
    weight: 65
    actions:
      - actionId: service-backlog-24h
        layer: immediate
        owner: 客服
        priority: P1
        title: 当天清理未关闭工单
        text: 当日清理未关闭的退换工单，超时未复的升级主管。
        watchMetric: 未关闭工单数、首次回复时效
        expectedEffect: 当日未关闭工单清零或升级（已定稿，可在 YAML 中调整）
        riskNote: ""
      - actionId: service-sla-2w
        layer: short_term
        owner: 运营
        priority: P1
        title: 复盘回复时效与退换
        text: 复盘回复时效与退换路径，补齐标准话术和升级规则。
        watchMetric: 2周内售后负向占比、平均完结时间
        expectedEffect: 2周内售后负向占比下降（已定稿，可在 YAML 中调整）
        riskNote: ""
      - actionId: service-watch-14d
        layer: watch
        owner: 客服
        priority: P2
        title: 连续 2 周盯售后负向
        text: 连续 2 周盯售后负向条数与完结时效。
        watchMetric: 售后负向占比
        expectedEffect: 售后负向占比回落（已定稿，可在 YAML 中调整）
        riskNote: ""

  - id: texture-feel
    name: 肤感质地
    safety: false
    weight: 55
    actions:
      - actionId: texture-cs-usage-24h
        layer: immediate
        owner: 客服
        priority: P2
        title: 客服补充用量涂抹方法
        text: 客服回复中补充用量与涂抹方法（厚重黏腻或唇部拔干要分开说）。
        watchMetric: 该类差评是否已回复
        expectedEffect: 该类差评完成回复（已定稿，可在 YAML 中调整）
        riskNote: 不要承诺改配方已完成。
      - actionId: texture-detail-2w
        layer: short_term
        owner: 商品详情
        priority: P1
        title: 详情页如实写质地用量
        text: 详情页如实写质地、推荐肤质与用量；唇部产品补充润唇步骤。
        watchMetric: 2周内皮感 / 唇感负向占比
        expectedEffect: 2周内皮感 / 唇感负向占比下降（已定稿，可在 YAML 中调整）
        riskNote: ""
      - actionId: texture-watch-14d
        layer: watch
        owner: 运营
        priority: P2
        title: 连续 2 周盯肤感负向
        text: 连续 2 周盯肤感、唇部肤感负向占比。
        watchMetric: 肤感 / 唇感负向占比
        expectedEffect: 占比回落（已定稿，可在 YAML 中调整）
        riskNote: ""

  - id: shade-lasting
    name: 色号与持妆
    safety: false
    weight: 50
    actions:
      - actionId: shade-cs-guide-24h
        layer: immediate
        owner: 客服
        priority: P1
        title: 提供色号与持妆指引
        text: 客服提供色号选择 / 试色指引，持妆类说明使用场景与补妆。精华类商品通常没有这些标签，有则按实际标签写色号、显色或持妆。
        watchMetric: 该类差评是否已回复
        expectedEffect: 该类差评完成回复（已定稿，可在 YAML 中调整）
        riskNote: 不要保证「上嘴与图完全一致」。
      - actionId: shade-chart-2w
        layer: short_term
        owner: 商品详情
        priority: P1
        title: 更新试色图与持妆说明
        text: 更新试色图、肤色对照或持妆实测说明，减少色差与预期落差。
        watchMetric: 2周内色号 / 显色 / 持妆负向占比
        expectedEffect: 2周内色号 / 显色 / 持妆负向占比下降（已定稿，可在 YAML 中调整）
        riskNote: ""
      - actionId: shade-watch-14d
        layer: watch
        owner: 运营
        priority: P2
        title: 连续 2 周盯色号持妆
        text: 连续 2 周盯该类占比。
        watchMetric: 色号 / 显色 / 持妆负向占比
        expectedEffect: 占比回落（已定稿，可在 YAML 中调整）
        riskNote: ""

  - id: scent
    name: 气味体验
    safety: false
    weight: 45
    actions:
      - actionId: scent-cs-note-24h
        layer: immediate
        owner: 客服
        priority: P2
        title: 说明香型避免误判质量
        text: 客服说明香型特点，避免把「不喜欢气味」说成质量问题。
        watchMetric: 该类差评是否已回复
        expectedEffect: 该类差评完成回复（已定稿，可在 YAML 中调整）
        riskNote: 气味偏好因人而异，不宜承诺改香。
      - actionId: scent-label-2w
        layer: short_term
        owner: 商品详情
        priority: P1
        title: 详情包装标明香型浓度
        text: 详情与包装标明香型及浓度，避免「无香 / 清香」与「香味过浓」冲突。
        watchMetric: 2周内气味负向占比
        expectedEffect: 2周内气味负向占比下降（已定稿，可在 YAML 中调整）
        riskNote: 宣传口径需和市场一起核对。
      - actionId: scent-watch-14d
        layer: watch
        owner: 运营
        priority: P2
        title: 连续 2 周盯气味负向
        text: 连续 2 周盯气味负向占比。
        watchMetric: 气味负向占比
        expectedEffect: 占比回落（已定稿，可在 YAML 中调整）
        riskNote: ""

  - id: price-promo
    name: 价格与促销
    safety: false
    weight: 35
    actions:
      - actionId: price-protect-24h
        layer: immediate
        owner: 客服
        priority: P1
        title: 按政策处理价保投诉
        text: 按价保政策处理「买后很快降价、价保不顺利」的已购用户。
        watchMetric: 24小时内价保工单是否办结
        expectedEffect: 24小时内价保工单办结（已定稿，可在 YAML 中调整）
        riskNote: 按现行政策执行，AI 不临时改价。
      - actionId: price-policy-2w
        layer: short_term
        owner: 运营
        priority: P1
        title: 检视促销节奏与价保
        text: 检视促销节奏与价保规则是否对外说清楚。
        watchMetric: 2周内价格负向占比
        expectedEffect: 2周内价格负向占比下降（已定稿，可在 YAML 中调整）
        riskNote: 市场活动需与运营对齐。
      - actionId: price-watch-14d
        layer: watch
        owner: 运营
        priority: P2
        title: 连续 2 周盯价格负向
        text: 连续 2 周盯价格负向条数，尤其是大促后。
        watchMetric: 价格负向占比
        expectedEffect: 占比回落（已定稿，可在 YAML 中调整）
        riskNote: ""

  - id: brand-expectation
    name: 品牌预期与信任
    safety: false
    weight: 25
    # 注意：本大类不是真伪。原文是「宣传与实际体验存在差距」，不得按假货 P0 处理。本大类不设立即处理。
    actions:
      - actionId: brand-claim-review-2w
        layer: short_term
        owner: 市场
        priority: P1
        title: 核对并下调过满宣传
        text: 市场与商品详情核对主推卖点，下调或删除评论无法支撑的宣传。
        watchMetric: 2周内品牌信任负向占比
        expectedEffect: 2周内品牌信任负向占比下降（已定稿，可在 YAML 中调整）
        riskNote: 不要把该类升级成假货预警。
      - actionId: brand-watch-14d
        layer: watch
        owner: 市场
        priority: P2
        title: 连续 2 周盯品牌信任
        text: 连续 2 周盯品牌信任负向，并对照同期功效、耐受类差评。
        watchMetric: 品牌信任负向占比
        expectedEffect: 占比回落（已定稿，可在 YAML 中调整）
        riskNote: 若以后出现真伪主诉，应单开安全类，不走本动作。

  - id: sku-level
    name: 商品级跟进
    safety: false
    weight: 0
    actions:
      - actionId: sku-watch-badrate-3d
        layer: watch
        owner: 运营
        priority: P1
        title: 连续 3 天盯差评率、PSI
        text: 连续 3 天盯该商品差评率、PSI，以及本轮已入选大类的负向条数。
        watchMetric: 差评率、PSI
        expectedEffect: 3天内差评率降到 40% 以下（已定稿，可在 YAML 中调整，与预警解除线对齐）
        riskNote: 差评点分散时不要把观察目标写成单一标签清零。
```

### 4.1 加载与启动校验

建议新增：

| 类 | 路径 | 职责 |
| --- | --- | --- |
| `ActionPlaybookLoader` | `backend/src/main/java/com/xiaomi/eagle/ai/ActionPlaybookLoader.java` | 启动时用 SnakeYAML（Spring Boot 已传递依赖，不必再加库）读取 `classpath:ai/action-playbook.yml`，做校验，缓存到内存。 |
| `ActionPlaybook`（或 Properties / Models） | 同包，可用内部静态类或 record | 对应 YAML 结构：`version`、`disclaimer`、`thresholds`、`limits`、`departments`、`layers`、`tagMapping`、`categories`。 |
| `ActionPlaybookService` | `backend/src/main/java/com/xiaomi/eagle/ai/ActionPlaybookService.java` | 选择器，见第 5 节。 |

启动校验（`@PostConstruct` 或 `InitializingBean`，校验失败的处理见下）：

1. 文件存在且能解析为 YAML。`version`、`disclaimer`、`thresholds` 八个数字、`limits.maxPerLayer` / `maxTotal`、`departments`、`layers` 三个键都在。
2. 读取 `classpath:demo/beauty/维度快照.json`（`taxonomyVersion=beauty-demo-tags-v1`，`tags` 长度 74）。`tagMapping` 必须恰好覆盖这 74 个 `tags[].id`，不能少、不能多、不能出现快照里没有的 id。每条映射的 `name` 必须与快照 `tags[].name` 一致，`level` / `polarity` 也要一致。
3. `categories` 里每个 `id` 唯一；`tagMapping.categoryId` 非空时必须能在 `categories` 中找到（一级模块的 `categoryId` 可以为 null）。
4. 全部 `actionId` 全局唯一、非空。每条动作必填：`actionId`、`layer`（仅 `immediate` / `short_term` / `watch`）、`owner`（必须落在 `departments`）、`priority`（仅 `P0` / `P1` / `P2`）、`title`（不超过 20 个字，给跟进卡用）、`text`、`watchMetric`、`expectedEffect`。`riskNote` 可空字符串。`safety=true` 的大类，其立即处理动作的 `priority` 必须是 `P0`。
5. `sku-level` 必须存在，且含 `sku-watch-badrate-3d`。
6. 仅四级 `polarity=NEGATIVE` 的标签 `actionable` 可为 true；正向、提及、一至三级节点必须是 `actionable=false`。

校验失败策略（已定稿）：

- 默认 `eagle.ai.playbook.strict=true`：启动失败，避免带着坏规则库做演示。
- 本地若只想先跑看板，可设 `eagle.ai.playbook.strict=false`：打 error 日志，将规则库标为不可用，应用仍启动。此时工具返回明确错误，规则链路写「暂无法给出规则化建议，请先查看差评标签」，**不要让模型自由发挥动作**。
- 运行中若选择器拿到未映射的新标签名：不触发动作，打 warn，不要猜测归类。

`application.yml` 只追加这一项，不要改 agent 开关的默认值（仍为 false）：

```yaml
eagle:
  ai:
    playbook:
      location: classpath:ai/action-playbook.yml
      strict: ${EAGLE_AI_PLAYBOOK_STRICT:true}
```

---

## 5. Java：选择器、第 7 个工具、规则回退、响应字段

### 5.1 `ActionPlaybookService`

包名 `com.xiaomi.eagle.ai`，`@Service`。不要在 Python 里重写一遍触发逻辑。

建议的主方法：

```java
/**
 * 按规则库 + 当日统计选出建议动作。
 * 为什么单独做选择器：模型只能解释清单，不能自己算阈值；
 * 规则回退和工具接口必须拿到同一组 actionId，否则开关开关会给出两套建议。
 */
public PlaybookResult select(PlaybookQuery query)
```

`PlaybookQuery` 字段与工具入参对齐：`date` / `startDate` / `endDate`、`sku`、`category`、可选 `tags`、可选 `categories`（问题大类过滤）。日期和商品解析调用 `AiQueryParser`；非法 sku / 品类抛出已有的 `BusinessException`（400）。取数复用：

- 窗口指标：`statisticsService.overview` + `AiDemoService.metricMap`
- 负向标签：`aiDemoService.negativeTags(query, 200)`（或足够覆盖 14 个负向标签的 limit），再按 **tagName** 汇总到大类
- 分散判断：`aiDemoService.isDispersion(tags, badCount)`
- 预警：`aiDemoService.alertsCovering(start, end)`，不要 `scan`
- 未点名商品：`aiToolService.getSkuRanking(...)` 取 `sampleOk=true` 优先的第 1 名

然后严格按第 3 节做触发、排序、截断。返回对象至少包含规则库 7.2 节的 `data` 字段（见 5.2），外加给前端跟进卡用的短标题（优先用 YAML 的 `title`，不要让前端再截）。

功效类动作文案若同时提到保湿和遮瑕：按**实际出现的标签**选用（精华当日只有保湿，就不要把遮瑕写进触发依据）。实现上可以在 `triggerReason` 和跟进卡的 `title` 里体现实际标签，不必动态改写整段 `text`，但原因分析里只能出现当日有的标签。

### 5.2 第 7 个工具 `get_action_playbook`

路径、鉴权与现有 6 个工具相同：

- `POST /api/ai/tools/get_action_playbook`
- Header：`Content-Type: application/json`，`X-Eagle-Internal-Token`
- 只允许本机回环；前端禁止调用
- 不写库、不触发预警扫描

必须改动的现有挂钩：

- `AiToolService.TOOL_NAMES` 加入 `"get_action_playbook"`
- `AiToolService.invoke` 的 switch 增加分支，内部调用 `getActionPlaybook(args)`，再走现有 `envelope("POST /api/ai/tools/get_action_playbook", args)`
- `AiToolController` 的 `@Operation` 说明从 6 个名字改成 7 个
- 拦截器不用改，`/api/ai/tools/**` 已经覆盖新路径

入参 JSON Schema（发给模型的 function parameters，也是 Java 入参）：

```json
{
  "type": "object",
  "properties": {
    "date": { "type": "string", "description": "单日，如 2026-11-12；也可写今天/昨天。与 startDate/endDate 不要同时用" },
    "startDate": { "type": "string" },
    "endDate": { "type": "string" },
    "sku": { "type": "string", "description": "商品名或简称，如 演示护肤精华A / 精华A；不传则先按差评率取第 1 名再算建议" },
    "category": { "type": "string", "description": "可选，护肤精华 / 粉底液 / 口红" },
    "tags": {
      "type": "array",
      "items": { "type": "string" },
      "description": "可选。四级负向标签名或 taxonomy id；若提供，则只在这些标签上计算。一般不传，由 Java 按窗口自行统计"
    },
    "categories": {
      "type": "array",
      "items": { "type": "string" },
      "description": "可选。问题大类 ID 或名称，仅返回这些大类的动作。一般不传"
    }
  }
}
```

日期越界、商品不存在：与其它工具一样返回 400，agent 捕获后回退，不把 400 丢到前端。`tags` / `categories` 过滤后如果没有任何负向标签，返回计数为 0 的完整字段，`actions` 为空，不要 500。规则库不可用时：`code` 非 0 或 `data.error` 明确说明，让 Java 回退到「暂无法给出规则化建议」。

出参 `data` 的字段都要在（便于 `allowed_numbers` 收集）。完整示例见第 9 节。关键字段：

- 窗口与商品：`windowStart` / `windowEnd` / `sku`（官方名「演示护肤精华A」）/ `category`
- 指标：`totalComments` / `goodCount` / `midCount` / `badCount` / `badRate` / `psi` / `sampleOk` / `tagDispersion`
- 预警：`alertOpen` / `alertRule`（只写口径，不编 id）
- `disclaimer`、`thresholds`（必须把 20 / 3 / 40 / 1 等数字放进 data，模型写「40%」才能通过白名单）、`selectionRule`
- `categoryStats[]`：大类 id / 名称 / count / shareOfNegatives / safety / triggered / triggerReasons / tags
- `actions[]`：入选清单，字段与 `AnswerAction` 扩展后一致
- `omitted[]`：前 3 个未入选，含 `actionId` 与 `reason`

常见路径（仍最多 3 次工具）：`get_sku_ranking` + `get_sku_status` + `get_action_playbook`，或 `get_sku_status` + `get_action_playbook`。不要为了「先查原因再查建议」去改上限。

### 5.3 规则回退链路

在 `AiDemoService.ruleAsk`（以及 `agentAsk` 校验失败后的回退）里，组装完 facts / `AiEvidenceAssembler.build(...)` 之后：

1. 用本轮已经解析出的 sku（或排名第 1 名）和窗口调用 `actionPlaybookService.select(...)`。
2. 用返回的分层 `actions` **整表替换** `structuredTemplate` 或 `/v1/analyze` 产出的旧动作。
3. 把同一批动作转成 `evidence.actionFollowups`，并把 `adviceDisclaimer` / `evidence.disclaimer` 写成固定句：「AI 建议，仅供参考，不替代人工决策。」
4. 把规则库 `thresholds` 里出现过的数字并入本轮 `collectNumbers` 白名单，避免模板里的 40、3、20 被 scrub 掉。
5. 空清单时第四段写「数据不足，暂无法给出针对性建议」，不出跟进卡。
6. `NO_DATA` / `UNSUPPORTED` 不要调用选择器出动作（或调用后仍保证空清单）。

`agentAsk` 成功且本轮 `toolCalls` 含 `get_action_playbook` 时：以工具返回的 `actions` 为白名单，过滤模型输出（见第 6 节）；过滤后一条都不剩，则回退到本服务的入选清单，而不是把自创动作展示出来。若模型没调这个工具但问的是「怎么办 / 建议」，Java 仍应补调一次 `ActionPlaybookService`（这不算一次 agent 工具调用，是规则补齐），以免开关打开却没有建议卡。

### 5.4 `NlResponse` 新增与扩展字段

在界面文档 5.5 与工具文档第 9 节之上追加，不要另起顶层名：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `actions[]` | 扩展 | 新增 `actionId` / `layer` / `layerLabel` / `categoryId` / `categoryName` / `triggerReason` / `watchMetric` / `expectedEffect` / `riskNote` / `title`；保留 `owner` / `priority` / `text`。`priority` 主值是 `P0` / `P1` / `P2`。 |
| `adviceDisclaimer` | String | 固定句：「AI 建议，仅供参考，不替代人工决策。」无动作时可空 |
| `evidence.actionFollowups` | List | 建议跟进小卡数据，由 Java 组装，不从模型句子里拆 |
| `evidence.disclaimer` | String | 可与 `adviceDisclaimer` 相同，供回显区展示 |
| `toolCalls` | 已有 | agent 路径可多一条 `get_action_playbook` |

跟进卡建议结构：

```json
{
  "actionId": "tolerance-cs-callback-24h",
  "layer": "immediate",
  "layerLabel": "立即处理",
  "title": "回访刺痛 / 泛红差评用户",
  "owner": "客服",
  "priority": "P0",
  "watchMetric": "使用耐受负向条数",
  "expectedEffect": "3 天内不再新增同类差评（已定稿，可在 YAML 中调整）",
  "triggerReason": "使用耐受负向 2 条，安全类触发即 P0"
}
```

`title` 用 YAML 中不超过 20 字的短标题。卡片上至少能看到：层、优先级、部门、盯的指标、预期效果。数字全部来自工具 / 规则库阈值。

同步扩展 `platform/ai/AnswerActionDto`，并在 `AiDemoService` 把 DTO 映射到 `AnswerAction` 时带上新字段。`AnalyzeResponse` 若也带 `actions`，映射逻辑共用，避免两条解释合同字段不一致。

兼容：旧的扁平 `actions` 仍然能解析。新窗口按 `layer` 分组；缺 `layer` 时按 priority 勉强归入立即（`P0` / `high`）或短期。`riskLevel` 仍然是 `high` / `medium` / `low`（结论徽章），不要和动作优先级混用同一套词却不转换。

---

## 6. eagle-ai 改动

改 `eagle-ai/agent.py`，`app.py` 的 `/v1/agent/ask` 仍只转发 `run_agent`。禁止 `import sqlite3` / 连 H2。工具调用上限仍读 `EAGLE_AI_AGENT_MAX_TOOL_CALLS`，默认 3，不要改默认值。

### 6.1 工具清单

`TOOLS` 追加第 7 个 function，`name` 为 `get_action_playbook`，`parameters` 与 5.2 的 Schema 一致。描述写明：需要给运营建议、下一步、怎么办时调用；可以只传 `sku` + `date`，不必先拼 tags。

`_metrics_of` / `_summary` 不要因为本工具是后一次调用就把单品指标覆盖丢了：指标仍以 `get_sku_status` / 排名第 1 名 / `get_overview` 为准；本工具的 `totalComments` / `badRate` / `psi` 若出现，可以并入 `facts_union` 供白名单使用，但不要改错「结论对象」。

### 6.2 提示词要点（可润色不可删意）

在现有 `SYSTEM_PROMPT` 上追加或改写如下意思，删掉「可用工具只有 6 个」「actions 写 1~3 条，owner 必须是品类运营 / 客服 / 质检，priority 只能 high / medium / low」：

- 可用工具现在是 **7** 个。需要给运营建议、下一步、怎么办时调用 `get_action_playbook`。可以只传 `sku` + `date`，不必先拼 tags。
- 最终 JSON 的 `actions` 必须带 `actionId` / `layer` / `owner` / `priority` / `text`。`actionId` 只能来自本轮工具返回的 `actions` 列表。
- 不得自创动作，不得改部门、优先级和层级，不得编造规则库里没有的预期数字。可以缩短或组合 `text`，但意思不能相反。
- 必须保留「AI 建议，仅供参考，不替代人工决策」。
- `tagDispersion=true` 时必须写不宜单一归因。
- 安全类原文（刺痛、泛红）按模拟主诉处理，不做医疗结论，不做功效承诺。
- 「品牌信任负向」不是假货，不得写成打假或下架。
- 部门名称只用工具返回值（品控 / 客服 / 运营 / 商品详情 / 仓配 / 市场）。优先级只用 `P0` / `P1` / `P2`。

闲聊拒答的 3 条引导文案保持工具调用文档 8.4 的原句，不要改措辞。

### 6.3 输出校验与失败回退

升级 `_filter_actions`：

1. 先收集本轮 `get_action_playbook` 返回的 `actionId` 集合，以及每条的 `layer` / `owner` / `priority` / `watchMetric` 等官方字段。
2. 模型输出的每条若缺 `actionId`、或 `actionId` 不在集合内，整条丢弃。
3. 部门、层级、优先级以工具结果为准（防止模型改成「质检」「high」或自创层名）。
4. `text` 仍走 `allowed_numbers` / `filter_sentences`；预期效果里的 40、3、20 必须已出现在工具 `data.thresholds` 或其它 facts 中。
5. 过滤后最多保留 5 条，且不得出现集合外的 id。模型少给可以，多给则截到工具清单的相对顺序。
6. 若本轮调过该工具但过滤后一条都不剩，返回 `UNAVAILABLE`，让 Java 回退到规则链路，由 `ActionPlaybookService` 直接采用入选清单。
7. 若本轮没调该工具：不要用模型自己编的动作；Java 会按 5.3 补齐。Python 侧可将模型自创动作清空，以免脏数据进 `AnswerActionDto`。

---

## 7. 前端：分层建议与「建议跟进」小卡

视觉跟上 `docs/美妆MVP-AI助手静态预览.html` 的色板（`--eagle-primary #1e6fff`、`--eagle-bad #ef4444`、`--eagle-mid #f59e0b`、边框 `#e6eaf2`），不要引入新 UI 库。预览未画跟进卡，实现以本节为准。

### 7.1 回答里的「建议动作」

改 `frontend/src/components/assistant/AssistantMessage.vue`。第四段按层渲染，例如：

```
建议动作
  立即处理（24 小时内）
    P0 · 客服 · 24 小时内回访刺痛或泛红差评用户……
    P0 · 品控 · 核查相关批次留样与配方说明……
  短期优化（1～2 周）
    P1 · 品控 · 评估瓶口 / 管体密封与内衬方案……
    P1 · 商品详情 · 详情页写清保湿适用边界……
  持续观察
    P1 · 运营 · 连续 3 天盯差评率、PSI……
  AI 建议，仅供参考，不替代人工决策。
```

实现要点：

- 按 `layer` 分为 `immediate` / `short_term` / `watch` 三组，组标题用 `layerLabel`，缺省时分别是「立即处理（24 小时内）」「短期优化（1～2 周）」「持续观察」。
- 没有某一层就整层不渲染。空清单时第四段写「数据不足，暂无法给出针对性建议」。
- 每条展示：`priority`（P0 / P1 / P2）、`owner`、`text`。有 `watchMetric` 或 `expectedEffect` 可用 12px 灰色辅行显示「盯：…；目标：…」，不要再复制一整段长文案。
- 段末固定展示 `adviceDisclaimer` 或 `evidence.disclaimer`，没有动作则不写这句。
- 旧记录没有 `layer`：`P0` / `high` 归立即，其余归短期。`priorityText` 要同时认识 P0 和 high，显示优先 P0 / P1 / P2。
- 口径脚注仍用已有 disclaimer，并加上「AI 建议，仅供参考」（不要重复堆两段完全相同的长声明；回显卡脚注用短句即可）。

### 7.2 数据回显「建议跟进」小卡

改 `frontend/src/components/assistant/AnswerEvidence.vue`：

- 在跳转按钮（`.echo-actions`）之前、可折叠「数据来源」附近新增一块。有 `evidence.actionFollowups` 才渲染，没有则整块不出现。
- 标题：「建议跟进」。卡片紧凑，一行一条或两列小卡，不要再把 `text` 全文复制一遍。
- 每张卡至少显示：`layerLabel`、`priority`、`owner`、`title`、`watchMetric`、`expectedEffect`。可用预览的 `.echo-card` 变体，P0 左边框用 `--eagle-bad`，P1 用 `--eagle-mid`，P2 用中性灰。
- 脚注固定为「AI 建议，仅供参考，不替代人工决策。」
- 不必为建议单独再画一张图。成功分析类回答只要组装出了 `actions`，都要附跟进卡；闲聊或无数据不附。

### 7.3 组件与字段对应

| 字段 | 用在哪 |
| --- | --- |
| `actions[].actionId / layer / layerLabel / owner / priority / text / watchMetric / expectedEffect` | `AssistantMessage.vue` 第四段分层列表 |
| `adviceDisclaimer` | 第四段末尾声明 |
| `evidence.actionFollowups[]` 及同上短字段 + `title` / `triggerReason` | `AnswerEvidence.vue` 建议跟进小卡 |
| `evidence.disclaimer` | 跟进卡脚注（可与 `adviceDisclaimer` 相同） |
| `toolCalls` 中的 `get_action_playbook` | 已有「数据来源」折叠，来源行由 Java 组装，不要暴露令牌和主机名 |
| `useAiAssistant.js` | 把 `actions` 上限改为 5，`toolCalls` 上限改为 7；原样保存 `adviceDisclaimer` 与 `evidence`（含 `actionFollowups`），回看才能还原 |

不要为工具接口写任何前端封装。不要把跟进卡做成可勾选任务。

---

## 8. 改动清单（文件 / 类 / 方法）

### 8.1 新增

| 文件 | 类 / 方法 | 职责 |
| --- | --- | --- |
| `backend/src/main/resources/ai/action-playbook.yml` | — | 完整规则库 |
| `backend/src/main/java/com/xiaomi/eagle/ai/ActionPlaybookLoader.java` | `load()` / 启动校验 | 读 YAML、对照维度快照、缓存 |
| `backend/src/main/java/com/xiaomi/eagle/ai/ActionPlaybook.java` | record / 静态类 | YAML 结构 |
| `backend/src/main/java/com/xiaomi/eagle/ai/ActionPlaybookService.java` | `select(PlaybookQuery)` | 统计、触发、排序、截断 |
| `backend/src/test/java/com/xiaomi/eagle/ai/ActionPlaybookLoaderTest.java` | 启动校验用例 | 缺文件、重复 actionId、快照对不上、正向标签 actionable |
| `backend/src/test/java/com/xiaomi/eagle/ai/ActionPlaybookServiceTest.java` | 选择器用例 | 见第 13 节 |

### 8.2 修改

| 文件 | 改动 |
| --- | --- |
| `AiToolService.java` | `TOOL_NAMES`、`invoke`、新增 `getActionPlaybook` |
| `controller/AiToolController.java` | Swagger 工具名补上第 7 个 |
| `AiDemoModels.java` | 扩展 `AnswerAction`、`EvidenceBlock`、`NlResponse.adviceDisclaimer`；可新增 `ActionFollowup` 静态类 |
| `platform/ai/AnswerActionDto.java` | 同步扩展字段 |
| `AiDemoService.java` | `normalizePriority` 保留 P0/P1/P2；`ruleAsk` / `agentAsk` 用选择器覆盖动作并填充跟进卡；数字白名单并入阈值 |
| `AiEvidenceAssembler.java` | `build` 增加 followups / disclaimer；空块判断把跟进卡算进去。也可由 `AiDemoService` 在 `build` 之后 `setActionFollowups`，但不要丢 |
| `src/main/resources/application.yml` | 只追加 `eagle.ai.playbook` |
| `eagle-ai/agent.py` | `TOOLS`、`SYSTEM_PROMPT`、`_filter_actions`、facts 合并 |
| `frontend/src/components/assistant/AssistantMessage.vue` | 分层渲染第四段 + 声明 |
| `frontend/src/components/assistant/AnswerEvidence.vue` | 「建议跟进」小卡 |
| `frontend/src/composables/useAiAssistant.js` | actions 5 条、toolCalls 7 条、持久化新字段 |

拦截器、`AiToolWebConfig`、`AiQueryParser`、简报接口、`POST /api/ai/qa/ask`、`/v1/analyze` 合同本身不要改（分析接口仍可返回旧动作，但 `nlAsk` 组装时以规则库为准）。

---

## 9. 示例：演示护肤精华A，2026-11-12

以下数字全部来自 `01-results.jsonl` 的统计，不是示例占位。商品官方名「演示护肤精华A」（`beauty-demo-0-a`）。与 2026-11-11 对比环比为 0，不要编造上涨。

### 9.1 当日指标与触发过程

| 项 | 值 |
| --- | --- |
| 评论 / 好评 / 中评 / 差评 | 30 / 9 / 3 / 18 |
| 差评率 | 18 / 30 = **60%** |
| PSI | (9 − 18) / (9 + 18) × 100 ≈ **-33.33**（不含中评） |
| 预置预警口径 | 差评率 40%、最小样本 20；当日已达预警线 |
| 差评点是否分散 | 9 个负向标签，最大单标签 2 条；`max(3, 18/5)=3`，2 ≤ 3 且标签数 ≥ 4，**`tagDispersion=true`** |

18 条差评的标签分布（各 2 条，各占差评 11.11%）：使用耐受、美妆包装、保湿体验、物流运输、售后服务、肤感质地、气味体验、价格体验、品牌信任，全部为负向。当日没有遮瑕、持妆、色号、唇妆类标签。

触发过程：

1. 安全类：使用耐受负向 2 条 ≥ 1 → `tolerance-safety` 触发，P0。
2. 占比门槛：各大类都是 11.11%，低于 20%；条数都是 2，低于 3 → 其它大类单靠第 2 条都不会触发。
3. 商品级补入：样本 30 ≥ 20，差评率 60% ≥ 40% → 将其余 `count>0` 的大类按权重补入：包装（90）→ 功效（80）→ 物流（70）→ …
4. 展开并截断后，入选如下 5 个 `actionId`（单元测试必须断言顺序与 id 完全一致）：

| 次序 | actionId | 层 | 部门 | 优先级 | 触发依据 |
| --- | --- | --- | --- | --- | --- |
| 1 | `tolerance-cs-callback-24h` | 立即 | 客服 | P0 | 使用耐受负向 2 条，安全类触发即 P0 |
| 2 | `tolerance-qc-batch-24h` | 立即 | 品控 | P0 | 同上 |
| 3 | `packaging-seal-improve-2w` | 短期 | 品控 | P1 | 差评率 60% 已达预警线，按权重补入「包装与密封」（当日 2 条，渗漏） |
| 4 | `efficacy-detail-rewrite-2w` | 短期 | 商品详情 | P1 | 同样因商品级补入；当日保湿体验负向 2 条 |
| 5 | `sku-watch-badrate-3d` | 观察 | 运营 | P1 | 差评率 60%、PSI -33.33，且差评点分散，盯总体指标 3 天，目标回落到 40% 以下 |

`omitted` 前几项应包括：`packaging-return-24h`、`packaging-wh-check-24h`、`efficacy-cs-expectation-24h`（立即处理名额已被两条安全类 P0 占满）。模型不要把它们写进回答。

### 9.2 工具请求 / 响应

```bash
curl -sS -X POST http://127.0.0.1:8080/api/ai/tools/get_action_playbook \
  -H 'Content-Type: application/json' \
  -H "X-Eagle-Internal-Token: $EAGLE_AI_INTERNAL_TOKEN" \
  -d '{"sku":"精华A","date":"2026-11-12"}'
```

请求 JSON：

```json
{ "sku": "精华A", "date": "2026-11-12" }
```

成功时 `ApiResponse.code === 0`，`data` 如下（`categoryStats` 可含全部 9 个大类，这里只展开与入选相关的项；实施时字段都要在）：

```json
{
  "windowStart": "2026-11-12",
  "windowEnd": "2026-11-12",
  "sku": "演示护肤精华A",
  "category": "护肤精华",
  "totalComments": 30,
  "goodCount": 9,
  "midCount": 3,
  "badCount": 18,
  "badRate": 60.0,
  "psi": -33.33,
  "sampleOk": true,
  "tagDispersion": true,
  "alertOpen": true,
  "alertRule": "演示护肤精华A 完整日差评率达到 40% 且样本不少于 20",
  "disclaimer": "AI 建议，仅供参考，不替代人工决策。数据为模拟数据，不代表真实消费者调查或安全 / 功效结论。",
  "thresholds": {
    "safetyMinCount": 1,
    "categorySharePct": 20,
    "categoryMinCount": 3,
    "skuBadRatePct": 40,
    "skuMinSample": 20,
    "targetBadRatePct": 40
  },
  "selectionRule": "每层最多 2 条，合计最多 5 条；安全类优先；占比并列时按大类权重",
  "categoryStats": [
    {
      "categoryId": "tolerance-safety",
      "categoryName": "使用安全与耐受",
      "count": 2,
      "shareOfNegatives": 11.11,
      "safety": true,
      "triggered": true,
      "triggerReasons": ["安全类：使用耐受负向出现 2 条，触发即 P0"],
      "tags": [
        {
          "tagId": "beauty-demo-tag-tolerance-negative",
          "tagName": "使用耐受负向",
          "count": 2,
          "shareOfNegatives": 11.11
        }
      ]
    },
    {
      "categoryId": "packaging-seal",
      "categoryName": "包装与密封",
      "count": 2,
      "shareOfNegatives": 11.11,
      "safety": false,
      "triggered": true,
      "triggerReasons": ["商品级补入：差评率 60% 已达预警线 40%，按权重补入"]
    },
    {
      "categoryId": "efficacy-gap",
      "categoryName": "功效不达预期",
      "count": 2,
      "shareOfNegatives": 11.11,
      "safety": false,
      "triggered": true,
      "triggerReasons": ["商品级补入：差评率 60% 已达预警线 40%，按权重补入"]
    }
  ],
  "actions": [
    {
      "actionId": "tolerance-cs-callback-24h",
      "layer": "immediate",
      "layerLabel": "立即处理",
      "owner": "客服",
      "priority": "P0",
      "title": "回访刺痛 / 泛红差评用户",
      "text": "24小时内回访「刺痛 / 泛红 / 已停用」差评用户，记录购买渠道、可提供的批次或生产日期、使用方法，优先办理退换，并告知停止使用。",
      "categoryId": "tolerance-safety",
      "categoryName": "使用安全与耐受",
      "triggerReason": "安全类：使用耐受负向 2 条，触发即 P0",
      "watchMetric": "使用耐受负向条数",
      "expectedEffect": "3天内不再新增同类差评（已定稿，可在 YAML 中调整）",
      "riskNote": "这是模拟评论中的主诉，回访时不要做医疗诊断，不要承诺「安全无刺激」。"
    },
    {
      "actionId": "tolerance-qc-batch-24h",
      "layer": "immediate",
      "layerLabel": "立即处理",
      "owner": "品控",
      "priority": "P0",
      "title": "核查批次留样与配方",
      "categoryId": "tolerance-safety",
      "triggerReason": "安全类：使用耐受负向 2 条，触发即 P0"
    },
    {
      "actionId": "packaging-seal-improve-2w",
      "layer": "short_term",
      "layerLabel": "短期优化",
      "owner": "品控",
      "priority": "P1",
      "title": "评估瓶口密封与内衬",
      "categoryId": "packaging-seal",
      "triggerReason": "差评率 60% 已达预警线，按权重补入「包装与密封」（当日 2 条）"
    },
    {
      "actionId": "efficacy-detail-rewrite-2w",
      "layer": "short_term",
      "layerLabel": "短期优化",
      "owner": "商品详情",
      "priority": "P1",
      "title": "详情页写清功效边界",
      "categoryId": "efficacy-gap",
      "triggerReason": "差评率 60% 已达预警线，按权重补入「功效不达预期」（当日保湿体验负向 2 条）"
    },
    {
      "actionId": "sku-watch-badrate-3d",
      "layer": "watch",
      "layerLabel": "持续观察",
      "owner": "运营",
      "priority": "P1",
      "title": "连续 3 天盯差评率、PSI",
      "categoryId": "sku-level",
      "triggerReason": "差评率 60%、PSI -33.33，且差评点分散，盯总体指标 3 天，目标回落到 40% 以下"
    }
  ],
  "omitted": [
    { "actionId": "packaging-return-24h", "reason": "立即处理名额已满（已被安全类 P0 占用）" },
    { "actionId": "packaging-wh-check-24h", "reason": "立即处理名额已满（已被安全类 P0 占用）" },
    { "actionId": "efficacy-cs-expectation-24h", "reason": "立即处理名额已满（已被安全类 P0 占用）" }
  ]
}
```

第 2～5 条动作的 `text` / `watchMetric` / `expectedEffect` / `riskNote` 按 YAML 原文补全，上表为了缩短示例可以省略，接口里必须带齐。`categoryStats` 里未入选但 `count>0` 的大类（物流、售后、肤感、气味、价格、品牌）也要返回，`triggered` 为 true（因商品级补入），只是动作未挤进 5 条名额。

### 9.3 `POST /api/ai/nl/ask` 响应要点

```bash
curl -sS -X POST http://127.0.0.1:8080/api/ai/nl/ask \
  -H 'Content-Type: application/json' \
  -d '{"text":"精华A今天怎么样，该怎么处理？","date":"2026-11-12"}'
```

`code=0`，`status=OK`。无论 `provider` 是 `rule` 还是 `agent`，`actions` 的 5 个 `actionId`、层、部门、优先级都必须与 9.1 一致。结论 / 依据数字必须能对上 30、18、9、3、60、-33.33。原因里必须出现使用耐受（刺痛、泛红）并写明差评点分散。`adviceDisclaimer` 为固定句。`evidence.actionFollowups` 5 张小卡对应上表 `title`。跳转商品名必须是「演示护肤精华A」，日期 2026-11-12。agent 路径的 `toolCalls` 应能看到 `get_action_playbook`（或规则补齐时来源行写选择器，不要假装调了工具）。

目标文案见规则库第 9.3 节。措辞可略作润色，但层级、部门、`actionId` 必须一致。文案不出现「作为 AI / DeepSeek」，不写成真实消费者调查，不对刺痛泛红做医疗结论。

---

## 10. 分阶段实施

必须按阶段交付。代码带中文注释。**每写完一个受影响的 HTTP 接口，立刻用 curl 测一遍**，并在提交说明里记录请求、精华A 当日 30 / 18 / 60 / -33.33、入选的 5 个 `actionId`、是否回退。

### P0 — 规则链路就能用（先做，不依赖 agent 开关）

1. 按第 12 节备份。没有备份不要开工。
2. 落地完整 `action-playbook.yml`、`ActionPlaybookLoader` 与启动校验。
3. 实现 `ActionPlaybookService` 与单元测试，断言第 9.1 节的 5 个 id 及顺序。
4. 改 `normalizePriority`；规则回退的 `actions` 改为分层；`evidence.actionFollowups` 小卡；`adviceDisclaimer`。
5. 前端第四段分层渲染、跟进卡、历史上限 5 条。
6. 关掉 `EAGLE_AI_AGENT_ENABLED` 或停掉模型，问「精华A今天怎么样，该怎么处理？」，`date=2026-11-12`，必须打出同一组 5 条建议和跟进卡。

P0 结束时，即使 agent 关闭，「怎么办」类问题也能给出规则库建议。

### P1 — 第 7 个工具与模型校验

1. `POST /api/ai/tools/get_action_playbook` 接通，鉴权与非法参数按现有工具同一套。
2. `agent.py` 登记第 7 个工具，改提示词与 `_filter_actions`。
3. 模型返回不存在的 `actionId` 或自创「全渠道下架并赔偿」时该条被丢弃；若全部非法，回退到 Java 清单。
4. 一次真实（或 mock 模型 + 真实 Java 取数）的 `/api/ai/nl/ask` 验收。补 `test_agent.py` 的 actionId 过滤用例。

### P2 — 未确认不要做

热更新 YAML、建议工单、把跟进卡写成可勾选任务、增加真伪标签、自动下架、把工具上限改成 4、流式输出、登录、把规则库入库。

---

## 11. 单元测试用例

`mvn -Dtest=ActionPlaybookLoaderTest,ActionPlaybookServiceTest,AiToolServiceTest,AiDemoServiceTest test`。旧的排名、数字校验、简报用例必须继续通过。

`ActionPlaybookServiceTest` 至少覆盖：

| 用例 | 输入要点 | 断言 |
| --- | --- | --- |
| 触发（达标占比 / 条数） | 构造某大类条数 ≥ 3 或占比 ≥ 20%，差评率未过 40% | 该大类动作进入候选；安全类未出现则立即层没有耐受 P0 |
| 安全 P0 | 使用耐受负向 ≥ 1 | 立即层先出现 `tolerance-cs-callback-24h` 与 `tolerance-qc-batch-24h`，priority 均为 P0；把耐受条数改为 0 后，立即层不再出现这两条 |
| 分层限额 | 多个大类同时候选，可展开远多于 5 条 | 每层 ≤ 2，合计 ≤ 5，顺序稳定；立即名额被 P0 占满时包装退换进入 `omitted`，不自动改层 |
| 标签分散补入 | 精华A 当日形态：9 个负向标签各 2 条，差评率 60%，样本 30 | `tagDispersion=true`；除安全类外靠商品级补入；入选 id 顺序与 9.1 完全一致 |
| 无差评无动作 | `badCount=0` 或负向标签全空且差评率未达线 | `actions` 为空，不出现跟进卡数据；有差评无标签但差评率达线时只出 `sku-watch-badrate-3d` |
| 非法参数 | 越界日期、不存在的 sku、非法品类 | 抛出已有业务异常 / 400，不编造该日期或商品的建议 |

`ActionPlaybookLoaderTest`：完整 YAML 加载成功（74 个映射、32 个唯一 id）；缺文件；重复 `actionId`；映射键不在维度快照；正向标签被标成 `actionable=true`；部门名不在名单内。这些情况在 `strict=true` 下应失败。

eagle-ai：`python3 -m unittest discover -s tests -v`。补一条：模型输出 `actionId=invent-recall-all` 或不在返回集内的 id，过滤后为空并走 `UNAVAILABLE`；合法 id 保留，且 owner / priority 被改回工具结果。

---

## 12. 改前备份要求

开始改代码之前，在仓库根目录执行（不要提交备份目录）：

```bash
mkdir -p "采集页面修改前备份/ai-playbook-$(date +%Y%m%d-%H%M%S)"
# 至少备份：
# backend/src/main/java/com/xiaomi/eagle/ai/AiDemoModels.java
# backend/src/main/java/com/xiaomi/eagle/ai/AiDemoService.java
# backend/src/main/java/com/xiaomi/eagle/ai/AiEvidenceAssembler.java
# backend/src/main/java/com/xiaomi/eagle/ai/AiToolService.java
# backend/src/main/java/com/xiaomi/eagle/controller/AiToolController.java
# backend/src/main/java/com/xiaomi/eagle/platform/ai/AnswerActionDto.java
# backend/src/main/java/com/xiaomi/eagle/platform/ai/AgentAskResponse.java
# backend/src/main/resources/application.yml
# eagle-ai/agent.py
# eagle-ai/app.py
# eagle-ai/tests/test_agent.py
# frontend/src/composables/useAiAssistant.js
# frontend/src/components/assistant/AssistantMessage.vue
# frontend/src/components/assistant/AnswerEvidence.vue
```

也可用 `cp` 把上述路径拷进备份目录。提交说明里写备份路径。没有备份不要开工。新建的 `backend/src/main/resources/ai/` 是本轮新增，备份时可在说明里写「原仓库无此目录」。

---

## 13. 验收清单

环境：前端（常见 `http://localhost:5178` 或 `5173`）、Java 8080、eagle-ai 8100。验收时写死 `date=2026-11-12`。数字对不上先查日期和进程，不要改口径凑数。每条写成「通过 / 失败 + 证据」。

- 规则库文件在 `backend/src/main/resources/ai/action-playbook.yml`，不入库；74 个标签都能映射；正向 / 提及 / 体系节点 `actionable=false`；启动校验能拦住坏文件。
- 问「精华A今天怎么样，该怎么处理？」，`date=2026-11-12`：指标为 30、18、9、3、60%、-33.33；原因里出现使用耐受（刺痛、泛红）并写明差评点分散；建议动作为第 9.1 节 5 个 `actionId`，分层、部门、优先级一致；回显有「建议跟进」小卡；有「AI 建议，仅供参考」。
- **模型关闭或 `EAGLE_AI_AGENT_ENABLED=false` 时，规则链路仍打出同样 5 条建议**，不能 500。
- **模型自创 `actionId`（例如「全渠道下架并赔偿」）被拒**：该条丢弃；若全部非法，回退到 Java 清单，而不是把自创动作展示出来。
- 单元测试用当日 9 标签各 2 条的输入，断言入选 id 顺序与 9.1 一致；把使用耐受条数改为 0 后，立即层不再出现两条耐受 P0。
- 闲聊仍是 `UNSUPPORTED` + 原 3 条引导，不出建议跟进卡。
- 正向提问（例如「精华A好评在夸什么」）不触发负向动作。
- 口红 / 粉底的建议会用到色号、持妆、遮瑕等对应动作，不会在当日没有保湿标签时出现精华才有的「保湿」触发依据。
- 前端仍只调 `/api/ai/nl/ask`；`/api/ai/tools/get_action_playbook` 无令牌或非本机应拒绝（403 / 503）。浏览器网络面板在正常提问时不应出现 `/api/ai/tools/`。
- 数字校验：回答里的 30、18、60、-33.33、11.11、40、2 都必须在工具或 facts 中出现过。
- 文案不出现「作为 AI / DeepSeek」、不写成真实消费者调查、不对刺痛泛红做医疗结论、不把品牌信任写成假货。
- **不影响简报和已有问答**：`POST /api/ai/reports/generate`、`POST /api/ai/qa/ask`、首页 `AiBriefCard`、已有「精华A今天怎么样」的指标卡 / 迷你图 / 跳转回归通过；只是建议段从空泛模板升级为规则库清单。
- 每个新接口都有就地 curl / 单测记录；代码带中文注释。

建议的 curl 见 9.2 / 9.3。工具调用务必从 127.0.0.1 带内部令牌，不要把真实令牌贴进仓库。

---

## 14. 风险

| 风险 | 为什么会发生 | 对策 |
| --- | --- | --- |
| 演示日标签分散，除安全类外达不到 20% / 3 条 | 精华A 11-12 是 9×2 | 必须实现商品级补入；单测钉死 5 个 id |
| `normalizePriority` 把 P0 变成 medium | 现有方法只认 high/medium/low | 本轮先改该方法，再接入规则库 |
| 用数据库 `tagId`（Long）去对 YAML 的 taxonomy id | `dim_tag` 没有保存快照字符串 id | 只按 tagName / 入参里的 taxonomy id 映射；启动校验对照快照 |
| 前端 `slice(0, 3)` 丢掉第 4、5 条 | 旧合同是 1～3 条扁平动作 | 历史上限改为 5；验收时看回看记录不是只有 3 条 |
| 模型自创动作或改部门 | 提示词弱于规则 | `actionId` 白名单；部门 / 层级 / 优先级以工具为准；全非法则回退 Java 清单 |
| 工具上限 3 次不够「先查原因再查建议」 | 多调一次就会超 | 本工具可独立统计；上限维持 3，不在本轮改成 4 |
| 规则库 YAML 损坏导致整个后端起不来 | 默认 strict=true | 演示机器保证 YAML 合法；确需先看看板再设 `strict=false`，此时禁止模型自由发挥 |
| `/v1/analyze` 仍返回「品类运营 / 质检」 | 旧提示词还在 | `nlAsk` 组装时用规则库整表替换，不要混排 |
| 品牌信任被做成打假 | 口头习惯把「信任」理解成真伪 | YAML 已标注非安全类；提示词写明禁止；验收禁止假货文案 |
| 建议被当成下架命令 | 安全类含「评估是否暂停出货」 | 文案与 `riskNote` 写明由人工决策；不要做自动下架 |
| 多 1 次工具调用，稍慢、token 增加 | 第 7 个工具 | 总超时与回退策略沿用工具调用文档；P0 不依赖这次调用也能出建议 |
| 历史里已有旧扁平动作 | v2 已落盘 | 缺 layer 时按优先级归层，不要把旧记录渲染成空白 |

---

## 15. 给实现者的自检清单

- [ ] 已按第 12 节备份，提交说明写了备份路径
- [ ] 实施时同时打开了《规则库初版》，没有自创 actionId 或部门名
- [ ] `action-playbook.yml` 完整落地，74 个标签、32 个唯一动作，不入库
- [ ] 启动校验对照的是维度快照字符串 id；运行时按 tagName 映射
- [ ] `normalizePriority` 已保留 P0 / P1 / P2
- [ ] 规则回退与第 7 个工具走同一个 `ActionPlaybookService`
- [ ] 工具只读，鉴权仍是本机回环 + 内部令牌，`get_alerts` / 选择器都不 scan
- [ ] `EAGLE_AI_AGENT_MAX_TOOL_CALLS` 默认仍为 3
- [ ] 前端只调 `/api/ai/nl/ask`；第四段分层；跟进卡有「AI 建议，仅供参考」；历史能保存 5 条动作
- [ ] 精华A 2026-11-12 入选 5 个 id 与第 9.1 节一致
- [ ] 模型关闭仍出同样 5 条；模型自创 actionId 被拒并回退 Java 清单
- [ ] 简报与已有问答回归通过
- [ ] 每个新接口都有就地 curl / 单测记录
- [ ] 代码带中文注释
- [ ] 未做流式、登录、入库、工单派发、热更新、自动下架

完成本文后，全站助手的入口不变，但「建议动作」从空泛的一两句升级为规则库约束下的分层运营建议；数字仍只来自 Java 统计，模型只负责挑选与解释。

