# 美妆 MVP · 平台接入续作实施文档

面向编码 AI：请在**当前已落地的最小架子上继续实现**，不要新建工程，不要推倒 `platform` 包重写。确认前先读本文和现有代码，改文件前先备份整个项目（排除 `node_modules`、`backend/target`、`logs`）。

本文只覆盖「平台接入还没做完的部分」。数据起伏重分布、首页 AI 要点轮播是另一份已经交付的文档，**不要在本次混进那两件事**。

---

## 1. 目标

在现有美妆 MVP 上，让看板统计可以按开关改读已导入的清洗库 `eagle_beauty_demo`，并补齐 Python AI 服务的最小可运行实现，接到已经预留的 HTTP 合同。

前端路由和现有 `/api/dashboard/*`、`/api/search/*`、`/api/ai/*` 的请求/响应形状保持不变。统计数字仍由后端算，AI 只解释 `facts`，不得重算指标。

---

## 2. 已经完成、不要重做

本机当前仓库就是原来的美妆 MVP，Maven 坐标 / 启动名仍是 `eagle-mvp`，没有在 IDEA 里另建工程。后端包已新增：

`backend/src/main/java/com/xiaomi/eagle/platform/`

其中已有并已验收：

| 文件 | 作用 |
| --- | --- |
| `PlatformProperties.java` | `eagle.platform.*` 配置 |
| `cleaned/CleanedDataPort.java` | 清洗库端口（目前只有探测） |
| `cleaned/MysqlCleanedDataPort.java` | 按需 JDBC 探测，不是第二套 Spring 主数据源 |
| `cleaned/CleanedDbStatus.java` | 探测结果 |
| `ai/AiAnalyzerPort.java` | 分析端口 |
| `ai/AnalyzeRequest.java` / `AnalyzeResponse.java` | 与 Python 共用的 JSON 合同 |
| `ai/LocalAiAnalyzerAdapter.java` | `provider=local` 时返回 STUB，不打模型 |
| `ai/PythonAiAnalyzerClient.java` | 调用 `POST {python-base-url}/v1/analyze`，失败返回 UNAVAILABLE |
| `ai/PlatformAiFacade.java` | 按配置路由 local / python |
| `PlatformController.java` | 新接口，不替换旧接口 |

配置已写在 `backend/src/main/resources/application.yml` 的 `eagle.platform` 下。主数据源仍然是 H2 `./data/eagle-beauty`，`ddl-auto=update`，`beauty-demo.enabled=true`。

已验收（2026-11-13，服务重启后）：

- `GET /api/platform/status`、`GET /api/platform/cleaned/summary`：`cleanedDb.connected=true`，库名 `eagle_beauty_demo`，content 5400、product 6、category 3
- `POST /api/platform/ai/analyze`：`provider=local`，`status=STUB`
- 现有看板接口仍可用；主库仍是 H2，演示数据 5400 条被识别为已导入、未重复导入

配套短说明：`docs/美妆MVP-平台最小接入说明.md`。改这批代码前的备份目录：同级 `mvp-backup-platform-20261113`。

---

## 3. 本次要补的缺口

最小架子只做了「连得上、接口在、Python 客户端已预留」。还缺下面三块，请按顺序做，做完一块验收一块。

### P0-A. 清洗库只读统计（接进现有看板接口）

`eagle_beauty_demo` 是正式契约库，**不是** MVP 的 H2 表结构，不能把 JPA 实体直接切到 MySQL。

清洗库里有、适合做看板数字的是：

- `product`：6 个商品，如 `beauty-demo-0-a` / 演示护肤精华A
- `category`：护肤精华、粉底液、口红
- `product_psi_acc`：按日、按 SKU、按 channel 的正/中/负计数和 PSI
- `alert_rule`：已有「护肤精华A最近一天差评率达到 40%」，`min_sample=20`，`bad_rate_threshold=40`

硬规则：

1. 查 `product_psi_acc` **必须带 `channel = 'ALL'`**。库里同时有 `ALL` 和 `OWN` 两套相同数字，加在一起会翻倍（错成 8042 / 1080 / 1678）。只取 `ALL` 时全区间应是好评 4021、中评 540、差评 839，合计 5400，PSI 约 65.47。
2. PSI 口径与现有 MVP 一致：`(好评 - 差评) / (好评 + 差评) × 100`，分母不含中评。优先用自己按这个公式从三个计数现场算，再用表里的 `psi` 字段交叉校验。
3. 差评率 = 差评 / (好评 + 中评 + 差评) × 100。
4. 时间窗按 `stat_date`（日期）过滤，对应评论的 `published_at` 所在日。
5. SKU 展示名用 `product.name`（如「演示护肤精华A」），过滤和关联用 `product.id` / `product_psi_acc.sku_id`（如 `beauty-demo-0-a`）。现有 H2 演示里对外常用中文 SKU 名，**开关切到清洗库后，对外字段仍要返回同一套中文名**，不要把 `beauty-demo-0-a` 直接丢到前端当 sku。
6. 本次不要把 MySQL 设成 Spring 主数据源，不要改 H2 的 `ddl-auto`，不要往 `eagle_beauty_demo` 写数据。继续用按需 JDBC / 独立 `JdbcTemplate`（非 @Primary）读取。

建议扩展 `CleanedDataPort`（或并列一个 `CleanedStatsPort`，不要拆到新项目）：

- `overview(startDate, endDate, skuId或中文名, categoryId或中文名)`
- `dailyTrend(startDate, endDate, 过滤条件)`
- `skuRanking(startDate, endDate, 过滤条件)`

实现：对 `product_psi_acc` 按日期、SKU 汇总 `positive_count` / `neutral_count` / `negative_count`，再算 PSI 和差评率。

在现有 `StatisticsService`（或它的调用处）加开关，例如：

```yaml
eagle:
  platform:
    cleaned-db:
      stats-source: h2    # h2 | mysql
```

默认必须是 `h2`，保证现有演示不被悄悄改口径。只有显式设为 `mysql` 时，`GET /api/dashboard/overview`、`/trend`、`/ranking` 改走清洗库端口。开关无效或 MySQL 读失败时，接口要返回明确业务错误，**禁止静默退回另一套数字**，也禁止用模拟数顶上。

验收数字（`stats-source=mysql` 且 `channel=ALL`，全区间 2026-10-15～2026-11-13）：

- 合计 5400，好评 4021，中评 540，差评 839，PSI 约 65.47，好评率约 74.46%，差评率约 15.54%
- 演示护肤精华A（`beauty-demo-0-a`）在 2026-11-12：好评 9、中评 3、差评 18，差评率 60%，PSI 约 -33.33，样本量 30

### P0-B. 评论正文、标签、搜索、AI 引文先不要切库

`content` 表只有元数据（id、channel、sku_id、published_at、quality_level、analysis_status、stats_eligible 等），**没有评论正文、没有情感字段、没有每条评论的标签**。`tag_info` 只是标签树，`dimension_snapshot.payload` 是维表快照，不是按条结果。

因此本次 **不要** 把 `/api/search/comments`、分析页焦点标签、AI 简报里的原话引用改成读 MySQL。这些仍走现有 H2 / jsonl。文档里写清楚：评论级数据仍在 MVP 演示库；正式契约的正文若在 Mongo/ES，本机尚未导入，本次不做。

不要为了「切库完整」去编造评论，或用 Downloads「美妆版」生成器覆盖 classpath 里的 `demo/beauty/01-results.jsonl`。

### P0-C. Python AI 最小服务，接到已有端口

Java 侧 `PythonAiAnalyzerClient` 已经会请求：

- `GET {EAGLE_PYTHON_AI_BASE_URL}/health`
- `POST {EAGLE_PYTHON_AI_BASE_URL}/v1/analyze`（默认 `http://127.0.0.1:8100`）

请在仓库里补一个最小 FastAPI（或标准库 HTTP 也行，推荐 FastAPI）实现，例如 `python-ai/app.py` 或 `scripts/python_ai_service.py`，附 `requirements.txt`（尽量少依赖）和启动说明。

请求（与 `AnalyzeRequest` 一致）：

```json
{
  "taskType": "INSIGHT",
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

响应必须是：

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

硬约束：

- 不得根据 `facts` 做加减乘除得到新数字；比较时直接引用 `facts` 里已有数值
- `facts` 缺失时 `status` 用 `NO_DATA` 或明确说明「没有依据」，禁止编故事
- 本轮 Python 服务可以先做规则模板（用 facts 拼接 3 条要点），**不必**真正接大模型；但要留出稍后替换为模型调用的函数位置
- 服务没启动时，Java 已有逻辑应返回 `status=UNAVAILABLE`，且不能把现有 `/api/ai` 搞挂
- 密钥若以后要接模型，只走环境变量，不写进仓库，不打到日志和接口里

启动 Java 时：

```bash
export EAGLE_PLATFORM_AI_PROVIDER=python
export EAGLE_PYTHON_AI_BASE_URL=http://127.0.0.1:8100
```

现有 `/api/ai`（GET 只读缓存、POST 才生成、refresh 规则）默认先不要改接线。先保证 `POST /api/platform/ai/analyze` 在 Python 起来后返回 `provider=python` 且 `status=OK`。如果还有时间，再增加一个**显式开关**，让 `AiDemoService` 在生成说明时走 `AiAnalyzerPort`；无开关时行为必须与现在完全一致。不要让首页 GET 报告重新打模型。

---

## 4. P1（有时间再做，先不要挡 P0）

- 预警扫描可改用 `product_psi_acc` + `alert_rule` 计算护肤精华A在 2026-11-11/12/13 的差评率预警，但对外 `/api/alerts/*` 形状不变；做之前先核对现有 H2 预警记录，避免双写或状态错乱
- 给 `GET /api/platform/status` 补上 `stats-source` 当前值，以及 Python `/health` 是否可达（客户端里已有 `reachable()`）
- 按需 JDBC 已避免启动失败；若改为常驻连接池，必须设置失败不阻断应用启动，且不能抢 H2 的 @Primary DataSource

---

## 5. 明确不要做

- 不要新建仓库或 IDEA 工程，就在当前 `eagle-mvp` 里改
- 不要把主数据源从 H2 换成 MySQL，不要把 `application-mysql.yml` 里那个旧的 `eagle` 库拿来用（目标库是 `eagle_beauty_demo`）
- 不要引入 TiDB、ES、Mongo、消息队列
- 不要做登录、邮件外发、自由输入多轮对话、流式、导出
- 不要把密码、密钥写进 `application.yml` 或任何会入库的文件；继续用 `EAGLE_PLATFORM_DB_PASSWORD`、`EAGLE_PYTHON_AI_BASE_URL`、已有的 `EAGLE_AI_*`
- 不要使用 `./stop-dev.sh` 停服务
- 不要用 Downloads「美妆版」里的生成器覆盖 `backend/src/main/resources/demo/beauty/`
- 不要往 `eagle_beauty_demo` 写入或删改数据
- 不要为了切库编造评论正文
- 默认不要改前端；接口形状不变就不用动 Vue

---

## 6. 实现时的工程约束

- 语言和注释用中文说明关键分支；代码风格跟现有包一致（Spring Boot 3.5.16、JDK 17、Lombok、统一 `{code,message,data}`，成功 `code===0`）
- 只改后端时，不要跑会执行 `npm ci` 的 `./build-local.sh`。在 `backend` 目录用 Maven `package -DskipTests`。本机若 `mvn` 不在 PATH，使用：

  `EAGLE_MAVEN="/Applications/IntelliJ IDEA.app/Contents/plugins/maven-plugin/lib/maven3/bin/mvn"`

- 重启用现有 `./start-local.sh`（端口 8080），启动前注入 `EAGLE_PLATFORM_DB_PASSWORD`，不要把密码写进脚本或打到日志
- 改完后用接口验收，不要只看编译通过

---

## 7. 验收清单

1. 默认 `stats-source=h2` 时，现有首页、看板、搜索、`GET /api/ai/reports` 行为与改前一致。
2. `stats-source=mysql` 时：
   - 全区间 overview 为 5400 / 4021 / 540 / 839 / PSI≈65.47
   - trend 按日能看出各 SKU 汇总，且未把 ALL、OWN 加在一起
   - 精华A 在 2026-11-12 的单日差评率 60%、PSI 约 -33.33
   - `/api/search/comments` 仍能返回评论正文（来自 H2）
3. `GET /api/platform/status` 仍能显示清洗库已连接。
4. Python 服务未启动：`EAGLE_PLATFORM_AI_PROVIDER=python` 时，`POST /api/platform/ai/analyze` 返回 `UNAVAILABLE`，现有页面不崩。
5. Python 服务启动后：同一接口返回 `provider=python`、`status=OK`，`headline`/`points` 只使用请求里 `facts` 出现过的数字。
6. 密钥和数据库密码未出现在代码仓库、日志和接口响应中。

---

## 8. 给接手 AI 的开工步骤

1. 备份当前项目（排除 `node_modules`、`backend/target`、`logs`）。
2. 阅读 `com.xiaomi.eagle.platform` 全部现有类、`StatisticsService`、`DashboardController`、`application.yml` 中 `eagle.platform` 段。
3. 先实现 P0-A 的只读统计端口和开关，用第 7 节数字验收。
4. 再实现 P0-C 的 Python 最小服务，用 `/api/platform/ai/analyze` 验收。
5. 不要开始 P1，直到 P0 验收通过，并在回报里写清：改了哪些文件、默认开关是什么、用了哪几条接口、数字是否与本文一致。
