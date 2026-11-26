# 美妆 MVP · AI 助手界面与数据回显实施记录

按 `美妆MVP-AI助手界面与数据回显实施文档.md` 实施。前端合同未变：仍然只有 `POST /api/ai/nl/ask { text, date }`。

## 备份

`采集页面修改前备份/ai-assistant-ui-<timestamp>/`（前端 6 个文件、`backend/.../ai/`、`eagle-ai/app.py`、`agent.py`、`tests/test_contract.py`）。

## 改了什么

**前端**

- `components/AiAssistantPanel.vue`：右下角 420px 窄面板 → 遮罩 + `80vw`（max 1200）× `80vh` 居中窗口；左 240px 历史、中对话；Esc / 点遮罩 / 收起三种关闭；`<900px` 变全屏并把历史收成抽屉（第一次 Esc 只关抽屉）；日期挪到顶栏，只用于下一次提问。
- `components/assistant/AssistantHistory.vue`：新对话、今天 / 昨天 / 更早分组、相对时间、选中态、悬停删除、清空（`window.confirm` 二次确认）。
- `components/assistant/AssistantMessage.vue`：用户气泡 / 助手卡片；四段「结论（风险等级）/ 依据 / 原因分析 / 建议动作」+ 口径脚注 + 回显；只有 `headline` / `points` 的老记录降级渲染；`UNSUPPORTED` 出 3 条可点引导。
- `components/assistant/AnswerEvidence.vue`：指标卡 → 迷你图 → 差评摘录（商品 · 日期 · 标签，不再显示 `#id`）→ 可折叠来源 → 去看板查看 / 去评论检索。
- `components/assistant/AssistantMiniChart.vue`：140px ECharts（bar / line / pie），折线 `connectNulls: false`，缺日保持 `null`，不复用 `ChartPanel`。
- `composables/useAiAssistant.js`：会话 v2（`sessions.v2` + 独立 `migrated` 标记）、v1 迁移并保留、50 会话 / 40 消息裁剪、写入失败不打断提问、三条快捷问题。
- `views/Dashboard.vue`：新增 `applyRouteQuery()` 读 `sku` / `startDate` / `endDate` / `period`，query 优先于默认区间，并 `watch(route.query)`。

**Java**

- `AiDemoModels`：`NlResponse` 增 `conclusion` / `riskLevel` / `evidencePoints` / `causes` / `actions` / `evidence`；新增 `EvidenceBlock` / `EvidenceMetric` / `EvidenceChart` / `EvidenceLink` / `AnswerAction`；`Quote` 增 `commentDate`。
- `AiEvidenceAssembler`（新）：按意图组装指标卡、环比（较上日，无前一日不出 delta）、Top3 条形图、近 7 天线、饼图、摘录、来源、跳转；数字只取 `StatisticsService`。
- `AiDemoService`：`Narrative` / `nlAsk` / `agentAsk` 四段化；`RANKING` 规则回退（`sortForMetric(..., "badRate")`，禁止默认 PSI 降序）；`structuredTemplate` 兜底；`agentIntent()` 把模型自由写的 intent 归一成枚举；agent 链路摘录改由 Java 取当日差评（模型转述没有日期与标签）。
- `AiIntentResolver`：新增 `RANKING`，判断顺序在 `SKU_STATUS` 之前。
- `platform/ai`：`AnalyzeResponse` / `AgentAskResponse` 四段字段，`PythonAiAnalyzerClient.parse()` 映射。
- 新增 `AiEvidenceAssemblerTest`（4 例）：精华A 2026-11-12 四卡 30 / 18 / 60 / -33.33、无前一日无 delta、评论量中性色、Top3 第 1 名为精华A、近 7 天缺日保持 `null`。

**eagle-ai（0.5.0）**

- `/v1/analyze` 与 `agent.py` 提示词升级为四段 JSON；`_apply_number_filter` 逐段过滤，结论或依据被过滤空即回退模板；`NO_DATA` 也带四段。
- `_risk()` / `_filter_actions()` 收敛枚举；提示词追加「工具没返回 `sampleOk` 等字段就不要提、也不要把别的商品的标签条数算到本商品头上」。

## 验收（2026-11-12，agent 开 / 关各一轮）

| 项 | 结果 |
| --- | --- |
| 窗口居中 1024×462（1280×577 视口，80vw × 80vh）+ 遮罩，FAB 隐藏 | 通过 |
| 收起 / 点遮罩 / Esc 关闭；抽屉时第一次 Esc 只关抽屉 | 通过 |
| 左 240px 历史、新对话、分组、选中、悬停删除、清空、`<900px` 抽屉 | 通过 |
| Enter 发送、Shift+Enter 换行、空发送提示且不打接口 | 通过 |
| 三问快捷 chips 走 `/api/ai/nl/ask`（网络面板只有 `/api/ai/nl/ask`） | 通过 |
| 同会话两轮消息、标题仍是第一句 | 通过 |
| 点历史回看不发请求（`/nl/ask` 计数不变） | 通过 |
| v1 → v2 迁移（2 条）；清空后刷新不被 v1 灌回 | 通过 |
| 「精华A今天怎么样」四段 + 风险高 + 30 / 18 / 60% / -33.33 + 近 7 天线 | 通过（agent 与 rule 双链路） |
| 「今天什么商品问题比较严重」点名演示护肤精华A + Top3 条形（60% 红 / 28.57 橙 / 23.08 灰） | 通过（agent 与 rule 双链路） |
| 摘录 3 条，含商品 · 日期 · 标签 | 通过 |
| 来源默认折叠，展开无令牌、无内部 URL | 通过 |
| 「去看板查看」→ 看板 商品=演示护肤精华A、日期 2026-11-12、周期=日；助手不收起、不再请求 | 通过 |
| 「去评论检索」→ 差评 / 演示护肤精华A / 2026-11-12，共 18 条 | 通过 |
| 「随便聊聊天」`UNSUPPORTED` + 3 条可点引导 | 通过 |
| 简报 / Q1 未被破坏：`/api/ai/reports?type=daily`、`/api/ai/qa?questionId=Q1`、`POST /api/ai/reports/generate`、`POST /api/ai/qa/ask` 全 200 | 通过 |
| `mvn test` 51 例 0 失败；`python3 -m unittest discover -s tests` 16 例 OK；`npm run build` 通过 | 通过 |

## 已知口径说明

- 演示数据里精华A 在 2026-11-11 与 11-12 都是 30 / 18 / 60% / -33.33，所以指标卡显示「较上日 +0」，这是真数而不是占位；前一日无数据时整项不出 delta。
- `Long` 字段沿用全站 Jackson 配置序列化为字符串（`"30"`），前端 `fmt()` 已在两种类型下都能显示。
