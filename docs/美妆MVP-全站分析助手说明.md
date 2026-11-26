# 美妆 MVP · 全站分析助手实施说明

按 `美妆MVP-全站分析助手实施文档.md` 落地。本轮只动前端；Java 与 `eagle-ai` 未改一行（自然语言链路原有，验收确认够用）。

## 1. 现在的样子

任意页面右下角一枚「分析助手」胶囊按钮 → 点开右侧面板（约 420px、`min(72vh, 640px)`），可收起，不跳路由、不遮罩。面板里能提问、看历史、点快捷提示、跳到差评原话。

```
前端面板（App.vue 全局挂载）
  └─ POST /api/ai/nl/ask  { text, date }
        Java: AiIntentResolver 判意图 + 统计服务算 facts
        eagle-ai: 只解释本次 facts（DeepSeek，失败回模板）
  └─ 渲染 headline / 3 条 points / metrics / quotes → 写 localStorage
```

口径：用户文本 + 面板日期，不跟随看板筛选，不把历史当多轮上下文。

## 2. 改动文件

| 文件 | 动作 |
| --- | --- |
| `frontend/src/api/index.js` | 新增独立实例 `nlHttp`（90s、不自动 toast）；`aiApi.nlAsk` 解析 `{code,message,data}`，非 0 抛错带 `bizCode` |
| `frontend/src/composables/useAiAssistant.js` | 新建。模块级单例：开关、日期、历史、发送、再问一次、清空 |
| `frontend/src/components/AiAssistantPanel.vue` | 新建。按钮 + 面板 UI、四态（空/加载/失败/正常）、快捷提示、日期、跳转 |
| `frontend/src/App.vue` | 挂 `<AiAssistantPanel />`；侧栏「AI 洞察」描述改为「日报 / 周报要点：先结论，后证据」 |
| `frontend/src/views/AiInsight.vue` | 删除「提问」页签与 Q1–Q4 相关状态/方法/样式；加一句「要针对某个商品或问题提问，请打开右下角分析助手。」 |
| `frontend/src/router/index.js` | `/qa`、`/reports` 都重定向到 `/ai`；`tab=qa` 参数被忽略 |

后端未改：`AiDemoController` / `AiDemoService` / `AiIntentResolver` / `eagle-ai` 保持原样。预置问答与简报接口未删除。

## 3. 契约与存储

- 请求：`POST /api/ai/nl/ask`，body `{ text, date }`；`date` 取数据集 `defaultScanDate`（2026-11-12），可选范围限 `startDate`–`endDate`。
- 快捷提示四条原样发送：`哪个商品最该优先处理`、`保湿差评在抱怨什么`、`11-12 预警该怎么跟`、`口红差评主要在抱怨什么`。点一下即发，不经过 `/ai/qa/ask`。
- 历史键：`eagle.beauty.aiAssistant.history.v1`，最多 50 条，最新在下；成功与失败都记，失败带 `errorMessage`，`status=ERROR`。
- 展开态：`eagle.beauty.aiAssistant.open.v1`（sessionStorage），刷新保持，不跨标签同步。
- 历史记录字段与文档一致：`id / text / date / askedAt / intent / status / headline / points / answerText / skuName / windowStart / windowEnd / metrics / quotes / disclaimer / provider / errorMessage`，另存 `tagDispersion`、`alertStatus` 供标记用。
- 不存密钥、Cookie、raw HTTP。

## 4. 展示规则

- 优先 `headline` + 最多 3 条 `points`；无 points 退 `answerText`。
- metrics 只挑已知键（评论量、差评数、差评率、PSI、命中条数、预警条数、优先商品口径），率值统一两位小数。
- `NO_DATA` → 「接口没有给出依据，本次不作结论」；`MODEL_UNAVAILABLE` → 标「模型不可用，仅接口数字」；`tagDispersion` → 「差评点分散」；`alertStatus` 为 `RESOLVED`/已解决 → 绿色「预警已解决」。
- 失败态：红色「未得到分析」+ 后端 message + 「这次没有得到分析结果，统计数字仍以页面图表为准。」
- 有 `skuName` 时「查看该商品差评」跳 `/#/search?sku=…&sentiment=差评&startDate=…&endDate=…`（只跳转，不在助手里重算）。

## 5. 验收（浏览器实测）

| # | 结果 | 证据 |
| --- | --- | --- |
| 1 | 通过 | 看板/分析/搜索/预警/AI 洞察/基础配置六页都在同一块面板；收起后 FAB 出现，刷新仍收起，展开后 7 条历史还在 |
| 2 | 通过 | 「精华A今天怎么样」→ `status=OK`、headline「…差评占比偏高…」、facts 评论量 30 / 差评数 18 / 差评率 60.00% / PSI -33.33 / 阈值 40.00% |
| 3 | 通过 | 「随便聊聊天」→ 失败条「目前只支持查看总览、某一商品、趋势变化、差评原因、预警跟进…」，标记「未得到分析」，不生成结论 |
| 4 | 通过 | 四条快捷提示各发一次，网络面板 4 次全是 `/api/ai/nl/ask`，无 `/ai/qa/ask`；Q1 命中精华A 60.0%，Q4 口红「6 个负向标签、差评点分散」 |
| 5 | 通过 | 刷新后 6 条历史仍在、加载时 0 次 nl/ask；点历史不发请求；「再问一次」+1 条且只发 1 次；清空后空态，刷新仍空 |
| 6 | 通过 | 看板切「日」周期后，助手日期仍 2026-11-12、历史不变、0 次 AI 请求 |
| 7 | 通过 | `/#/ai` 无页签、无 Q1–Q4，显示「2026-11-12 日报要点」；`/#/qa` 落到 `#/ai` 简报不报错 |
| 8 | 通过 | 首页仍只有 `GET /api/ai/reports`；AI 洞察「重新生成」16:27:10 → 17:11:57，无报错 |
| 9 | 通过 | 面板头部「模拟数据 / AI 生成」、底部「模拟数据；数字来自统计接口，AI 只写说明。」、每条回答「数字来自统计接口」 |
| 10 | 通过 | 8100 `/health` 报 `modelEnabled=true, model=deepseek-chat`；模型异常时日志 `model fallback: URLError` 后仍由模板给出同一组数字 |

补充：Enter 直接发送（实测「今天整体怎么样」→ 180 / 49 / 27.22% / PSI 40.61，与 Java 全盘口径一致）；Shift+Enter 换行；空输入点发送只提示「请输入要分析的问题」，0 次请求。

## 6. 边界（本轮遵守）

- 未做流式、多轮上下文、导出、登录、新状态库、新 UI 库。
- 未新建后端历史接口，未写入 `AiQaCache`，历史只在本机。
- 未让前端直连 8100，未改 `stats-source`、`reports-via-port` 等开关默认值。
- 未动简报缓存链路、首页 `AiBriefCard`、数据分布与轮播。
