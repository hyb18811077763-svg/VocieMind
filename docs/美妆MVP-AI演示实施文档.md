# 美妆 MVP · AI 问答与自动报告演示实施文档

**用途：** 把本文完整交给编码 AI 执行。这是 1 小时冲刺的演示任务，不是完整工程。  
**项目路径：** `/Users/hanyongbo/就业项目/mvp`  
**日期：** 2026-11-13  
**目标工期：** 密钥到位后约 60 分钟可现场演示。

---

## 0. 直接复制给编码 AI 的任务说明

你在 macOS（Apple Silicon 也可）上改造本地仓库 `/Users/hanyongbo/就业项目/mvp`。这是已经能跑的美妆舆情演示版 MVP，要在现有系统上增加两个可演示入口：**AI 问答**、**AI 自动报告**。

硬约束：

1. 先备份再改代码。不要改无关文件，不要做大范围格式化，不要引入 ES、MySQL、RabbitMQ、登录、邮件、SMTP。
2. **AI 不代替统计。** PSI、好评率、差评率、评论量、预警有无、命中条数，全部先调用本仓库已有接口取得，再让模型只写说明文字。页面上展示的数字必须绑定接口返回值。模型叙述里的数字若和接口不一致，丢弃模型数字，显示接口数字并提示「说明文字已按统计结果校正」。
3. 禁止把 5400 条评论全文送给模型。每次最多 20 条评论（id、商品名、情感标签、正文、发布时间）。
4. 密钥只放后端环境变量或本地未入库的配置，禁止写入 git、前端代码、页面或日志。前端看不到密钥。
5. 页面必须标明「模拟数据 / AI 生成」。这是合成数据，不能写成真实消费者调查或功效结论。
6. 不做：导出、报告历史/管理后台、自由输入提问、多轮会话、流式打字、月报/专题、深度情感分析、提示词后台、采集/调度改造。
7. 美妆模式下采集/调度写入是关闭的，不要去打这些写接口，也不要改 `eagle.beauty-demo` 的既有行为。
8. 改完后按本文第 8 节把验收跑一遍，报告真实命令和结果。不要宣称未执行的验收已通过。

先读：`README.md`、`frontend/src/router/index.js`、`frontend/src/App.vue`、`frontend/src/api/index.js`、`backend/src/main/java/com/xiaomi/eagle/controller/{Dashboard,Analysis,Search,Alert,DemoDataset}Controller.java`、`backend/src/main/java/com/xiaomi/eagle/dto/MetricQuery.java`、`backend/src/main/java/com/xiaomi/eagle/dto/ViewModels.java`、`backend/src/main/resources/application.yml`、`backend/pom.xml`。

---

## 1. 项目现状（以仓库为准，不要臆造）

### 1.1 技术栈与启动

- 单后端 Spring Boot **3.5.16** + **JDK 17** + JPA + **H2 文件库** `backend/data/eagle-beauty.*`
- 前端 Vue 3.5 + Vite + Vue Router Hash 模式 + Element Plus + ECharts + Axios（`baseURL: '/api'`，成功条件 `res.code === 0`，取 `res.data`）
- 统一响应：`{ code, message, data, timestamp }`，成功 `code = 0`
- 包名：`com.xiaomi.eagle`
- 推荐启动（在项目根目录）：

```bash
# 如需构建
./build-local.sh
# 启动，默认 8080，使用独立 H2 库，不会清理数据
./start-local.sh
```

- 业务页：http://localhost:8080/#/dashboard
- 现有菜单：`/#/dashboard` 美妆舆情看板、`/#/analysis` 品类与商品分析、`/#/search` 评论搜索、`/#/warning` 预警中心、`/#/admin` 基础配置
- Swagger：http://localhost:8080/swagger-ui.html
- 时区：Asia/Shanghai。启动脚本已加 `-Duser.timezone=Asia/Shanghai`
- 不要用 `stop-dev.sh` 停服务（可能误伤其他项目占用的 8080/5173）

若本机 `mvn` 不在 PATH，构建脚本可用：

```bash
export EAGLE_MAVEN="/Applications/IntelliJ IDEA.app/Contents/plugins/maven-plugin/lib/maven3/bin/mvn"
./build-local.sh
```

开发模式也可用根目录 `./start-dev.sh`（前端 5173 代理 `/api`），但当前默认配置已是美妆演示模式，优先 `build-local.sh` / `start-local.sh`。

### 1.2 演示数据

- `eagle.beauty-demo.enabled=true`，数据在 `backend/src/main/resources/demo/beauty/`
- 5400 条评论，6 个商品，3 个品类，74 个标签
- 区间：**2026-10-15 至 2026-11-13**（上海时区业务日）
- 页面默认筛选通常是数据集最后 30 天，覆盖全部样本
- 默认扫描日 `defaultScanDate`：不晚于「上海时区昨天」的最后一天有数日。在 2026-11-13 运行时为 **2026-11-12**
- 商品（名称以库内/接口为准，导入后 `productId` 是数值，不要写死快照里的字符串 ID）：
  - 护肤精华：演示护肤精华A、演示护肤精华B
  - 粉底液：演示粉底液A、演示粉底液B
  - 口红：演示口红A、演示口红B
- 已知样例（以接口实测为准）：扫描 2026-11-12，商品「演示护肤精华A」当日约 30 条、差评约 18 条、差评率约 60%，达到预设阈值且样本量 ≥ 20，应能触发预警。重复扫描同一窗口不会新增事件。当天或未来日期会被拒绝。
- 元信息：`GET /api/demo/dataset`，字段包括 `startDate`、`endDate`、`defaultStartDate`、`defaultEndDate`、`defaultScanDate`、`simulated`、`commentCount` 等

### 1.3 必须复用的现有接口

筛选条件统一用 `MetricQuery`（query string）：`categoryId`、`brandId`、`productId`、`sku`、`channelId`、`period`（day/week/month，默认 day）、`periods`、`startDate`、`endDate`（`yyyy-MM-dd`）、`sentiment`、`keyword`、`tagId`。

| 用途 | 方法 | 路径 | 关键返回 |
|---|---|---|---|
| 数据集 | GET | `/api/demo/dataset` | 区间与默认日期 |
| 筛选维度 | GET | `/api/dimensions/filters` 或 `/api/dimensions/products`、`/api/dimensions/categories` | 用名称解析数值 ID |
| 总览指标 | GET | `/api/dashboard/overview` | `totalComments, goodCount, midCount, badCount, psi, goodRate, badRate, psiChange, volumeChange, industryAvgPsi` |
| 趋势 | GET | `/api/dashboard/trend` | `period, total, psi, goodRate, badRate, ...` |
| 排行 | GET | `/api/dashboard/ranking?dimension=sku\|category` | 商品/品类排行 |
| 模块占比 | GET | `/api/analysis/module-ratio` | 模块与占比 |
| 聚焦点/热点 | GET | `/api/analysis/focus-points?limit=12` | `tagName, tagPath, total, negativeCount, negativeRatio` |
| 评论检索 | GET | `/api/search/comments` 或 `/api/analysis/comments` | `keyword, page, size`；评论含 `id, content, sentimentLabel, sku, productTitle, tags, publishTime` |
| 预警列表 | GET | `/api/alerts/records?page=1&size=20` | `targetName, metricName, metricValue, threshold, message, status, windowStart, windowEnd, createdAt` |
| 按日扫描 | POST | `/api/alerts/scan` | body `{"scanDate":"2026-11-12"}`；仅当列表里没有 11-12 记录、且需要演示预警时，可调用一次现有扫描接口。不要自写预警规则 |

统计口径（必须遵守，不要让模型重算）：

```
PSI = (好评 - 差评) / (好评 + 差评) × 100     ← 分母不含中评；分母为 0 时显示 —
好评率 = 好评 / (好评 + 中评 + 差评)
差评率 = 差评 / (好评 + 中评 + 差评)
展示两位小数（四舍五入）
```

百分比在接口里可能是 0–1 或 0–100，**以接口实测和现有前端展示为准**，页面展示方式与看板保持一致。

---

## 2. 演示范围

在现有侧栏增加两个入口（建议分组名：`AI 演示`）：

- `/#/reports` 自动报告
- `/#/qa` 智能问答

视觉上跟现有页面一致：复用布局、Element Plus、已有「美妆模拟数据」标签，并在两页明显位置写「模拟数据 / AI 生成」。

### 2.1 自动报告（`/#/reports`）

- 一个主按钮：「生成报告」
- 默认生成 **2026-11-12 日报**（`startDate=endDate=2026-11-12`）
- 再提供一个按钮或切换：「生成周报」。周报 = 覆盖 2026-11-12 的自然周（周一至周日，Asia/Shanghai），再与数据集区间求交集。例如可能是 2026-11-09 至 2026-11-13。页面必须写出实际使用的起止日期。
- 超出数据集区间的日期要明确拒绝，不要编数据。
- 当次生成能在页面看即可，**不必做报告历史、不必落库、不必导出**。刷新后可以重新点生成。
- 页面固定板块（数字全部来自接口，AI 只写各板块的说明文字）：
  1. 数据范围（起止日期、是否模拟数据、评论量）
  2. 样本汇总：PSI、好评率、差评率、评论量（可附好/中/差条数）
  3. 趋势要点（用 `/api/dashboard/trend` 的结果；日报可用近若干日，周报用该周或 week 粒度，以现有 `period` 能力为准）
  4. 热点问题（`/api/analysis/focus-points`）
  5. 2–3 条代表性原话，必须带评论 `id`、商品名、情感；优先取该范围内差评或热点相关评论
  6. 预警情况（该日期窗口内是否有预警、对象、指标和阈值；没有就明确写「该窗口无预警记录」）
  7. 底部声明：模拟数据 / AI 生成，不代表真实消费者调查或功效结论

### 2.2 智能问答（`/#/qa`）

只做 4 个可点问题，**不要做自由输入框、不要做多轮**。

| 编号 | 按钮文案 | 取数方式（先查接口，再写说明） |
|---|---|---|
| Q1 | 护肤精华最近差评率多少 | 用品类「护肤精华」或商品「演示护肤精华A」解析出 ID，对默认区间或最近有数区间调 `/api/dashboard/overview`，回答差评率、评论量；再取 2–3 条差评原话 |
| Q2 | 保湿相关有多少条 | `GET /api/search/comments?keyword=保湿&page=1&size=20`，用返回的 `total` 作为条数，再展示 2–3 条原话 |
| Q3 | 11-12 有没有预警 | 查 `/api/alerts/records`，筛选窗口包含 2026-11-12 的记录。若一条都没有，可先调用一次 `POST /api/alerts/scan`（`scanDate=2026-11-12`）再查。有则说明对象、指标、阈值；没有则明确说没有。附相关原话或预警对象下的评论 |
| Q4 | 口红主要槽点是什么 | 用品类「口红」过滤，调 `/api/analysis/focus-points` 与差评检索，列出主要槽点（标签名 + 条数/负向占比）和 2–3 条原话 |

每条回答必须展示：

- 用了哪个接口、什么筛选（日期、品类/商品、关键词）
- 接口返回的数字（绑定展示，不让模型改）
- 2–3 条原话 + 评论 ID（可在 `/#/search` 用同一关键词或 ID 思路回查）
- 一两句 AI 说明（可空，但不能替代数字）

失败时（接口失败、无数据、模型不可用）显示明确失败/无依据，**禁止编数字、禁止编评论 ID**。

---

## 3. 实施步骤（60 分钟）

动手前先备份，例如：

```bash
cd "/Users/hanyongbo/就业项目"
cp -a mvp "mvp-backup-ai-demo-$(date +%Y%m%d-%H%M%S)"
```

若目录是 git 仓库，也可先提交或建临时分支，但不要把密钥提交进去。

### 第 1 步（0–10 分）：启动并核对取数

1. 启动服务，打开看板、分析、搜索、预警，确认数据在。
2. 用 curl 或 Swagger 实测（把返回结构记下来，后续严格按实值展示）：

```bash
# 数据集
curl -s http://localhost:8080/api/demo/dataset
# 全量总览（也可加 startDate/endDate）
curl -s "http://localhost:8080/api/dashboard/overview"
# 11-12 日报总览
curl -s "http://localhost:8080/api/dashboard/overview?startDate=2026-11-12&endDate=2026-11-12"
# 搜索保湿
curl -s "http://localhost:8080/api/search/comments?keyword=%E4%BF%9D%E6%B9%BF&page=1&size=20"
# 预警
curl -s "http://localhost:8080/api/alerts/records?page=1&size=20"
```

3. 从 `/api/dimensions/filters` 或 products/categories 解析「护肤精华」「口红」「演示护肤精华A」的数值 ID，不要猜 ID。

### 第 2 步（10–25 分）：接模型，先打通「取数 → 写说明」

新增最少后端代码，建议包路径：

- `backend/src/main/java/com/xiaomi/eagle/ai/AiProperties.java`
- `backend/src/main/java/com/xiaomi/eagle/ai/AiClient.java`（薄 HTTP 客户端即可）
- `backend/src/main/java/com/xiaomi/eagle/ai/AiDemoService.java`（先取数、再写说明、再校验数字）
- `backend/src/main/java/com/xiaomi/eagle/controller/AiDemoController.java`

**不要为演示搭完整 Tool Calling 平台。** 也不要强行引入 Spring AI（与 Boot 3.5.16 的兼容可能拖垮 1 小时）。用 `RestClient`/`WebClient`/`HttpClient` 调 OpenAI 兼容的 Chat Completions 即可。

环境变量（名称固定，便于交接）：

```bash
export EAGLE_AI_BASE_URL="https://api.example.com/v1"   # 兼容 OpenAI 的 base，含或不含 /v1 以供应商文档为准
export EAGLE_AI_API_KEY="..."                            # 只放环境变量
export EAGLE_AI_MODEL="供应商给出的模型名"
```

可用 `application.yml` 引用环境变量，但不要把真实密钥写进仓库：

```yaml
eagle:
  ai:
    base-url: ${EAGLE_AI_BASE_URL:}
    api-key: ${EAGLE_AI_API_KEY:}
    model: ${EAGLE_AI_MODEL:}
    timeout-ms: 60000
```

启动时带上这些环境变量。密钥缺失或调用失败时，接口返回明确错误（例如 `code != 0` 或业务字段 `status=MODEL_UNAVAILABLE`），前端展示「模型不可用，数字仍以统计接口为准 / 本次无法生成说明」，不得返回假报告或假问答。

提示词要求：只根据给定 JSON 事实写中文说明，禁止输出与 JSON 不一致的数字，禁止编造评论 ID，禁止功效承诺。把 PSI、好评率、差评率、条数、评论 ID 列表作为不可改事实传入。

数字校验：从模型输出中抽取数字，与接口事实比对（允许展示四舍五入到两位的误差）。对不上就采用接口数字并加提示。

### 第 3 步（25–40 分）：报告接口与页面

后端示例（路径可微调，但要挂在 `/api` 下，统一 `ApiResponse`）：

- `POST /api/ai/reports/generate`
- 请求：`{ "type": "DAILY" | "WEEKLY", "date": "2026-11-12" }`
- 处理：校验日期在数据集内 → 组装 MetricQuery → 调 overview / trend / focus-points / comments / alerts.records → 生成结构化 facts → 调模型写各段 narrative → 校验数字 → 返回

建议响应 `data`：

```json
{
  "type": "DAILY",
  "startDate": "2026-11-12",
  "endDate": "2026-11-12",
  "simulated": true,
  "metrics": {
    "totalComments": 0,
    "psi": 0,
    "goodRate": 0,
    "badRate": 0,
    "goodCount": 0,
    "midCount": 0,
    "badCount": 0
  },
  "trend": [],
  "focusPoints": [],
  "quotes": [{ "id": 0, "productTitle": "", "sentimentLabel": "", "content": "" }],
  "alerts": [],
  "narratives": {
    "summary": "",
    "trend": "",
    "focus": "",
    "alert": ""
  },
  "sources": [
    { "api": "GET /api/dashboard/overview", "query": {} }
  ],
  "corrected": false,
  "disclaimer": "本页为模拟数据与 AI 生成说明，不代表真实消费者调查或功效结论。"
}
```

`metrics` 等数字字段必须是接口原值（或与看板相同的展示变换），不要用模型结果覆盖。

前端：新增 `frontend/src/views/ReportDemo.vue`（文件名可自定），在 `frontend/src/router/index.js` 和 `frontend/src/App.vue` 的 `allRoutes` 增加菜单。生成过程加 loading，超时时间要比默认 30 秒更宽（建议 90 秒），避免模型稍慢就失败。

### 第 4 步（40–55 分）：问答接口与页面

- `POST /api/ai/qa/ask`
- 请求：`{ "questionId": "Q1"|"Q2"|"Q3"|"Q4" }`
- 按第 2.2 节取数，再让模型写说明，返回数字、来源、原话。

建议响应 `data`：

```json
{
  "questionId": "Q1",
  "question": "护肤精华最近差评率多少",
  "metrics": {},
  "answerText": "",
  "quotes": [{ "id": 0, "productTitle": "", "sentimentLabel": "", "content": "" }],
  "sources": [{ "api": "", "query": {} }],
  "corrected": false,
  "disclaimer": "模拟数据 / AI 生成"
}
```

前端新增 `frontend/src/views/QaDemo.vue`：四个按钮，点击后展示数字、来源、原话和说明。不要加输入框。

`frontend/src/api/index.js` 增加对应方法，保持现有拦截器风格。

### 第 5 步（55–60 分）：按第 8 节验收并修复明显问题

只改这次引入的文件。不要顺手重构看板或预警。

---

## 4. 前端改动清单

必须改：

- `frontend/src/router/index.js`：增加 `/reports`、`/qa`（Hash 路由）
- `frontend/src/App.vue`：`allRoutes` 增加两项，否则侧栏不会出现
- `frontend/src/api/index.js`
- 两个新 Vue 页面

不要改现有看板/分析/搜索/预警的业务逻辑。样式跟现有页走，不要新引入 UI 库。

---

## 5. 后端改动清单

优先新增上述 `ai` 包和 `AiDemoController`，必要时加很少量配置类。

`pom.xml` 只在确有需要时增加 HTTP 客户端相关依赖；能用 JDK 11+ `HttpClient` 或 Spring 自带 `RestClient` 就不要加新框架。

不要修改：

- 已有统计口径实现
- 美妆导入与 `BeautyDemoGuard` 对采集/调度的限制
- 已登记的演示数据文件
- 把数据源改成 MySQL，或启用 `application-mysql.yml`

日志只记请求 ID、模型名、耗时、错误类型，不记密钥、不记完整评论原文（最多记评论 ID）。

---

## 6. 密钥与启动方式

由执行人或项目负责人在本机导出环境变量后启动，例如：

```bash
export EAGLE_AI_BASE_URL="..."
export EAGLE_AI_API_KEY="..."
export EAGLE_AI_MODEL="..."
cd "/Users/hanyongbo/就业项目/mvp"
./start-local.sh
```

如果改完前端需要重新打进 jar，先 `./build-local.sh` 再启动。开发联调也可用后端 8080 + 前端 `npm run dev`（5173）。

---

## 7. 风险与处理

- 预警列表为空：允许对 2026-11-12 调用一次现有 `/api/alerts/scan`，不要自己实现规则。
- 规则 NLP 词典偏手机：解释评论只用入库标签 + 原话 + 模型说明，不要回放旧手机词典。
- 模型超时：后端超时约 60 秒，前端更宽；失败要可见，不能转圈后给假数据。
- 日期越界：直接拒绝。
- 找不到品类/商品 ID：返回明确错误，不要默默改用全量数据冒充「护肤精华」或「口红」结果。Q2「保湿」是关键词检索，不要求必须有同名标签。

---

## 8. 验收清单（必须真的点一遍）

服务地址按实际为准，生产托管是 http://localhost:8080 。

1. 侧栏能进入「自动报告」「智能问答」，两页都有「模拟数据 / AI 生成」声明。
2. 点生成 2026-11-12 日报：PSI、好评率、差评率、评论量与同一日期筛选下的 `/api/dashboard/overview`（或看板上同一筛选）一致。
3. 再生成周报：日期范围正确且不超出数据集；数字与同一起止日期的 overview 一致。
4. 报告中 2–3 条原话的评论 ID，能在评论搜索或分析明细里对上同一条内容。
5. 点 4 个预置问题：数字与对应接口一致；原话 ID 可回查；Q3 能明确「有」或「没有」预警，不编造。
6. 断开密钥或填错密钥再试一次：页面是失败提示，不出现假数字和假评论。
7. 前端源码、网络响应、本地存储中看不到 API Key。
8. 没有新增邮件、ES、登录、MySQL 切换，也没有改采集写入。

把以上每条的实际结果写进交付说明。失败就写失败原因和复现步骤。

---

## 9. 交付时请回报

- 改动文件列表
- 启动方式和需要的环境变量名（不要写密钥值）
- 上述验收的真实结果
- 已知限制（例如周报与数据集截断后的实际日期）
- 回退方法（如何恢复备份目录）

完成后不要继续扩展功能。
