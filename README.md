# 鹰眼监控系统 · 美妆演示版 MVP


## 架构（V2.1 模块化单体）

`backend` 是唯一在线 Java 部署单元，内部保留商品与权限、Analytics、AI、Report、Notification 模块，模块间走本地接口而不是内部 HTTP。Vue 走 8080 同源入口，前端构建产物由后端 jar 托管。`voicemind-contract` 是共享契约模块；`voicemind-spark-executor` 仍独立运行，由 XXL-JOB 调度。MySQL、Redis、Elasticsearch、RabbitMQ、XXL-JOB Admin 继续作为基础设施。

原 `voicemind-ai / voicemind-analytics / voicemind-report / voicemind-notification / voicemind-gateway` 已回迁并删除，不再有 8081~8085 的内部服务与网关。

```bash
# 生产/联调：MySQL + Redis + RabbitMQ + XXL-JOB，单端口 8080
mvn -B -DskipTests package
./scripts/start-monolith.sh
# 需要 Spark 执行器时
START_SPARK_EXECUTOR=true ./scripts/start-monolith.sh
./scripts/stop-monolith.sh

# 离线全量验收：后端测试 + 前端解析测试 + 前端构建 + 打包
./scripts/verify-monolith.sh
```

详细的部署、参数、验收与回退说明见 [升级交付说明.md](升级交付说明.md)。

当前默认配置为**美妆舆情演示模式**（`eagle.beauty-demo.enabled=true`）。页面展示的是模拟数据，**不是**真实消费者调查或功效结论。

数据已打进工程：`backend/src/main/resources/demo/beauty/`（`01-results.jsonl`、`维度快照.json`、`数据清单.json`）。运行不再依赖外部路径。

## 本机构建与启动（推荐）

在项目根目录 `/Users/hanyongbo/就业项目/mvp`：

```bash
# 前端生产构建 + 后端打包（本机 PATH 无 mvn 时，脚本会用 IntelliJ 自带 Maven）
./build-local.sh

# 使用独立 H2 库 backend/data/eagle-beauty.* ，默认端口 8080
# 不会停止其他进程，也不会清理数据文件
./start-local.sh
```

停止：在前台运行时用 Control+C；后台进程只结束本服务 PID，不要用 `stop-dev.sh`（它会处理占用 8080/5173 的进程，可能影响其他项目）。

本机验收时若系统 `mvn` 不在 PATH，也可：

```bash
export EAGLE_MAVEN="/Applications/IntelliJ IDEA.app/Contents/plugins/maven-plugin/lib/maven3/bin/mvn"
./build-local.sh
./start-local.sh
```

### 访问地址

| 入口 | 地址 |
|---|---|
| 业务页面（Hash 路由） | http://localhost:8080/#/dashboard |
| 品类与商品分析 | http://localhost:8080/#/analysis |
| 评论搜索 | http://localhost:8080/#/search |
| 预警中心 | http://localhost:8080/#/warning |
| 基础配置 | http://localhost:8080/#/admin |
| 存活探针 | http://localhost:8080/api/health |
| 业务就绪探针 | http://localhost:8080/api/readiness |
| 数据集接口 | http://localhost:8080/api/demo/dataset |
| 接口文档 | http://localhost:8080/swagger-ui.html |
| H2 控制台 | http://localhost:8080/h2-console ，JDBC 为 `jdbc:h2:file:./data/eagle-beauty`（须在 `backend` 目录理解相对路径），用户 `sa`，空密码 |

原数码演示库 `backend/data/eagle.mv.db` **不会被删除或覆盖**。美妆模式使用独立文件 `backend/data/eagle-beauty.mv.db`。

### 默认日期与样例扫描

- 数据集区间：2026-10-15 至 2026-11-13（上海时区业务日）。
- 页面默认筛选：数据集最后 30 天。该包恰好 30 天，因此默认范围覆盖全部 5400 条。
- 默认扫描日 `defaultScanDate`：不晚于「上海时区昨天」的最后一天有数日。在 2026-11-13 运行时为 **2026-11-12**。
- 样例：扫描 2026-11-12，商品「演示护肤精华A」当日 30 条、差评 18 条，差评率 60%，达到预设阈值 40% 且样本量 ≥ 20，触发一次预警。重复扫描同一窗口不会新增事件。当天或未来日期会被拒绝。

### 首次导入与失败处理

- 首次启动会读取 classpath `demo/beauty`，校验通过后在同一事务写入，并记录数据集版本（输入文件哈希与数量）。
- 同一已完成版本再次启动：**跳过导入**，评论数量不变。
- 文件缺失、坏引用、非法情感、重复评论 ID 或数量与已完成版本不一致：导入**明确失败**，不自动清库、不留下半包成功状态。请检查资源文件后重试，不要手改未完成的版本记录。
- 采集/调度写入类接口在美妆模式下返回「功能未启用」，不会改写样例。

### 统计口径

```
PSI = (好评 - 差评) / (好评 + 差评) × 100     ← 分母不含中评；分母为 0 时显示 —
好评率 = 好评 / (好评 + 中评 + 差评)
差评率 = 差评 / (好评 + 中评 + 差评)
展示两位小数（四舍五入）；阈值比较用精确交叉相乘，不依赖展示四舍五入。
行业/样本汇总 PSI 按全样本合计，不是各商品 PSI 再平均。
```

---

小米电商鹰眼监控系统最小可运行版本：**采集 → 识别 → 入库 → 聚合 → 展示 → 预警** 全链路闭环。

## 目录

```
mvp/
├── backend/     Spring Boot 3.5 + JDK 17 + H2/MySQL + 本地缓存 + 消息队列
├── frontend/    Vue 3 + Vite + Element Plus + ECharts
├── start-dev.sh 一键启动（开发模式 / --prod 生产模式）
└── stop-dev.sh  停止
```

## 快速开始

## ⚠️ Windows（cmd / PowerShell）请用 `.cmd`，不要用 `.sh`

`.sh` 是 Unix 脚本，**cmd.exe 无法执行**，双击会弹出「选择打开方式」。

| 环境 | 启动 | 停止 | 构建后端 |
|---|---|---|---|
| **Windows cmd / PowerShell** | `start-dev.cmd` | `stop-dev.cmd` | `backend\build.cmd package -DskipTests` |
| Git-Bash / WSL / Linux | `./start-dev.sh` | `./stop-dev.sh` | `cd backend && ./build.sh package -DskipTests` |

`start-dev.cmd` 会自动完成：
1. 清理残留的鹰眼 JVM，以及占用 8080 / 5173 的旧进程与 Docker 容器
   （先 `docker stop` 发布端口的容器并打印恢复命令；Docker/系统进程只提示、不强杀）
2. 后端 jar 不存在时自动构建（调用 `backend\build.cmd`）
3. 启动后端（8080）与前端（5173），日志写入 `logs\`
4. 就绪判定带**身份校验**，防止端口被其他项目占用时误报成功：
   - 后端：HTTP 200 且 `Content-Type` 为 `application/json`
   - 前端：页面包含 `/src/main.js`
   通过后自动打开浏览器（打开的就是鹰眼页面）
   > 本机的链策采购（`G:\Employment_Project\OpenS2P`）同样用 8080（Docker 前端）
   > 和 5173（Vite），两个项目同时开时由本脚本负责回收端口；校验不过会报错并列出占用者。

> 说明：`.cmd` 文件为 **UTF-8（无 BOM）+ CRLF** 编码。若用文本编辑器改过，
> 请确保保存为 CRLF，否则 cmd.exe 会解析错乱（行尾必须是 `\r\n`）。


```bash
# 开发模式：后端 8080 + 前端 5173（Vite 代理 /api）
./start-dev.sh

# 生产模式：构建前端并由后端 jar 一起托管，访问 8080
./start-dev.sh --prod
```

注意：上述 start-dev 脚本面向旧的开发模式。当前默认 application.yml 已开启美妆演示、关闭 seed 与自动扫描，请优先使用本文开头的 `build-local.sh` / `start-local.sh`。

## 手工启动

```bash
# 后端
cd backend && ./build.sh -B package -DskipTests
D:/java/jdk-17.0.12/bin/java.exe -Dfile.encoding=UTF-8 -jar target/eagle-mvp-1.0.0.jar

# 前端
cd frontend && npm install && npm run dev
```

## 入口

| 入口 | 地址 |
|---|---|
| 平台（前端） | http://localhost:5173 （开发） / http://localhost:8080 （生产托管） |
| 接口文档 | http://localhost:8080/swagger-ui.html |
| H2 控制台 | http://localhost:8080/h2-console （旧库 JDBC `jdbc:h2:file:./data/eagle`；美妆演示库为 `jdbc:h2:file:./data/eagle-beauty`，用户 `sa`，空密码） |

## 核心口径

```
情感指数 PSI = (好评数 - 差评数) / (好评数 + 差评数) × 100%    ← 分母不含中评
好评率 = 好评数 / (好评 + 中评 + 差评)
差评率 = 差评数 / (好评 + 中评 + 差评)
```

## 文档

| 文档 | 位置 |
|---|---|
| 项目分析与技术选型（含 Java vs Python 结论） | `../docs/01-项目分析与技术选型.md` |
| MVP 使用手册 | `../docs/02-MVP-使用手册.md` |
| 技术栈与开发流程 | `../docs/03-项目技术栈与开发流程.md` |
| AI 赋能模块划分（md / html） | `../docs/04-AI赋能模块划分.md` / `.html` |
| 团队底层代码规范与 6 人任务分工 | `../docs/05-团队底层代码与任务分工.md` |

## Nacos 提示词与 AI 参数管理（默认关闭）

默认 `eagle.nacos.enabled=false`：不创建 Nacos 客户端、不连任何远端，行为与未接入时完全一致。
启用后，两份 YAML 经严格校验后以**原子快照**方式生效；请求开始时固定快照，运行中的请求不会被新配置影响。

### 环境变量

| 变量 | 默认 | 说明 |
|---|---|---|
| `EAGLE_NACOS_ENABLED` | `false` | 只有 `true` 才创建客户端 |
| `EAGLE_NACOS_SERVER_ADDR` | 空 | 启用时必填，如 `127.0.0.1:8848` |
| `EAGLE_NACOS_NAMESPACE` | 空 | 启用时必填，必须是**专用 Namespace ID**（不是显示名，不要填别的项目空间） |
| `EAGLE_NACOS_GROUP` | `EAGLE_AI` | 配置分组 |
| `EAGLE_NACOS_PROMPTS_DATA_ID` | `eagle-ai-prompts.yaml` | 提示词文档 |
| `EAGLE_NACOS_RUNTIME_DATA_ID` | `eagle-ai-runtime.yaml` | 运行参数文档 |
| `EAGLE_NACOS_USERNAME` / `EAGLE_NACOS_PASSWORD` | 空 | 只从环境变量读，应用账号只读即可 |
| `EAGLE_NACOS_FETCH_TIMEOUT_MS` | `2000` | 单份配置拉取超时（500～5000） |

模型密钥仍走 `EAGLE_AI_API_KEY` 等原有变量，**不进 Nacos**。

### 远端文件

示例在 `backend/src/main/resources/nacos-examples/`：
`eagle-ai-prompts.yaml`（agent/analysis 的 role/guidance/examples）与 `eagle-ai-runtime.yaml`（provider、agentEnabled、model、temperature、maxOutputTokens、预算、次数、历史长度）。

发布/回滚、状态码、故障降级与硬边界见 `docs/ai-nacos/publish-and-rollback.md`。

### 状态与排障

`GET /api/platform/status` → `ai.config`：`enabled`、`group`、两个 Data ID、`effectiveConfigVersion`、声明版本、内容哈希、来源（`LOCAL`/`NACOS_CLIENT`）、`connectionStatus`（`UNKNOWN`/`UP`/`DOWN`/`LOCAL_BOOTSTRAP_INVALID`）、`lastAppliedAt`、`lastRejectedReason`。不返回地址、凭据或提示词正文。

关闭回到本地：设 `EAGLE_NACOS_ENABLED=false` 重启，使用 `resources/ai/config/default-prompts.yaml` 与本地 `AiProperties`。

### 不支持的热更新

服务注册/服务发现、Spring Cloud 改造、数据库地址、线程池（并发/队列/排队时间）、CORS、动作手册、告警规则、模型 `baseUrl`/`endpointPath`、`engineVersion`、独立配置管理页面与写配置接口，均保持现状或本地启动配置。

## 路由智能体（默认关闭）

自然语言问答前多了一个只做"需求解析"的路由 Agent：它**没有工具**、只发一次模型请求，把问题整理成任务单（任务类型、商品/品类/全盘、一个连续日期窗），由 Java 校验后再交给原来的分析 Agent 执行只读工具。默认 `eagle.ai.routing.enabled=false`，关闭时原有问答行为逐字不变。

### 开关与环境变量

| 变量 | 默认 | 说明 |
|---|---|---|
| `EAGLE_AI_ROUTING_ENABLED` | `false` | 只有 `true` 才启用路由链路 |
| `EAGLE_AI_ROUTING_BUDGET_MS` | `4000` | 路由子预算；**不叠加**到 20s 模型 / 25s 整次上限 |

路由与分析共用同一份配置快照、同一个 `AiRunContext`：不重新抢并发名额、不重建截止时间、不另给 4 次模型 / 3 次工具额度。

### 能力边界（首版）

- 支持：总览、单品状态、趋势、差评原因、预警跟进、排行、行动建议；一句话最多 3 个任务，保留顺序，同范围重复任务去重。
- 范围：一个明确商品、或一个品类、或全盘；一个连续日期窗（ISO 日期、单日、区间、今天/昨天、最近 7 天、本周=周一到业务基准日）。
- **不支持**：两个具体商品的对比、跨品类/跨窗口对比、任意计算、下架/退款/发邮件等业务操作。这类问题会返回说明或追问，不会偷偷只取第一个。
- 模型关闭 / 无 Key / 路由失败：退回规则任务单（同一校验器），规则也说不清就追问；不会退回旧的"只挑一个意图"链路上静默漏任务。
- 查到了工具但模型没覆盖的任务会标 `NOT_COMPLETED`，整体 `PARTIAL` 并在回答里列出未完成项；`NO_DATA` 是有效查询，不算失败。

### 提示词位置

路由提示词固定为类路径资源 `backend/src/main/resources/ai/routing/router-v1.txt`（版本 `router-v1` + SHA-256 记录在运行详情里），**不进 Nacos、不复用 `agent.role`**：Nacos 的 agent 提示词要求"必须调工具、每句带证据占位符"，与无工具路由直接冲突。现有 Nacos 两份文档 schema 未扩大。

### 回退

1. 设 `EAGLE_AI_ROUTING_ENABLED=false` 重启隔离实例即可回到旧行为；不需要删数据或改历史。
2. 历史里已有 `route` 字段的消息仍能正常显示（前端对缺失字段做了兼容）。
3. 排查顺序：`GET /api/ai/runs` 看 `routeDecision` / `routeCoverage` / `routeSource` / `routerVersion`；`docs/ai-router/verification.md` 记录本次实测与已知限制。

### 澄清闭环

缺商品/时间时返回 `NEEDS_CLARIFICATION`（`completed` 事件，不是 `error`），待补信息存在会话消息里（复用 `answer_json`），TTL 15 分钟；同一会话补一句"精华A"即可继续，刷新或进程重启后仍能恢复；换数据集或路由版本变化会要求重新确认。
