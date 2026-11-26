# 美妆 MVP · AI 运营建议规则库落地说明

实施记录（2026-11-13）。依据：`美妆MVP-AI运营建议规则库初版.md` + `美妆MVP-AI运营建议实施文档.md`（规则库已定稿，阈值 / 部门 / 限额按初稿默认值）。

**备份**：`采集页面修改前备份/ai-playbook-20261113-220330/`（`AiDemoModels` / `AiDemoService` / `AiEvidenceAssembler` / `AiToolService` / `AiIntentResolver` / `AiQueryParser` / `AiToolController` / `platform/ai/*` / `application.yml` / `eagle-ai/agent.py`、`app.py`、`tests/*` / 前端 3 个文件）。`backend/src/main/resources/ai/` 是本轮新增，原仓库无此目录。

## 1. 规则库（P0）

- 新增 `backend/src/main/resources/ai/action-playbook.yml`：74 个标签映射（4 一级 + 14 二级 + 14 三级 + 42 四级）、10 个问题大类 + 1 个商品级跟进、32 个唯一 `actionId`；阈值 / 部门 / 限额 / 文案全在里面，`actionable` 只有 14 个四级负向。
- 新增 `ActionPlaybook`（YAML 结构）、`ActionPlaybookLoader`（启动加载 + 校验）、`ActionPlaybookService`（选择器）。
- 启动校验：对照 `demo/beauty/维度快照.json` 的 74 个 `tags[].id` 与 `name` / `level` / `polarity`；`actionId` 唯一；部门必须在名单；`layer` / `priority` 合法；安全类立即处理必须 P0；`title` ≤ 20 字；`sku-level` 必须存在。`eagle.ai.playbook.strict=true` 默认启动失败，设 `EAGLE_AI_PLAYBOOK_STRICT=false` 可降级（此时明确说「暂无法给出规则化建议」）。
- 运行时按 **tagName** 映射大类（数据库 `tagId` 是自增 Long，不参与匹配）；未映射标签打 warn 后跳过，不猜归类。

## 2. 选择算法（与规则库 §5 一致）

安全类 1 条即触发（只展开**立即处理层**的 P0，避免 2 周详情页动作挤占短期名额）→ 大类占比 ≥ 20% 或条数 ≥ 3 → 商品级补入（样本 ≥ 20 且差评率 ≥ 40% 或已达预警线）→ 排序（层 → 优先级 → 大类权重 → 占比 → 条数 → YAML 顺序）→ 每层 ≤ 2、合计 ≤ 5，`omitted` 记前 3 个。

- 差评率 / PSI / 标签分布全部复用 `AiDemoService` 的包内方法，没有另写口径。
- 未点名商品：先按差评率取第 1 名；只问品类：按品类合计，不叠第 1 名商品（否则互相过滤成 0 条）。
- 预警：`alertService.records` 只读；没有记录但差评率 ≥ 40% 且样本 ≥ 20 时也视为达标，`alertRule` 只写口径，不编单号。

## 3. 规则回退链路（不依赖 agent 开关）

`AiDemoService.ruleAsk` 在组装完 facts / `evidence` 之后用选择器**整表替换** `actions`，旧模板里的「品类运营 / 质检 / 相关同学」不再出现在有规则库清单的回答里；同时：

- `adviceDisclaimer` = 「AI 建议，仅供参考，不替代人工决策。」；
- `evidence.actionFollowups` = 同一批动作的紧凑卡（层 / 优先级 / 部门 / 标题 / 盯的指标 / 目标）；
- 阈值进 facts 数字白名单，模型写「40%」「3 条」不会被 scrub；
- 原因段补齐：安全类必须点名（使用耐受 + 刺痛 / 泛红），分散必须说明；模型那句「接口未给出差评标签」在规则库已确认标签时丢弃；
- 品类合计时原因直接用规则库归类，避免原因说精华、建议给粉底；
- 正向提问（「好评在夸什么」）不触发负向动作。

`normalizePriority` 改为保留 `P0/P1/P2`，旧值映射 `high→P0`、`medium→P1`、`low→P2`（原实现会把 P0 改成「中」）。

顺带修正规则意图：「怎么处理 / 怎么办」不再判成预警跟进（原来还会触发一次 `alertService.scan()`），该问题现在走单品状态；`ALERT_FOLLOW` 分支补上负向标签 facts。

## 4. 第 7 个工具（P1）

- `POST /api/ai/tools/get_action_playbook`，鉴权与其它工具一致（本机回环 + `X-Eagle-Internal-Token`，无令牌 403，非法 sku 400）。
- 入参 `date` / `startDate` / `endDate` / `sku` / `category` / `tags` / `categories`；自己统计窗口负向标签，不必先调 `get_negative_reasons`。
- 出参：窗口与指标（30 / 18 / 60 / -33.33）、`alertOpen`、`thresholds`、`selectionRule`、`categoryStats[]`、`actions[]`（含 `actionId` / `layer` / `owner` / `priority` / `title` / `triggerReason` / `watchMetric` / `expectedEffect` / `riskNote`）、`omitted[]`。
- `AiToolService.TOOL_NAMES`、`invoke` switch、`AiToolController` 说明同步到 7 个。

## 5. eagle-ai

- `agent.py` `TOOLS` 增加 `get_action_playbook`；`SYSTEM_PROMPT` 改为 7 个工具、`actions` 必须带 `actionId`、部门只用六部门、优先级只用 P0/P1/P2、不得自创、必须保留「AI 建议，仅供参考」，安全类不做医疗结论、品牌信任不是假货。
- `_filter_actions` 重写：先收集本轮工具返回的 `actionId` 白名单；缺 id / id 不在集合内整条丢弃；部门 / 层 / 优先级 / 标题以工具结果为准；`text` 仍走数字白名单，最多 5 条且按工具顺序；过滤后为空 → `UNAVAILABLE`（`action_whitelist_empty`），由 Java 用规则库清单。没调该工具时模型动作一律清空。
- `app.py` 的 `AnswerAction` 补 `actionId` / `layer` 等字段；`AnalyzeResponse` 解析兼容。

## 6. 前端

- 「建议动作」按 `layer` 三层渲染：「立即处理（24 小时内）/ 短期优化（1～2 周）/ 持续观察」，每条显示 `P0/P1/P2 · 部门 · 动作`，辅行「盯：…；目标：…」；段末固定声明。
- 数据回显新增「建议跟进」小卡（跳转按钮之前）：层 / 优先级 / 部门 / 短标题 / 盯的指标 / 目标，左边框 P0 红、P1 橙、P2 灰，脚注「AI 建议，仅供参考，不替代人工决策。」。
- 旧历史缺 `layer` 时：`P0` / `high` 归立即，其余归短期；`priorityText` 同时认 P0 与 high。
- `useAiAssistant.js`：`actions` 上限 3 → 5，`toolCalls` 上限 6 → 7，持久化 `adviceDisclaimer` 与 `evidence.actionFollowups`。

## 7. 验收（2026-11-12）

| 项 | 证据 |
| --- | --- |
| 规则库加载 | 启动日志 `ai.playbook loaded version=beauty-action-playbook-v1 tags=74 actions=32` |
| 工具接口 | `get_action_playbook {sku:精华A,date:2026-11-12}` → 30 / 18 / 60.0 / -33.33，`alertOpen=true`，5 个 id，`omitted` = packaging-return-24h / packaging-wh-check-24h / efficacy-cs-expectation-24h |
| 鉴权 | 无令牌 403；不存在的 sku 400 |
| 规则链路（agent 关闭） | 「精华A今天怎么样，该怎么处理？」→ `provider=rule`，intent SKU_STATUS，risk high，5 个 id 与规则库 §9.1 完全一致，原因含「安全相关：使用耐受负向 2 条…刺痛 / 泛红」+「差评点分散，不宜归因于单一槽点」 |
| agent 链路 | 同一问题 `provider=agent`，`toolCalls=[get_sku_status,get_negative_reasons,get_alerts]`，动作仍为同一组 5 个（模型没调第 7 个工具时由 Java 补齐） |
| 自创 actionId | `python3 -m unittest`：`invent-recall-all` 被丢弃；全非法 → `UNAVAILABLE`/`action_whitelist_empty` 回退 |
| 闲聊 | `UNSUPPORTED` + 原 3 条引导，无跟进卡 |
| 正向提问 | 「精华A好评在夸什么」不触发负向动作 |
| 品类 | 「口红差评在抱怨什么」→ 色号 / 持妆 / 肤感类动作，无保湿；「粉底液今天该怎么改进」→ 物流 / 售后动作 |
| 前端 | 浏览器实测：四段标题 + 三层建议（P0 客服 / P0 品控 / P1 品控 / P1 商品详情 / P1 运营）+ 5 张跟进卡 + 两处声明；网络只有 `ai/reports`、`ai/nl/ask`，无 `/api/ai/tools/` |
| 回归 | `GET /api/ai/reports`、`GET /api/ai/qa`、`POST /api/ai/qa/ask`、`POST /api/ai/reports/generate` 均 200 |
| 单测 | 后端 63 例 0 失败（新增 `ActionPlaybookServiceTest` 6 例、`ActionPlaybookLoaderTest` 6 例）；Python 18 例 OK；`npm run build` 通过 |

## 8. 未做 / 备注

- 未做 YAML 热更新、工单流转、自动下架、规则库入库；工具上限仍为 3（`get_action_playbook` 自行统计，常见路径 2～3 次够用）。
- 所有阈值 / 部门 / 限额只改 YAML 即可，不必动排序代码；改完需重启后端。
- 规则库条数类字段（`categoryMinCount` / `skuMinSample`）在接口里序列化为字符串，与现有 `totalComments` 等 Long 字段一致，`allowed_numbers` 同样能识别。
