# 美妆 MVP · eagle-ai 接入说明

本轮只做「Java 取数、Python 解释」。没有新建工程，没有推倒 `platform` 包，Python 不连库，
数据起伏重分布与首页轮播未动。

## 1. 目录与进程

```
eagle-ai/
  app.py              fastapi：GET /health、POST /v1/analyze（服务名 eagle-ai，0.2.0）
  requirements.txt    fastapi / uvicorn / pydantic
  tests/              分析合同测试（6 例，不启 HTTP）
  README.md
```

- 旧 `python-ai/` 已删除，仓库里只有一份服务。
- 启动：`cd eagle-ai && python3 app.py`，默认 `127.0.0.1:8100`（`EAGLE_PYTHON_AI_HOST/PORT`）。
- Java：8080 启动时注入 `EAGLE_PLATFORM_AI_PROVIDER=python`、
  `EAGLE_PYTHON_AI_BASE_URL=http://127.0.0.1:8100`、`EAGLE_PLATFORM_AI_REPORTS_VIA_PORT=true`。

## 2. 两个开关（默认值都没改行为）

| 配置 | 环境变量 | 默认 | 作用 |
| --- | --- | --- | --- |
| `eagle.platform.ai.provider` | `EAGLE_PLATFORM_AI_PROVIDER` | `local` | 分析端口用本地占位还是 eagle-ai |
| `eagle.platform.ai.reports-via-port` | `EAGLE_PLATFORM_AI_REPORTS_VIA_PORT` | `false` | 现有 `/api/ai` 生成接口是否改走分析端口 |

`stats-source` 仍默认 `h2`；主数据源仍是 H2，`ddl-auto=update` 未改。

## 3. 链路

```
Vue（现有 AI 页 / 首页简报）
  → Java 8080：识别意图（规则）→ 现有统计/搜索/预警服务算 facts
  → POST 127.0.0.1:8100/v1/analyze（facts + intent）
  → eagle-ai：只按 facts 写 headline + 3 条 points
  → Java 数字校验 → 按原 ReportResponse / QaResponse 形状返回并写 H2 缓存
```

- `GET /api/ai/reports`、`GET /api/ai/qa` 仍只读缓存：不生成、不调 Python。
- `POST /api/ai/reports/generate`、`POST /api/ai/qa/ask`：`refresh=false` 命中缓存直接返回；
  生成时由 Java 取数，`reports-via-port=true` 时交给 eagle-ai 写说明。
- 新增 `POST /api/ai/nl/ask`：`{ "text": "...", "date": "2026-11-12" }`，不落缓存。

## 4. 意图（Java 判定，Python 不识别）

| intent | 判断关键词 | Java 取数 | 预置题 |
| --- | --- | --- | --- |
| `OVERVIEW` | 总览 / 整体 / 大盘 / 全盘 / 本期 | `overview`（含同日对比） | — |
| `SKU_STATUS` | 商品名 / 哪个商品 / 怎么样 / 优先处理 | `overview(sku)` + `skuRanking` + 预警 | Q1 |
| `TREND` | 趋势 / 上升 / 下降 / 变化 / 这一周 / 最近 | `trend(day)` + 本期与上一日 overview | — |
| `NEGATIVE_REASON` | 抱怨 / 槽点 / 为什么 / 原因 / 投诉 | `search(sentiment=-1)` + `focus-points` | Q2 / Q4 |
| `ALERT_FOLLOW` | 预警 / 跟进 / 处置 / 怎么跟 | `alerts/records`（缺则 scan 一次） | Q3 |

识别不了直接 `400「目前只支持查看总览、某一商品、趋势变化、差评原因、预警跟进」`，不调用模型。
商品名同时认「演示护肤精华A / 精华A / beauty-demo-0-a」；只说品类（口红、粉底、护肤）时按
`categoryId` 过滤，不硬猜 A 还是 B。日期默认数据集 `defaultScanDate`，超出数据集区间报业务错误。

## 5. Python 侧规则

1. 只用本次 `facts` 里出现的数字、商品名、标签名、预警状态；不做加减乘除。
2. 缺样本量返回 `status=NO_DATA`（「接口没有给出依据」），不编样本量与评论。
3. `RESOLVED` 写「当前为已解决」；`tagDispersion=true` 写差评点分散、不宜单一归因。
4. `points` 三条：结论 / 依据 / 下一步；`headline` 一句，带商品名与已有数字。
5. 简报（`INSIGHT`）优先用 `prioritySku.*` 的数字，变化卡用 `change.*`，避免把全盘 180 条
   说成某个商品的口径。
6. 模型调用留 `call_model()` 钩子，只有 `EAGLE_PYTHON_AI_USE_MODEL=1` 才启用；输出要过
   `filter_sentences()` 数字白名单，否则回退模板；密钥只走环境变量。
7. Python 与仓库里没有 JDBC / SQL / 数据库密码。

## 6. 验收结果（2026-11-13）

| # | 项 | 结果 |
| --- | --- | --- |
| 1 | 只有 `eagle-ai/` | `python-ai/` 已删除，8100 只有一份服务 |
| 2 | `/health` + facts-only 分析 | `{"service":"eagle-ai","version":"0.2.0"}`；3 条要点，数字全部来自请求 |
| 3 | 不传 `totalComments` | `status=NO_DATA`，不编样本量 |
| 4 | `POST /api/platform/ai/analyze` | `provider=python, status=OK`，headline 的 60.00% 与 points 里的 30/9/3/18 全部来自 facts |
| 5 | `reports-via-port=true` | Q1「60.00%、30 条、差评 18（好评 9、中评 3）」；Q2 保湿 33 条；Q3 NEW 60/40；Q4 12 条、6 个负向标签；DAILY 三卡 = 60.00%（优先）/ 27.22% vs 26.11%（变化）/ 9 个负向标签（跟进）；GET 仍 `cached=true` |
| 6 | `POST /api/ai/nl/ask` | 「精华A今天怎么样」→ `SKU_STATUS`，60.00% / 30 / 18 全部来自 Java；「随便聊聊天」→ 业务错误，未调用 Python |
| 7 | 8100 停掉 | NL 与生成返回 `MODEL_UNAVAILABLE`；`/api/dashboard/overview`、`/api/search/comments` 正常 |
| 8 | 搜索正文 / 无库连接 | 搜索仍返回 H2 正文；`eagle-ai/` 无 `jdbc:mysql`、无库密码 |

测试：`mvn test` 36 例全过（含新增 `AiIntentResolverTest` 9 例）；`eagle-ai` 合同测试 6 例全过。

## 7. curl 速查

```bash
# 自然语言
curl -s -X POST http://127.0.0.1:8080/api/ai/nl/ask \
  -H 'Content-Type: application/json' \
  -d '{"text":"精华A今天怎么样","date":"2026-11-12"}'

# 预置问答（走 eagle-ai 重建缓存）
curl -s -X POST http://127.0.0.1:8080/api/ai/qa/ask \
  -H 'Content-Type: application/json' -d '{"questionId":"Q1","date":"2026-11-12","refresh":true}'

# 报告（走 eagle-ai 重建缓存）
curl -s -X POST http://127.0.0.1:8080/api/ai/reports/generate \
  -H 'Content-Type: application/json' -d '{"type":"DAILY","date":"2026-11-12","refresh":true}'

# 只读缓存
curl -s 'http://127.0.0.1:8080/api/ai/reports?type=DAILY&date=2026-11-12'

# 直接验证 Python（不经 Java，仅联调用）
curl -s -X POST http://127.0.0.1:8100/v1/analyze -H 'Content-Type: application/json' \
  -d '{"taskType":"QA","intent":"SKU_STATUS","facts":{"totalComments":30,"goodCount":9,"midCount":3,"badCount":18,"badRate":60.0,"psi":-33.33}}'
```

## 8. 运维注意

- 停 8100 必须只杀监听进程：`lsof -ti tcp:8100 -sTCP:LISTEN | xargs -r kill -9`。
  直接 `lsof -ti tcp:8100` 会把持有到 8100 连接的 Java 进程一起列出并杀掉（本轮踩过）。
- 前端本轮未改：AI 页、首页简报仍读原接口；自然语言入口只有后端接口，未加输入框。
