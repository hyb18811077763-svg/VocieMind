# 看板入口与研判中心优化 · 交付说明

- 日期：2026-11-14（Asia/Shanghai）
- 依据：`美妆MVP-看板入口与研判中心优化实施文档.md`（YB 已确认方向，首页轮播「一次只滚动一条」）
- 备份：`/Users/hanyongbo/就业项目/备份/mvp-研判中心优化前-20261114-100326.tgz`（74M，排除 node_modules / target / logs，保留 H2）

## 1. 改了什么

### 后端

| 文件 | 改动 |
| --- | --- |
| `ai/AiCacheStore.java` | 新增 `reportDates(type)`：只读 `ai_report_cache`，只接受 `DAILY` / `WEEKLY`，与 `DAILY_INSIGHT` 分开，非法类型返回空数组 |
| `controller/AiDemoController.java` | 新增 `GET /api/ai/reports/dates?type=DAILY`，返回已缓存日期倒序，不生成、不 scan、不打模型 |

### 前端

| 文件 | 改动 |
| --- | --- |
| `components/AiBriefCard.vue` | 重写为首页短入口：一次只显示一条；箭头 / 指示点；约 4 秒自动轮换；悬停 / 聚焦 / 触摸暂停；切后台停表；`prefers-reduced-motion` 只关自动轮播；点当前条 `→ /ai?date=&conclusion=priority|change|follow`；「查看完整简报」`→ /ai?date=`；只 GET 已缓存 `DAILY`，不跟筛选、不出现生成按钮；无缓存显示「尚未生成」+「去研判中心生成」 |
| `views/Dashboard.vue` | 移除筛选条与指标卡之间的 `AiDailyInsightCard`；指标卡紧跟筛选器；短入口放在指标卡与「情感趋势」之间 |
| `views/AiInsight.vue` | 重排为单一主路径：报告日期 + 历史日报（只读日期列表）+ 生成日报 / 生成周报 / 重新生成；顶部紧凑指标只出现一次；三条统一结论条（固定 key `priority/change/follow`，同高同结构，从看板带入时高亮并滚动定位）；每条「继续追问」定位到本页提问区并带上下文走 `/nl/ask`；证据区保留商品对比 / 原话 / 预警；四个预置问题回到本页，有缓存默认展开一道（Q1 无缓存则顺延找第一道有缓存的），无自由输入；页头只留一句「模拟数据 / AI 生成……」 |
| `api/index.js` | 新增 `reportDates(type)` |

## 2. 接口

- `GET /api/ai/reports/dates?type=DAILY` → `["2026-11-13","2026-11-12","2026-11-11","2026-11-10"]`（实测；`WEEKLY` 独立；`DAILY_INSIGHT` 与非法类型返回 `[]`）
- 其余沿用：`GET /api/ai/reports`、`POST /api/ai/reports/generate`、`GET /api/ai/qa`、`POST /api/ai/qa/ask`、`POST /api/ai/nl/ask`。

## 3. 验收结果（第 7 节 10 条）

| # | 项 | 结果 | 证据 |
| --- | --- | --- | --- |
| 1 | 首页顺序与短入口 | 通过 | 浏览器：筛选器 → 四张指标卡 → 短入口（高 98px，旧大卡约 600px）→ 情感趋势；首页网络仅 `GET /api/ai/reports?type=DAILY&date=2026-11-13`，无任何 `generate` |
| 2 | 入口不随筛选 | 通过 | 切「月」周期后指标卡变化，入口仍是「AI 洞察 · 2026-11-13 日报」，`/api/ai/reports` 请求数仍为 1 |
| 3 | 一次一条 / 箭头 / 自动 / 悬停暂停 | 通过 | 同屏 `.ai-entry__slide` 始终 1 个；箭头与指示点切换 1↔2↔3；约 4 秒自动前进；`mouseenter` 后 6 秒未换条 |
| 4 | 点结论进研判中心并高亮 | 通过 | `#/ai?date=2026-11-13&conclusion=priority`，第一条带「从看板进入 · 已定位此结论」与蓝色描边；「查看完整简报」到 `/ai?date=2026-11-13` 且不高亮 |
| 5 | 无缓存首页不报错不生成 | 通过 | 用 XHR 拦截把 `GET /api/ai/reports` 置为 `data=null`：显示「尚未生成 2026-11-13 的日报」+「去研判中心生成」，`generate` 请求 0 次，按钮可跳转 |
| 6 | 研判中心结构 | 通过 | 三条结论条高度均 119px；指标条仅 1 个；商品对比表 6 行、原话 3 条、预警 1 条（NEW 显示「待核查」，RESOLVED 显示「已解决」，均取接口原值） |
| 7 | 往期生成 / 切换 / 覆盖 | 通过 | 生成 2026-11-10 后历史为 11-13/12/11/10；切到 11-12 再切回 11-10，`generatedAt` 不变且标记「已缓存」；「重新生成」只更新 11-10，11-12 的 `generatedAt` 未变；「生成周报」出 2026-11-09 至 2026-11-13 |
| 8 | 四个预置问题 | 通过 | Q1–Q4 均可点出答案；默认展开 Q1（11-12），无缓存日期自动顺延到第一道有缓存的题；数字与接口一致（180 / 49 / 27.22% / 40.61，阈值 40） |
| 9 | 重启后仍在 | 通过 | 重启 8080 后 `reports/dates` 仍为 4 个日期，11-10 报告状态 `cached=true`、`generatedAt` 保持 2026-11-14T10:14:56 |
| 10 | 免责声明 | 通过 | 顶栏「美妆模拟数据」；研判中心仅 1 条 `.page-note`；短入口不堆声明 |

构建与测试：`npm run build` 通过；`mvn -B test` **65/65 通过**；`mvn -B -q -DskipTests package` 通过，8080 返回的 `index.html` 与 `frontend/dist` 哈希一致。

## 4. 说明与已知问题

- 文档第 3 节引用的 `docs/mvp-review-shots/21-dashboard.png`、`22-judge-center.png`、`_judge-preview.html` 在仓库和下载目录都不存在，本期按文档正文的布局与交互条款实现；轮播严格按「一次只滚动一条」。
- 「减少动态效果」只关闭自动轮播、仍一次一条（代码按 `matchMedia('(prefers-reduced-motion: reduce)')` 实现，未在系统级开关下截图）。
- 首页短入口标题里的日期取数据集的 `defaultScanDate`（当前为 2026-11-13），不取看板筛选起止日。
- 已知旧问题（非本期引入）：新建生成的 Q1 答案偶有句子粘连（如「-33.33其余 5 个商品…」「…之间dayTags 显示…」），来自模型作答拼接，不影响数字与页面结构；如需修，建议在 Python 侧统一加分隔符。
- 旧 `AiDailyInsightCard`、`/api/ai/insight/*`、全站「AI 分析师」浮层、图表「AI 解读」均保留，只是不再占据首页主路径。
