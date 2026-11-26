# 美妆 MVP · eagle-ai 接入实施文档

面向编码 AI：在当前美妆 MVP 仓库内，把 Python AI 服务整理为 `eagle-ai`，并接到已有 Java 架子上。确认前先读本文和现有代码；改文件前先备份整个项目（排除 `node_modules`、`backend/target`、`logs`）。

本次只做「Java 取数、Python 解释」。不要推倒已有 `platform` 包，不要让 Python 直连数据库，不要混做数据起伏重分布或首页轮播。

---

## 1. 一句话目标

前端可以问人话或继续用现有预置问题；**Java 负责听懂问题并算出 facts**，再调用仓库内的 Python 项目 `eagle-ai` 生成说明；**Python 只解释 Java 给的数字，不查库、不重算、不编评论**。

现有看板、搜索、预警接口形状不变。`GET /api/ai/reports`、`GET /api/ai/qa` 仍然只读缓存，不打模型、不调 Python。

---

## 2. 已经完成、不要重做

Java 侧已有平台架子（包 `com.xiaomi.eagle.platform`）：

- 清洗库探测与只读统计端口（`stats-source` 默认 `h2`，可切 `mysql`）
- `POST /api/platform/ai/analyze` 与 `PythonAiAnalyzerClient`（默认请求 `http://127.0.0.1:8100/v1/analyze`）
- `LocalAiAnalyzerAdapter` 作为 local 占位

仓库根下已有占位目录 `python-ai/`（FastAPI，端口 8100，`GET /health`、`POST /v1/analyze`，规则模板拼要点，不连库）。当前运行中已验证：服务起来时，`POST /api/platform/ai/analyze` 能返回 `provider=python`、`status=OK`。

还没做完的是：

- 目录还叫 `python-ai`，需要收成 `eagle-ai`
- 现有 `/api/ai`（`AiDemoService`）仍直接走 Java 的 `AiClient`，没有接到 `AiAnalyzerPort` / `eagle-ai`
- 还没有「前端自然语言 → Java 意图识别与取数 → Python 解释」的完整链路

---

## 3. 架构（必须遵守）

```
前端（Vue，现有 AI 页 / 首页简报）
    → Java（eagle-mvp，8080）
        1. 识别意图、确定时间范围和商品
        2. 调用现有统计 / 搜索 / 预警服务，算出 facts
        3. POST http://127.0.0.1:8100/v1/analyze
    → eagle-ai（Python，8100）
        只根据 facts + 原问题写 headline 和 points
    → Java 校验数字后，按现有 /api/ai 响应形状返回并写入缓存
```

禁止：

- Python 连接 H2 或 `eagle_beauty_demo`，禁止在 `eagle-ai` 里写 JDBC/SQL/ORM
- Python 自己去调 Java 的数据库，或为了「方便」把库密码配进 Python
- 让前端直接请求 8100（密钥和口径都不能绕过 Java）
- 模型根据评论原文自己统计差评率 / PSI；数字只能来自这次请求的 facts
- 首页或 GET 缓存接口在进页时自动调用 Python / 模型

Python 挂了时：Java 返回 `MODEL_UNAVAILABLE` 或分析端口的 `UNAVAILABLE`，看板和搜索必须仍可用。

---

## 4. P0-A. 把 `python-ai` 收成 `eagle-ai`

在仓库根目录创建 / 重命名为：

```
eagle-ai/
  app.py
  requirements.txt
  README.md
  tests/          # 至少一个分析合同测试
```

要求：

1. 把现有 `python-ai/` 的代码搬过去并保留能跑的合同：`GET /health`、`POST /v1/analyze`。搬完后删除旧目录 `python-ai/`，避免两份服务。
2. 服务显示名称改为 `eagle-ai`，版本可记为 `0.2.0`。默认仍监听 `127.0.0.1:8100`，环境变量沿用 `EAGLE_PYTHON_AI_HOST` / `EAGLE_PYTHON_AI_PORT`。
3. Java 的 `EAGLE_PYTHON_AI_BASE_URL` 默认不用改（仍是 `http://127.0.0.1:8100`）。
4. `README.md` 写清：本项目在美妆 MVP 仓库内、不连库、只解释 facts、如何启动和验收。
5. 若已有进程占着 8100（旧 `python-ai`），先停旧再启新，不要起两个。不要使用 `./stop-dev.sh` 去停 Java。

依赖尽量保持现有：`fastapi`、`uvicorn`、`pydantic`。本轮不必为了连模型新增大包；若接模型，密钥只走环境变量（可复用 `EAGLE_AI_*` 或单独的 `EAGLE_PYTHON_AI_*`），不写进仓库和日志。

---

## 5. P0-B. Python 业务规则（`eagle-ai` 怎么处理）

`POST /v1/analyze` 请求继续兼容现有字段，并补上下面这些（缺省要能容错，不能 500）：

```json
{
  "taskType": "INSIGHT",
  "intent": "SKU_STATUS",
  "utterance": "精华A今天怎么样",
  "scope": {
    "startDate": "2026-11-12",
    "endDate": "2026-11-12",
    "sku": "演示护肤精华A",
    "questionId": null
  },
  "facts": {
    "totalComments": 30,
    "goodCount": 9,
    "midCount": 3,
    "badCount": 18,
    "badRate": 60.0,
    "psi": -33.33
  },
  "instruction": "只解释 facts 里的数字，不要重算，不要写成真实消费者调查"
}
```

`taskType`：`INSIGHT`（简报要点）或 `QA`（问答）。`intent` 由 **Java 判定后传入**，Python 不负责再去查库，只按意图组织语言。

响应必须仍是：

```json
{
  "provider": "python",
  "status": "OK",
  "headline": "……",
  "points": ["……", "……", "……"],
  "disclaimer": "模拟数据 / AI 生成说明，不代表真实消费者调查或功效结论",
  "error": null
}
```

`status` 只用：`OK` / `NO_DATA` / `UNAVAILABLE`。

硬规则：

1. 只能使用本次 `facts` 里出现过的数字、商品名、标签名、预警状态；禁止加减乘除得到新数字；比较时直接引用两个已有数值。
2. `facts` 不足以回答该 `intent` 时，返回 `NO_DATA`，写「接口没有给出依据」，禁止补故事、禁止编评论 ID 和原话。
3. 预警状态为 `RESOLVED` 时必须写「当前为已解决」，不能说成待处理。
4. `facts` 里若有差评点分散（如 `tagDispersion=true`），必须写不宜归结为单一原因，并建议核对原话。
5. 不写功效承诺，不写成真实消费者调查。
6. `points` 建议 3 条：结论、依据（引用 facts 原值）、下一步。`headline` 一句，带关键商品名和已有数字。
7. 先走规则模板即可；预留 `call_model()`。只有显式打开模型开关时才调用模型，并且模型输出仍要做数字校验：出现 facts 中没有的数字就丢掉该句。模型失败则回退模板，不要把整个 Java 请求打挂。

---

## 6. P0-C. Java：听懂问题、算 facts、再调 eagle-ai

### 6.1 意图清单（先做可枚举，不要做成任意闲聊）

Java 收到自然语言或预置问题后，先归到下面五类之一。无法归类则返回明确错误：「目前只支持查看总览、某一商品、趋势变化、差评原因、预警跟进」，不要把原句直接丢给模型自由发挥。

| intent | 典型说法 | Java 取数（现有服务） |
| --- | --- | --- |
| `OVERVIEW` | 今天整体怎么样、本期总览 | `StatisticsService.overview`（及可选对比期） |
| `SKU_STATUS` | 精华A今天怎么样、哪个商品该优先处理 | overview + skuRanking；优先商品规则与现有 `AiDemoService` 一致 |
| `TREND` | 最近差评是不是在上升、这一周有什么变化 | `trend`（按日或按周）+ 本期 / 上期 overview |
| `NEGATIVE_REASON` | 口红差评在抱怨什么、保湿差评在抱怨什么 | 现有搜索 / 焦点标签（仍走 H2 评论库，不要改读 MySQL `content`） |
| `ALERT_FOLLOW` | 11-12 预警该怎么跟、精华A预警怎么处理 | 现有预警记录；日期默认 2026-11-12 的演示日若用户明确说了就用用户的日期 |

预置 Q1–Q4 必须映射为：

- Q1 → `SKU_STATUS`（哪个商品最该优先处理）
- Q2 → `NEGATIVE_REASON`（保湿差评在抱怨什么）
- Q3 → `ALERT_FOLLOW`（11-12 预警该怎么跟）
- Q4 → `NEGATIVE_REASON`（口红差评主要在抱怨什么）

时间范围：用户没说日期时，用数据集 `defaultScanDate`（当前演示为 2026-11-12）；用户说「今天 / 这一周 / 某一天」时，必须落在数据集区间内，超出就业务错误，不能编数据。商品名要同时识别中文名（演示护肤精华A）和内部 id（`beauty-demo-0-a`），对外 facts 里的 `sku` 用中文名。

意图识别本轮用规则（关键词 + 预置 questionId）即可，不必上模型。识别结果写入请求的 `intent` 字段。

### 6.2 把 `/api/ai` 接到分析端口

增加显式开关，例如：

```yaml
eagle:
  platform:
    ai:
      provider: ${EAGLE_PLATFORM_AI_PROVIDER:local}
      reports-via-port: ${EAGLE_PLATFORM_AI_REPORTS_VIA_PORT:false}
```

默认 `false`：现有 `AiDemoService` 行为完全不变（仍可用 Java `AiClient`）。

设为 `true` 时：

- `POST /api/ai/reports/generate` 与 `POST /api/ai/qa/ask` 仍然先由 Java 算 facts（沿用 `AiDemoService` 现有取数逻辑），再把 facts 交给 `PlatformAiFacade` / `AiAnalyzerPort`（`provider=python` 时打到 `eagle-ai`）
- GET 缓存逻辑、`refresh` 规则、数字校验（丢掉 facts 中没有的数字）必须保留
- 响应形状与现有 `ReportResponse` / `QaResponse` 兼容，前端 `aiApi` 不用改字段名
- 不要让首页 GET 简报变成每次进页都调 Python

### 6.3 新增自然语言入口（后端先做）

新增：

`POST /api/ai/nl/ask`

```json
{ "text": "精华A今天怎么样", "date": "2026-11-12", "refresh": false }
```

Java 流程：校验文本非空 → 识别 intent 和 scope → 取数组装 facts → 调 `eagle-ai` → 校验数字 → 按问答结构返回（可复用 `QaResponse` 或同等字段：`intent`、`answerText`/`headline`+`points`、`metrics`、`status`、`disclaimer`）。无法识别 intent 时 `code` 走业务错误，不要调用 Python。

前端本轮不是必须改。若顺手改 AI 页，只加一个短输入框，提交到这个新接口；不要做成多轮聊天、流式或自由长对话。不改前端也可以，只要接口可用并在文档里写清 curl。

---

## 7. 明确不要做

- 不要新建独立仓库或 IDEA 工程，就在当前 `eagle-mvp` 里加 `eagle-ai/`
- 不要让 Python 读或写任何数据库，不要把 `EAGLE_PLATFORM_DB_PASSWORD` 配给 Python
- 不要引入 TiDB、ES、Mongo、消息队列
- 不要把主数据源从 H2 换成 MySQL；`stats-source` 默认保持 `h2`，除非用户另行要求演示清洗库统计
- 不要用 Downloads「美妆版」生成器覆盖 classpath 数据包，不要改 `eagle_beauty_demo` 里的数据
- 不要使用 `./stop-dev.sh`
- 不要把密钥写进代码、配置仓库或日志
- 不要做登录、邮件、导出、多轮记忆式闲聊

---

## 8. 工程约束

- 只改后端时不要跑会执行 `npm ci` 的 `./build-local.sh`。在 `backend` 目录用 Maven `package -DskipTests`。本机若 `mvn` 不在 PATH，使用：

  `EAGLE_MAVEN="/Applications/IntelliJ IDEA.app/Contents/plugins/maven-plugin/lib/maven3/bin/mvn"`

- Java 启动仍用 `./start-local.sh`（8080）。需要调 Python 时注入：

```bash
export EAGLE_PLATFORM_AI_PROVIDER=python
export EAGLE_PYTHON_AI_BASE_URL=http://127.0.0.1:8100
export EAGLE_PLATFORM_AI_REPORTS_VIA_PORT=true
```

- `eagle-ai` 启动示例：

```bash
cd eagle-ai
python3 -m pip install -r requirements.txt
python3 app.py
```

- 改完用接口验收，不要只看编译通过。密钥和数据库密码不得出现在日志和接口响应中。

---

## 9. 验收清单

1. 仓库根目录存在 `eagle-ai/`，不再保留可运行的旧 `python-ai/` 副本。
2. `GET http://127.0.0.1:8100/health` 正常；`POST /v1/analyze` 在只有 facts 时能返回 3 条要点，且数字全部来自请求。
3. 故意不传 `totalComments` 时，Python 返回 `status=NO_DATA`，不编造样本量。
4. `EAGLE_PLATFORM_AI_PROVIDER=python` 时，`POST /api/platform/ai/analyze` 仍能通到 `eagle-ai`。
5. `EAGLE_PLATFORM_AI_REPORTS_VIA_PORT=true` 时，`POST /api/ai/qa/ask`（Q1–Q4）与 `POST /api/ai/reports/generate` 由 Java 取数后调用 `eagle-ai`；`GET` 同一资源仍只读缓存。
6. `POST /api/ai/nl/ask`，正文「精华A今天怎么样」（日期 2026-11-12）能识别为 `SKU_STATUS`，返回中引用的差评率 / 条数来自 Java 统计，而不是 Python 自算。问「随便聊聊天」应被拒绝，不调用模型编造。
7. 8100 没启动时，相关生成接口返回不可用，看板 `GET /api/dashboard/overview` 与搜索评论仍正常。
8. 搜索评论仍能返回正文（H2），Python 进程没有数据库连接配置。

---

## 10. 给接手 AI 的开工步骤

1. 备份当前项目。
2. 阅读 `python-ai/app.py`、`com.xiaomi.eagle.platform.ai`、`AiDemoService`、`AiDemoController`。
3. 先做 P0-A 目录更名与服务可启动。
4. 再做 P0-B 规则与合同扩展（保持向后兼容）。
5. 再做 P0-C：意图识别、facts 组装、`/api/ai` 开关接线、`/api/ai/nl/ask`。
6. 按第 9 节逐条验收，汇报时写清：改了哪些文件、两个开关的默认值、用了哪些 curl、Q1–Q4 和自然语言各测了什么、数字是否只来自 Java facts。
