# 美妆 MVP · AI 分析师定位实施说明

> 依据：《美妆MVP-AI分析师定位实施文档》（2026-11-13）与静态预览 `docs/美妆MVP-AI分析师定位静态预览.html`。
> 代码位置 `/Users/hanyongbo/就业项目/mvp`；改前备份 `采集页面修改前备份/ai-analyst-20261113-230627`。
> 统计口径仍是 Java 真值，演示扫描日 2026-11-12。

## 1. 交付内容

| 层 | 改动 |
| --- | --- |
| 主动洞察 | 新卡 `AiDailyInsightCard.vue` 放在筛选条下、指标卡上；含结论 + 风险、Top3、三层建议、追问 / 完整研判 / 生成 / 重新生成、四种状态 |
| 页面内嵌解读 | `AiExplainDrawer.vue`（420px）接入 `Alert.vue` 行内「AI 解读」与看板三张 `ChartPanel`；「核查处置」保持原流程 |
| 追问工具 | `AiAssistantPanel.vue` 改名「AI 分析师 · 追问」、引用条、新追问、placeholder「追问这条研判…」、有上下文时三句追问；`useAiAssistant.js` 增加 `openFollowup(context)` / session.context |
| 四段口吻 | 前端 `AssistantMessage.vue` 改为结论 / 证据 / 影响 / 建议；Java `Narrative` / `Structured` / `NlResponse` 增 `impact`；`agent.py`、`app.py` 提示词改分析师口吻、部门只用六类 |
| 研判中心 | `/ai` 菜单与页头改「研判中心」，新增今日研判区（日期选择 + 已生成日期 + 完整研判），旧日报 / 周报作为次级内容保留 |

## 2. 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/ai/insight/daily?date=` | 只读缓存，无缓存 `data=null`；不生成、不 scan、不打模型 |
| POST | `/api/ai/insight/daily/generate` | `{date, refresh}`；`refresh=false` 命中缓存返回 `cached=true` 且 `generatedAt` 不变 |
| GET | `/api/ai/insight/daily/dates` | 已缓存日期（研判中心历史） |
| POST | `/api/ai/insight/explain` | `{targetType, targetId/targetKey, targetKey, sku, date, chartKey, refresh}`，`ALERT` / `SKU` / `CHART` |
| POST | `/api/ai/nl/ask` | body 增加可选 `context`（`AskContext`），不带时行为与旧版一致 |

缓存：今日研判用 `AiReportCache.report_type=DAILY_INSIGHT`（旧 `DAILY` / `WEEKLY` 只读保留）；解读用独立表 `ai_explain_cache`，唯一键 `(target_type, target_key, cache_date, chart_key)`，不写 16 字符的 `report_type`。

## 3. 关键实现约束

- **Top3 排序**：`AiToolService.sortForMetric(stats, alertCounts, "badRate")` + `AiInsightService.sampleFirst`（样本 ≥ 20 优先），取 `total > 0` 前 3，`focus` 只给第一名；禁止用 `skuRanking` 的 PSI 降序。
- **context 只补参数**：`AiDemoService.nlAsk(text, date, context)` 只用 context 补 sku / date，并读一份已缓存摘要；不把任何历史消息交给模型。
- **模型只写文字**：`summary` / `evidence[]` / `impact` / Top3 `reason` 润色都要过 `allowed_numbers` + 日期词；`actionId` 只能来自本轮规则库清单。
- **回退同结构**：模型关闭 / 超时 / 校验失败 → `provider=template`、`status=MODEL_UNAVAILABLE`，数字与 5 条动作不变。
- **已解决不等于无风险**：`riskLevel` 只看差评率 / PSI / 预警状态；文案同时写已解决与指标仍越线。

## 4. 就地测试记录（2026-11-13 23:1x–23:2x，服务 8080 + 8100 实跑）

| # | 请求 | 结果 |
| --- | --- | --- |
| 1 | `GET /api/ai/insight/daily`（首次） | `data=null`，未触发模型 |
| 2 | `POST /daily/generate {refresh:false}` | `cached=false`，Top3 3 条、actions 5 条，精华A 30 / 18 / 60.0% / -33.33 |
| 3 | 再 `POST {refresh:false}` | `cached=true`，`generatedAt=2026-11-13T23:16:33` 未变 |
| 4 | `POST {refresh:true}` | `generatedAt` 更新为 23:18:47，`provider=python`，`evidence.points` 3 条 |
| 5 | 停 8100 再 `refresh:true` | `provider=template`、`status=MODEL_UNAVAILABLE`、`modelError=Python AI 暂不可用：ConnectException`，Top3 与 5 条动作仍在 |
| 6 | `POST /explain {targetType:ALERT, targetId:1}` | `title=AI 解读 · 精华A 预警`，`alertStatus=NEW`，5 条动作，指标 30 / 18 / 60 / -33.33；同参再请求 `cached=true` |
| 7 | `POST /explain {targetType:CHART, chartKey:trend}` | 结论声明「当前筛选下 2026-11-06 至 2026-11-12 的周汇总，不是单品单日」，`evidence.points` 3 条 |
| 8 | `POST /nl/ask` 带 context | 解析到精华A，`provider=rule`，`impact` 有值，动作仍是 5 条规则库 |
| 9 | `POST /nl/ask` 不带 context | 旧行为不变（`RANKING` 回答精华A 差评率第 1） |
| 10 | `POST /nl/ask`「随便聊聊天」 | `UNSUPPORTED` + 3 条引导 |
| 11 | `GET /api/ai/reports?type=DAILY&date=2026-11-12` | 旧简报仍可读 |
| 12 | `GET /api/ai/insight/daily/dates` | `["2026-11-12"]` |

自动化：`mvn -B test` **65/65**（新增 `AiInsightRankingTest`：差评率优先于 PSI、样本不足不得第一）；`python3 -m unittest discover -s tests` **20/20**（新增研判口吻与 `impact` 模板用例）；`npm run build` 通过。

浏览器验收（localhost:5178）：看板卡三列 Top3（1280px 下不再折行）、完整研判弹层四段、FAB「AI 分析师」、引用条「基于：…」与三句追问、四段回答无寒暄、预警页 420px 抽屉与「继续追问」带 `EXPLAIN` 上下文、研判中心日期与已生成日期。

## 5. 未做（按文档明确排除）

流式、登录、工单、邮件 / 短信、后端对话历史、导出、进首页自动打模型、覆盖旧 `DAILY`、真实多轮记忆、定时生成。
