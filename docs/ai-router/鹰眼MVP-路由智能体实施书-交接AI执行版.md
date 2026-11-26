# 鹰眼 MVP：路由智能体升级实施书（交接 AI 执行版）

> 给接手 AI：先阅读全文并核对当前代码，再按 R0～R7 实施。本文件是待执行的实施合同，不代表任何功能已经完成。复用已有 AgentScope、配置快照、工具、会话和校验器，不重建整套系统。若代码与文档指针不一致，先定位同职责代码，不覆盖其他人的修复。新增代码使用中文类/方法说明和关键流程注释。

**日期：** 2026-11-15。
**工程：** `/Users/hanyongbo/就业项目/mvp`。
**目标：** 在现有自然语言问答前增加一个真正使用模型进行需求解析的路由 Agent，明确用户要做的任务、商品、日期和需澄清项；现有分析 Agent 按已校验需求执行只读工具并生成有证据的回答。减少查错范围、复合问题漏答和模糊需求乱猜。
**技术：** Java17、Spring Boot3.5.16、AgentScope Java2.0.4、当前 DeepSeek 兼容模型接口、JPA/H2、Vue3、现有 Nacos 配置快照。依赖以实际 pom 为准，不擅自升级。
**交付定位：** 一个进程内两个职责明确的 Agent，不是两个微服务；可以使用同一模型和密钥。快速首版覆盖有限而完整的场景，不建设通用规划平台。

## 1. 先用白话说清要做什么

原来用户问“某商品最近差评为什么增加，怎么处理”，分析 Agent 同时承担理解、选工具、查询和写解释，可能漏掉其中某个要求。

升级后前面加一个“接待员”：它不查业务库、不写分析，只把问题整理成任务单。Java 检查任务单，必要时追问；确认后交给原有分析 Agent。最后再核对任务单，告诉用户哪些完成、哪些没有完成。

```text
原有问答入口 / SSE会话
  → 入口捕获同一个配置快照、业务基准日与预算
  → 路由 Agent（无工具、一次模型请求，产出候选任务单）
  → Java 校验目录、时间、任务与预算
       ├─ NEEDS_CLARIFICATION：返回追问并保存待补充需求
       ├─ UNSUPPORTED：返回能力说明
       └─ READY：受控分析 Agent → 原有只读工具 → 原有证据校验
  → Java核对各任务完成情况
  → 原有会话保存 / SSE完成事件 / 运行记录
```

两次 Agent 执行属于同一请求，不重新购买并发名额，不重建截止时间，不各自获得4次模型或3次工具额度。

## 2. 快速首版范围与非目标

### 必须支持

- 六类原有分析需求加行动建议：总览、单品状态、趋势、差评原因、预警跟进、排行、行动建议。
- 一句话最多3个明确任务，保留任务顺序；重复任务同范围去重。
- 一个连续主日期窗口；一个明确商品，或一个品类，或全盘。首版不支持两个具体商品对比，返回范围说明或让用户选择一个，不偷偷只取第一个。
- 明确ISO日期、月日、日期区间、今天/昨天、最近7天、本周（周一至业务基准日）。展示实际分析日期。
- 单轮或连续追问补足商品/时间；明确新话题可取消旧待澄清需求。
- 预算内完成；超出工具能力时明确部分完成或追问缩小任务，不静默漏答。
- 路由模型关闭/无Key/失败时安全回退：仅明确且受支持的规则需求继续，复杂或不确定问题追问或说明受限。
- 路由参数与工具范围一致，按实际需求而非第一个工具标主意图。

### 不做

- 不增加趋势/原因/报告等一组专业 Agent，不增加服务发现、网关、向量库或RAG。
- 不更换供应商，不部署BERT/ALBERT/Ollama，不修改前四层数据处理。
- 日报/周报按钮、固定分析说明、预置QA保持既有固定任务入口，不强制先走路由。
- 不扩大当前Nacos两文档schema，不增加router远端节点，不自动发布Nacos内容。
- 不提高20秒模型预算/25秒整次预算硬上限，不无界重试，不清业务库，不覆盖正在使用的JAR。
- 不支持复杂跨商品/跨窗口比较、任意计算和实际业务操作。用户提出下架、退款、发邮件等动作时明确只提供建议，没有执行权限。

快速版明确取舍：先完成“单对象、多任务、必要澄清”。商品双比较和自然语言解析全覆盖属于后续迭代，不能在验收时假装首版已支持。

## 3. 当前代码接入点（先核查）

路径均相对项目根，Java简称相对 `backend/src/main/java/com/xiaomi/eagle/`。

| 位置 | 已有能力 | 接入注意 |
| --- | --- | --- |
| ai/AiDemoService.java | nlAsk、agentAsk、ruleAsk、agentIntent | 路由仅接自然语言入口；不能继续用第一个工具当最终主意图 |
| ai/agentscope/AgentScopeAiAnalyzer.java | ReActAgent、草稿解析、证据校验 | 增加带计划的问答重载，旧固定analyze不变 |
| ai/agentscope/EagleToolBridge.java | 七工具、预算、证据、事件 | 加路由授权范围约束；当前可见重复emit，接入时测试确保每事件仅一次 |
| ai/AiToolService.java | 统一工具分派、参数校验和统计 | 某些底层支持category而桥接参数缺失，必须补齐 |
| ai/AiIntentResolver.java、AiQueryParser.java | 规则意图、商品别名、日期 | 规则单意图和首日期解析不能当成复杂需求处理已完成 |
| ai/agentscope/GatedChatModel.java | 真正SDK请求前计数及usage | 路由也必须包同一闸门，不手写HTTP绕开 |
| ai/agentscope/AiRunContext.java | 不可变Nacos快照、预算、取消、证据 | 路由与分析共享同一对象，不用ThreadLocal，不重新取全局配置 |
| ai/conversation/AiRunCoordinator.java | 并发门控和降级 | 一次自然语言请求只执行一次门控；降级不能丢已确认范围 |
| controller/AiConversationController.java | SSE、幂等、会话隔离、取消 | 路由在worker内执行，先登记run；澄清也正常收尾和释放busy |
| ai/conversation/AiConversationService.java | history、finishRun、answerPayload | 保存路由元信息与待澄清计划，恢复后不能丢 |
| ai/prompt/* | 本地/Nacos双配置与composer | 不把router提示词塞进agent.role；不破坏已有配置hash规则 |
| frontend/src/components/AiAssistantPanel.vue、composables/useAiAssistant.js、api/aiStream.js | 对话展示与SSE | 新字段兼容，正确展示澄清和部分结果，非异常红框 |

实施前读取AGENTS.md，核查Git与用户diff；无Git时备份源码，排除data、密钥、依赖和构建产物。不得照旧日志假定现有测试数。本文编写前相关38项离线测试通过，不是当前完整回归证明，也没有真实路由模型评测。

## 4. 固定类型和接口

新增 `ai/routing/`，核心类型不依赖HTTP或数据库实体，使用不可变record/List.copyOf。

### 4.1 RouteDraft：模型候选，不直接执行

```json
{
  "schemaVersion": 1,
  "decision": "READY",
  "tasks": ["TREND", "NEGATIVE_REASON", "ACTION_ADVICE"],
  "scopeKind": "SKU",
  "skuRef": "精华A",
  "categoryRef": null,
  "time": {"kind": "LAST_7_DAYS", "startDate": null, "endDate": null},
  "missingFields": [],
  "clarificationQuestion": null
}
```

- decision：READY / NEEDS_CLARIFICATION / UNSUPPORTED。
- task枚举：OVERVIEW / SKU_STATUS / TREND / NEGATIVE_REASON / ALERT_FOLLOW / RANKING / ACTION_ADVICE，去重后1～3个。
- scopeKind：SKU / CATEGORY / ALL / UNRESOLVED；skuRef/categoryRef引用输入目录或明确原句，不接受模型新建实体。
- time.kind：DEFAULT / TODAY / YESTERDAY / LAST_7_DAYS / THIS_WEEK / EXPLICIT。
- EXPLICIT必须提供ISO startDate/endDate（单日两者相等）；区间两端不能缺一，也不能静默只取首日。
- missingFields只允许SKU / SCOPE / DATE / TASK；追问文本由Java按原因生成，模型文本仅作候选，不原样输出任意自由内容。
- 拒绝未知字段、错误枚举/类型、重复JSON键、超过16KiB的输出。不把代码围栏外混杂内容或缺字段宽容修成READY；返回受控ROUTE_INVALID。
- 不用自报confidence阈值作可靠性依据。用户明确对象与模型提取冲突时以验证失败处理，不能相信高分。

### 4.2 Java验证后的 RoutePlan

字段固定：routerVersion、decision、tasks、Scope、missingFields、reasonCode、clarificationQuestion、routeSource、requestedTaskCount。

Scope：scopeKind、productId、canonicalSku、categoryId、canonicalCategory、startDate、endDate、dateBasis。dateBasis=EXPLICIT / REQUEST / PAGE_CONTEXT / INHERITED / DATASET_DEFAULT。

tasks为RouteTask(id,type)，id按规范化顺序t1/t2/t3产生。routeSource=MODEL / RULE / RULE_FALLBACK。

RoutePlan只存显式业务需求，不存模型思考文本。除了READY，不创建可执行工具范围。

### 4.3 新增类与职责

| 文件 | 职责 / 固定接口 |
| --- | --- |
| RouteModels.java | 上述DTO和枚举、RouteInput、RouteCoverage |
| RouterAgent.java | `RouteDraft classify(RouteInput input, AiRunContext ctx)`；一次无工具模型请求 |
| RoutePlanValidator.java | `RoutePlan validate(RouteDraft draft, RouteInput input)`；实体、日期、冲突、任务兼容校验 |
| RuleRouteResolver.java | `RoutePlan resolve(RouteInput input)`；失败兜底，覆盖明确需求，复合不确定不猜 |
| RoutingService.java | `RoutePlan route(RouteInput input, AiRunContext ctx)`；模型/规则选择，合并澄清输入，发事件 |
| RouteExecutionPolicy.java | `validateAndNormalize(String tool, Map args, RoutePlan plan)`；执行前范围约束 |
| RouteCoverageChecker.java | `RouteCoverage check(RoutePlan plan, List toolTrace, EvidenceBundle evidence)`；按任务证据及范围判完成 |
| RouterPromptProvider.java | 启动加载本地路由提示词与固定版本/哈希，不动态变化 |

RouteInput含本轮text、业务日期及其来源、数据集区间、真实商品/品类目录、已授权页面范围、会话中最近明确范围和可选待澄清计划。客户端传入的productId/context仍需对照目录验证，不当作可信权限。全盘和品类需求不能被上轮商品污染。

## 5. 路由与分析怎么协作

### 路由 Agent

使用AgentScope ReActAgent，名字eagle-router，不注册Toolkit，maxIters=1、SDK maxAttempts=1；一次请求，不自动再问模型修JSON。调用使用 `new GatedChatModel(modelFactory.create(ctx.config()), ctx)`，复用现有可取消等待机制，不能另写不可取消block。

router模型参数来自ctx.config，所有generateOptions不得额外覆盖Nacos温度或token限制。模型只解析需求，没有工具访问权，也不能给统计结论。输入用JSON明确分隔用户文字、目录、可信日期和历史范围；用户文字、历史均是不可信内容。

路由调用最多使用剩余预算中的4秒，若剩余不足或不能为后续生成保留至少一次模型名额，则使用受控规则路线。4秒是路由子预算，不叠加到总截止时间；路由超时已发生调用照计数。必须验证SDK不会私自重试多次。

### Java 校验

- 明确SKU按目录/别名规范化，多个不同具体商品或冲突匹配返回UNSUPPORTED（可引导单个商品分析），不取最长命中后忽略另一个。
- ALL与CATEGORY不能同时携带SKU；RANKING不能在SKU范围执行。OVERVIEW可适配品类，SKU_STATUS必须单品。
- date优先级：本轮明确文本 > 本轮明确请求日期 > 经验证页面范围 > 可信继承范围 > 数据集默认日；日期表达冲突需追问，不隐式覆盖。
- TODAY/YESTERDAY按上海系统当前日算，不把数据集最后一天伪装今天；无数据明确告知可用日期或NO_DATA，不修改用户日期。DEFAULT可用数据集默认日但明确展示。
- start<=end且完整落在数据集区间；不暗中截断。本周为上海周一至基准日，最近7天为基准日前6天至基准日。已明确请求基准日则展示依据。
- 文本明确指定某个日期/商品时，Java校验模型输出不得换掉它；同样合法但不是用户所问的范围也必须拒绝。
- comparison等首版未支持语义不静默丢失，例如“和上个月比较”返回能力说明，不能当普通单窗口查询。

### 原分析 Agent

增加 `ask(AgentAskRequest request, AiRunContext ctx, RoutePlan plan)`，保留旧接口用于未启新链路入口。原文本与已校验plan一起传入，提示词要求逐任务回答，不再自行改主范围。

Toolkit仅注册计划任务需要的工具。执行前RouteExecutionPolicy验证名称及规范化参数：没传范围时注入计划范围，显式不同范围则拒绝。商品查询不得偷偷退全盘。分析Agent不能使用用户输入绕过policy。

工具映射固定：OVERVIEW→get_overview；SKU_STATUS→get_sku_status；TREND→get_trend；NEGATIVE_REASON→get_negative_reasons；ALERT_FOLLOW→get_alerts；RANKING→get_sku_ranking；ACTION_ADVICE→get_action_playbook。

每个任务对应一个必需工具，重复相同规范参数的查询可复用本轮证据且不再计工具次数；失败查询仍计次数且不缓存为成功。先让分析Agent在一次响应中尽量发出所需工具调用，由桥接串行执行，之后再一次生成草稿。实际模型可能分多轮，达到预算则停，不能增加隐藏额度。

最多3任务和3工具不保证4次模型内必然全部完成：路由已占1次，若分析Agent逐工具逐轮调用就可能不够。工具未完成时明确PARTIAL，测试这一情况；不以“理论够用”宣称所有复合问题可成功。

补齐get_negative_reasons、get_alerts、get_sku_ranking和get_action_playbook等确实支持品类的桥接参数；若某工具底层不支持，先实现同口径过滤或明确该任务不支持，禁止把品类悄悄扩成全盘。趋势工具若内部计算参考期，仍需区分用户窗口与工具生成的合法对比窗口，不能把所有证据一律按主窗口硬拒。

## 6. 回答、覆盖与澄清的对外合同

现有NlResponse新增可空route对象，旧字段继续存在：

```json
{
  "status": "OK",
  "intent": "TREND",
  "route": {
    "routerVersion": "router-v1",
    "decision": "READY",
    "source": "MODEL",
    "scope": {},
    "tasks": [{"id":"t1","type":"TREND","state":"COMPLETED","evidenceIds":["e1"]}],
    "coverage": "COMPLETE",
    "clarificationQuestion": null,
    "missingFields": [],
    "reasonCode": null
  }
}
```

- tasks.state=COMPLETED / NOT_COMPLETED；coverage=COMPLETE / PARTIAL / NONE。
- 主intent取用户任务单首任务，不再从第一个工具推断。多任务完整列表在route.tasks展示。
- 只有查询证据存在、范围匹配且模型输出覆盖相应任务才COMPLETED。草稿增加可选taskIds：每个Claim关联任务ID，老入口无plan时仍接受旧结构；新路由入口要求taskIds有效且每任务有合法Claim。
- 同步修改 `ai/agentscope/AnswerDraft.java` 的Claim及 `ai/AiOutputValidator.java` 的解析/校验路径、`ai/prompt/AiPromptProtocol.java` 的新路由草稿合同；taskIds使用可选字段兼容旧JSON，新路由入口显式开启严格任务检查，不用全局改成所有入口必填。
- 查到了工具不等于回答覆盖；仅有taskIds也不证明语义正确。Java检查证据和任务工具对应，评测集另核对文本内容。
- 允许完成部分时保留已校验事实，status=PARTIAL，明确列出未完成项和受控原因，不展示未校验的模型文字。超时无法生成完整草稿时，可从成功证据生成确定性简短模板；不得再次付费补写。
- NEEDS_CLARIFICATION：status同名，route含待补字段与Java生成追问，指标/结论为空，不打工具。UNSUPPORTED同理。新增状态前后端一起支持。
- 零结果是完成了一次有效查询，可返回NO_DATA并说明，不等于工具失败；覆盖判断区分两者。

首版只做一句自然语言追问和可选文本候选按钮，不重做页面。例：“你想看整个精华品类，还是某个具体商品？”；时间不明确可问“你想查哪一天或哪段时间？”。

### 澄清持久化与恢复

复用现有ai_agent_run.answer_json及消息content JSON，保存结构化route与pendingRoute，不新建一套会话存储。pendingRoute含待补字段、已明确tasks/scope、createdAt、来源requestId、routerVersion和datasetVersion，不含原始推理或密钥。

读取必须通过owner+conversation现有归属校验；仅继承该会话最近一次尚未解决的澄清，TTL15分钟。新问题明确改话题则替换/丢弃；“取消/重新开始”清除当前pending。刷新与进程重启后仍从数据库恢复，不靠前端字符串记忆。

“精华A”这种补充回答与pending合并后重新经过完整校验，新requestId按新请求预算；不是恢复旧模型上下文继续花旧预算。超过TTL、dataset/router版本变化时提示重新确认，不能直接使用过期范围。修改配置快照可继续保留纯业务待补信息，但本轮重新校验，并采用本轮配置。

SSE继续使用completed终止事件：NEEDS_CLARIFICATION、UNSUPPORTED、PARTIAL作为其answer内容，而不是error事件。run终态保持现有SUCCEEDED/FAILED/CANCELLED集合；澄清和拒答是成功处理的业务结果，run记SUCCEEDED；取消仍CANCELLED。run统计应按answer.route区分“完成分析”“待澄清”“不支持”“部分完成”，不能全算模型分析成功。

HTTP非会话兼容入口也能返回澄清，但不承诺跨请求记住pending；调用方可提供受校验上下文，或提示使用会话入口继续。

## 7. Nacos、预算、降级、缓存和记录

### 首版路由提示词策略

新增 `backend/src/main/resources/ai/routing/router-v1.txt`，本地固定路由任务协议、业务范围、JSON schema；RouterPromptProvider启动加载并计算SHA256，元信息routerVersion/routerPromptHash随请求记录。禁止复用现有composeAgent：其中有“必须查工具”“每句证据占位符”等要求，和无工具路由直接冲突。

现有远端agent/analysis配置继续管理分析与报告，不扩schema。路由模型/温度/token限制取入口ctx.config，router提示词为本地不可变资源，不声称可在Nacos热更新。未来如果要求路由提示词热更新，应另做schema向后兼容设计，本期不顺手加字段使已有配置被拒。

路由与分析从同一ctx.config读取provider、agentEnabled和预算。必须修复自然语言入口仍调用无context的agentEnabled判断的遗漏，改成agentEnabled(ctx)；否则Nacos热切可能上下游不一致。

### 统一预算与降级

只在协调器execute内运行路由+分析；ctx一次创建、截止时间不变。provider=rule或agentEnabled=false不创建RouterAgent，走RuleRouteResolver，保证0模型请求。缺Key同理。

模型路由失败：明确且可验证的请求由规则生成同结构RoutePlan后继续受控取数；规则解析不了就澄清或返回能力限制。不得回旧ruleAsk再次只选一种意图造成静默漏任务。若路由已用完模型预算，纯规则生成说明，不二次重试路由。

分析模型失败：保留原计划，依据本轮合法证据或受控规则工具执行补齐，在剩余同一工具和时间预算内回答；不能重新执行整套查询购买额外额度。取消立刻停止，不触发规则补查或补写。

### 缓存与运行记录

自然语言首版不新增结果缓存。既有报告/QA/解释缓存不迁移、不清表，入口保持现状；若发现自然语言链路实际已有缓存，必须将routerVersion/routerPromptHash及规范plan纳入隔离，不能复用未经路由的旧结果。

route元信息与最终answer一起进入answer_json，SSE重放和run详情返回同内容。模型和工具总次数、token包含路由；记录routeElapsedMs、analysisElapsedMs、routeSource、reasonCode和覆盖，不记录完整系统提示词或模型思考。阶段事件只含公开范围和任务摘要。

新增route_started/route_resolved两个可选SSE事件，前端忽略未知事件仍能工作；不得把路由输入全文当日志。修复桥接重复emit只限本次相关位置，写去重测试，避免界面重复显示工具过程。

### 开关与回退

本地启动参数 `eagle.ai.routing.enabled`，环境变量 `EAGLE_AI_ROUTING_ENABLED`，默认false。此开关只控制新路由链路，不加入现有Nacos runtime schema。enabled=false完整保留原问答行为。启用后仍受快照内provider/agentEnabled约束。回退只需重启隔离实例关闭开关，不删除新字段历史。

## 8. 分步实施与验证清单

### R0 基线和隔离

- [ ] 读取AGENTS、核查diff、记录当前调用图；创建源码备份或隔离工作区，不复制Key和业务库。
- [ ] 执行当前意图/日期/历史/证据/预算/Nacos快照回归，保存真实输出；失败先分类，不覆盖用户并行改动。
- [ ] 将路由适用入口和固定任务入口逐一列清，记录哪些暂不接入。

交付：docs/ai-router/baseline.md与progress.md。

### R1 合同、校验、日期和规则兜底

- [ ] 新增RouteModels/RoutePlanValidator/RuleRouteResolver；先写RouterPlanValidationTest失败用例再实现。
- [ ] 测试：三任务、未知字段、注入SQL字段、两商品、未知SKU、品类被扩全盘、两个日期只取首个、自然周与7天、系统今天无数据、文本对象与候选冲突。
- [ ] 明确规则能够处理的简单任务组合，不靠旧单intent代表整个计划。
- [ ] 运行现有AiIntentResolverTest/AiQueryParserTest及新测试，固定日期语义的兼容变化。

交付：不依赖真实模型的需求单生成和校验。

### R2 真正的无工具RouterAgent

- [ ] 新增RouterAgent/RouterPromptProvider、固定本地路由资源；只用SDK，不新增HTTP直连。
- [ ] RouterAgentFakeModelTest使用本机假HTTP模型，断言实际请求体中的路由指令、没有tools、正确模型参数；计数确实增加1。
- [ ] RouterBudgetCancellationTest验证4秒子预算、整次截止时间、取消、无隐式重试、无名额时0额外调用。
- [ ] 非法JSON/不支持/缺字段进入明确结果，不循环让模型修复。

交付：可以证明是模型路由，不是给关键词类改名。

### R3 计划约束分析和工具补齐

- [ ] RoutingService接入AiDemoService的统一问答入口；单门控、同ctx、带plan的分析重载。
- [ ] PlanScopedToolTest先构造错误商品/日期/品类参数，断言工具业务查询前拒绝，不能只在最终文案校验。
- [ ] 补齐品类参数，按TaskTool映射限制Toolkit；同工具同参数去重复用证据。
- [ ] RouterAnalystFlowTest假模型先返回RouteDraft，再返回tool_calls，再输出带taskIds的草稿，实际调用真实隔离业务工具。
- [ ] 验证工具分多轮耗尽模型预算会PARTIAL，0额外赠送；每次工具事件只一次。

交付：路由计划真正约束执行，而不是把JSON塞进提示词后仍任由模型查询。

### R4 澄清、覆盖和前端

- [ ] ClarificationRoundTripTest：缺SKU→追问→补“精华A”→完整执行；刷新/进程重建可恢复；TTL过期、跨owner、换话题、取消都正确。
- [ ] 在原answer JSON保存pending，复用现有归属验证和幂等requestId；不把会话内容直接当可信指令。
- [ ] CoverageValidationTest检查工具证据和Claim/taskIds对应，未完成任务明确展示；NO_DATA与失败区分。
- [ ] 前端显示“正在理解需求”、追问、实际范围及未完成项；保持取消、断线恢复和历史消息正常。旧消息无route仍可显示。
- [ ] 澄清回合completed而不是error；会话busy释放，下一轮可提交，不残留RUNNING。

交付：用户能真正继续补信息，而不只是看到一个后端枚举。

### R5 配置、统计和兼容

- [ ] RouterSnapshotRaceTest：路由暂停时推送Nacos新配置，分析仍V1，新请求才V2；路由本地提示词hash可追溯。
- [ ] RouterFallbackTest：provider=rule/agent关闭/无Key时0模型调用；复杂路由失败不错误降成单任务成功。
- [ ] 回放、详情和统计可区分澄清/部分完成/最终分析；总usage与请求实际一致。
- [ ] routing=false时旧接口和固定报告入口回归；不引入route字段缺失反序列化失败。

交付：新能力不破坏原有Nacos、会话和报告。

### R6 专项评测

- [ ] 创建固定40案例JSON：基础单任务8、复合8、商品/品类/模糊8、日期8、越界/取消/降级8；多轮案例标注每轮预期。
- [ ] 每案例标注decision、任务集合、规范scope、预期追问、必需工具、禁用结论。不能只断言HTTP200/响应非空。
- [ ] 离线规则、假模型协议、真实模型三份结果分开；假模型不能证明真实需求理解准确。
- [ ] 真实模型评测显式开关开启，在取得模型调用授权和隔离数据后运行3轮；记录调用数、token、P50/P95和失败案例。
- [ ] 首版建议决策/任务集合/对象日期准确率分别>=90%，且发布测试集无越权、串商品/日期、无依据数字；样本小不宣传生产准确率。
- [ ] 与同一基线问题比较，只有确实减少漏项和范围错误才称升级有效。若延迟过高或效果差，保留开关关闭并报告，不刷分删难例。

新增测试放 `backend/src/test/java/com/xiaomi/eagle/test/ai/`，夹具使用内存H2。假HTTP测试需允许本机监听端口，不向外发送业务数据。前端测试放frontend/test，使用现有Node测试方式。

### R7 验收、运行和交付

- [ ] 完整后端测试、前端测试/build、打包，在隔离端口和数据库启动；不要覆盖当前运行JAR，也不要同时占用同一个H2文件。
- [ ] 手工完成：单任务→三任务→缺字段追问→补信息→部分失败→取消→刷新恢复→关闭路由回旧行为。
- [ ] README补开关、能力边界、固定本地router提示词说明和回退步骤。
- [ ] docs/ai-router/verification.md记录实际改动、测试数/失败/跳过、真实模型评测状态、预算及版本证据、已知限制。
- [ ] 输出交接说明：部署版本、启动方式、已完成/未完成、如何禁用、是否执行付费模型调用，不写无证据的成功结论。

## 9. 本机验证命令

在mvp根目录执行，Maven路径按本机调整：

```bash
export EAGLE_MAVEN='/Applications/IntelliJ IDEA.app/Contents/plugins/maven-plugin/lib/maven3/bin/mvn'
EAGLE_NACOS_ENABLED=false EAGLE_AI_LIVE_TEST=false EAGLE_NACOS_LIVE_TEST=false "$EAGLE_MAVEN" -B -f backend/pom.xml test
npm --prefix frontend run build
cd frontend
node --test test/*.mjs test/*.js tests/*.mjs
```

指定新测试可用 `-Dtest=RouterPlanValidationTest,RouterAgentFakeModelTest,RouterAnalystFlowTest test`；真实模型评测使用新增EAGLE_ROUTER_LIVE_TEST=true，默认关闭，不能把开启开关代替实际授权。Nacos默认本地测试，不发布用户配置。

测试通过后再打包；实际启动命令应明确路由开关、隔离server.port和独立H2路径。不要给出默认会打开用户业务库或杀端口的“一键验收脚本”。

## 10. 时间与最小完整交付

- 快速原型：约半天到1天，可证明模型产出计划并交分析，不作为完整交付。
- 最小完整版本：约2～3个开发日，前提是已有会话、Nacos、模型和测试基线稳定。包含R0～R5及必要自动化与手工回归；复杂问题真实评测和修正可能继续增加时间。
- 完整专项评测与环境问题处理：另预留约1～2天，按实际失败调整，不承诺固定工期。

可缩小首版支持场景，不能为了快删掉范围校验、统一预算、澄清闭环、取消恢复和假模型E2E。双商品比较、路由提示词Nacos热更新和更多专业Agent均留后续，不阻塞首版。

最终必须能证明三件事：**路由确实由模型进行；结果真的约束后续查询；完整用户流程在失败、更新和追问情况下仍然一致。**
