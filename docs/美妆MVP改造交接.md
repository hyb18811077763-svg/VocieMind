# 美妆 MVP 改造交接

> 本文由执行方填写，供项目经理独立验收。本文只记录自测事实，**不宣布验收通过**。
>
> 填写时间：2026-11-13 11:12（Asia/Shanghai）

## 1. 改造摘要

在现有 Spring Boot + JPA + H2 + Vue 3 + ECharts 单后端工程上，落地美妆演示版：启动时从 classpath 读取已纳入工程的模拟数据包，导入独立 H2 库，统一统计口径，将页面收成五个业务入口，并接通「指定完整日扫描 → 站内查看 → 填写跟进 → 完成处理」闭环。不另起系统、不拆服务、不切换 MyBatis、不把前端整体迁到 TypeScript，也未新增 MySQL/Mongo/ES/消息中间件/爬虫/大数据/NLP，以及登录权限、邮件短信、复杂工单。

- 数据集版本（运行时）：`beauty-demo-snapshot-v1/dd993710638d`
- 数据来源：原「鹰眼演示数据/美妆版/模拟数据导入包」已复制为
  `backend/src/main/resources/demo/beauty/{01-results.jsonl,维度快照.json,数据清单.json}`
- 来源映射：`(entityType, sourceId)` 唯一对应本地数值主键；评论以 `commentId` 作为 `platformCommentId`（模拟来源 ID）。情感映射 POSITIVE→好评(1)、NEUTRAL→中评(0)、NEGATIVE→差评(-1)。渠道 OWN 展示为「内部模拟渠道」。缺失价格/评分保持空并显示「—」。
- 独立库：`backend/data/eagle-beauty.mv.db`（相对 `backend` 工作目录）。原库 `backend/data/eagle.mv.db` 仍在，未删除、未覆盖。
- 配置要点：`eagle.beauty-demo.enabled=true`，`eagle.seed.enabled=false`，预警自动扫描关闭（`alert.scan-interval-ms=-1`，`auto-scan=false`）。

## 2. 备份

| 项 | 值 |
|---|---|
| 备份文件 | `/Users/hanyongbo/就业项目/备份/mvp-美妆MVP改造前-20261113-104831.tgz` |
| 大小 | 约 60MB，195 个文件 |
| 说明 | 动手前打包；排除 `node_modules`、`target`、`dist`、`.vite`、`.DS_Store`；未覆盖已有备份；含原 H2 `backend/data/eagle.mv.db` 与计划书 |

## 3. 构建 / 启动 / 访问

本机 JDK 17.0.20.1，Node v24.x。系统 PATH 无 `mvn`，使用 IntelliJ 自带 Maven：

`/Applications/IntelliJ IDEA.app/Contents/plugins/maven-plugin/lib/maven3/bin/mvn`

也可设置 `EAGLE_MAVEN` 后直接跑脚本。

```bash
cd /Users/hanyongbo/就业项目/mvp
./build-local.sh          # 前端 npm ci + npm run build，再 backend mvn package
./start-local.sh          # 在 backend 目录启动 jar，默认 8080，不杀其他进程
```

分步命令（本次实际执行）：

```bash
cd frontend && node --test tests/*.mjs test/*.mjs    # 5 passed
cd frontend && npm run build                         # 成功，约 3.4s
cd backend && "$EAGLE_MAVEN" -B test                 # 23 tests, 0 failure
cd backend && "$EAGLE_MAVEN" -B package              # BUILD SUCCESS，生成 71M jar
# 修订前端后再次：npm run build && mvn -B package -DskipTests
./start-local.sh
```

访问（Hash 路由）：

- 页面：http://localhost:8080/#/dashboard 、`/#/analysis`、`/#/search`、`/#/warning`、`/#/admin`
- 数据集：http://localhost:8080/api/demo/dataset
- Swagger：http://localhost:8080/swagger-ui.html
- H2：http://localhost:8080/h2-console ，JDBC `jdbc:h2:file:./data/eagle-beauty`（在 `backend` 目录下解读）

### 当前运行状态（留给验收人）

- 服务：**仍在运行**
- 端口：8080
- PID：14206（Java 进程，jar=`backend/target/eagle-mvp-1.0.0.jar`）
- 启动目录：`/Users/hanyongbo/就业项目/mvp/backend`
- 日志：`docs/evidence-beauty-mvp/runtime-restart.log`（当前这次为重启后进程；首次导入日志在 `runtime.log`）
- 停止建议：只结束 PID 14206，或在该进程前台用 Control+C。请勿用 `stop-dev.sh`，以免误停占用 8080/5173 的其他进程。

首次导入日志（`runtime.log`，Asia/Shanghai）：

`2026-11-13T11:04:17.080+08:00 美妆演示数据导入完成：评论=5400，商品=6，品类=3，标签=74，区间=2026-10-15~2026-11-13`

重启日志（`runtime-restart.log`）：

`2026-11-13T11:09:49.029+08:00 美妆演示数据集已导入，版本=beauty-demo-snapshot-v1/dd993710638d，评论=5400，跳过重复导入`

重启后 `GET /api/demo/dataset` 仍为 5400/6/3/74，已处理预警仍为 RESOLVED，未追加数据。

## 4. 测试与证据位置

全部证据在 `docs/evidence-beauty-mvp/`：

| 证据 | 说明 |
|---|---|
| `backend-test.log` | `mvn -B test`，Tests run: 23，Failures: 0，BUILD SUCCESS，2026-11-13T11:03:39+08:00 |
| `backend-package.log` | 含测试的 `mvn -B package`，同样 23/0，BUILD SUCCESS，2026-11-13T11:04:07+08:00，产出 `backend/target/eagle-mvp-1.0.0.jar` |
| `frontend-unit-test.log` | `node --test`，5 passed（含 `test/display.test.mjs` 空值显示为 —） |
| `frontend-build.log` | `vite build` 成功 |
| `api-check.json` | 数据集、看板、搜索、扫描/拒扫、采集禁用、品类商品渠道 |
| `alert-handle.json` | 缺说明校验、NEW→PROCESSING、陈旧版本 409、PROCESSING→RESOLVED、历史轨迹 |
| `export-full-meta.txt` | CSV 全量 5400 行；关键词「保湿」200 行；差评 839 行（同筛选与搜索/看板一致） |
| `runtime.log` / `runtime-restart.log` | 首次导入与重启跳过 |
| `01-dashboard.png` 等 | 浏览器截图（见第 6 节） |
| `browser-notes.json` / `browser-notes-2.json` | 截图当时的页面文本摘录 |

## 5. 计划第 8 节清单（逐条）

判定仅三种：**通过** / **失败** / **未执行**。括号内是证据与保留说明，不是第二种结论。

1. 5400 评论、6 商品、3 品类、74 标签，只有护肤精华/粉底液/口红。  
   **通过** — 导入日志、`/api/demo/dataset`、`/api/dimensions/categories` 仅为这三品类，商品 6 个「演示*」。

2. 好评 4021、中评 540、差评 839；字段与来源抽样对应。  
   **通过** — 看板与搜索口径一致为上述三数；抽样评论带「【模拟评论】」及来源商品名，情感标签与 POSITIVE/NEUTRAL/NEGATIVE 映射一致（导入测试 + 页面/接口）。

3. 首次导入成功；重启数量不变；缺文件/坏引用/非法情感导入明确失败且不留半包。  
   **通过** — 真实 JAR 首次导入与重启幂等已验证；失败路径由 `BeautyImportValidationTest`（非法情感、缺失维度引用、重复 commentId）覆盖，测试通过。未在真实库上故意破坏资源文件做破坏性演练。

4. 原数据库未删除；页面不混入原数码/其他行业数据。  
   **通过** — `backend/data/eagle.mv.db` 仍在（约 6.1M，mtime 2026-11-10）；页面与接口均为美妆模拟品牌/商品，横幅写明「美妆模拟数据，非真实消费者调查或功效结论」。

5. UTC 到上海业务日正确，默认筛选覆盖输入数据，后来日期运行仍能演示。  
   **通过** — 区间 2026-10-15～2026-11-13；默认筛选即该 30 天，覆盖 5400 条；2026-11-13 运行时 `defaultScanDate=2026-11-12`。数据包本身含到 11-13 的数据，日期再往后默认窗口仍覆盖全集。

6. 18 好 / 6 中 / 6 差时 T=30、PSI=50、好评率 60、差评率 20。  
   **通过** — `MetricsTest.standardSample` 断言通过。

7. 零数据/全中评 PSI 为空；趋势空桶、跨 SKU 汇总正确。  
   **通过** — `MetricsTest.zeroDenominatorIsNull`、`BeautyAlertAndDimensionTest.trendFillsEmptyBucketsAndCrossSkuPsi` 通过。页面说明空桶与「—」。

8. 同筛选统计 total=搜索 total=CSV 条数；关键词/情感/标签真实生效。  
   **通过** — 默认范围看板 5400 = 搜索 5400 = `GET /api/analysis/export/comments` 5400 行；关键词「保湿」搜索与 CSV 均为 200；`sentiment=-1` 搜索与 CSV 均为 839。标签筛选由查询构造与分析页聚焦点下钻使用，集成测试覆盖模块/叶标签。浏览器里关键词输入截图未稳定捕获，以接口和 CSV 为准。

9. 多叶同模块根评论只计 1，跨模块正常，负向标签不由整句情感冒充。  
   **通过** — `moduleDedupAndLeafPolarity` 测试通过；分析页有对应口径说明。

10. 基础配置关联校验、标签无环、被引用记录删除保护。  
    **通过** — `dimensionDeleteAndTagLock` 测试通过；配置页文案写明「被评论或规则引用的记录禁止直接删除；已引用标签仅允许改名称」。

11. 扫描 2026-11-12，护肤精华 A 30 条 / 18 差评 = 60%，阈值 40 触发一次。  
    **通过** — `POST /api/alerts/scan {"scanDate":"2026-11-12"}` 首次 created=1, existing=0；记录快照 good=9, mid=3, bad=18, total=30, metricValue=60.0, threshold=40.000, minSample=20。

12. 阈值 60 触发、60.001 不触发；minSample 31 不触发。  
    **通过** — `MetricsTest.crossMultiplyBoundary` 与 `BeautyAlertAndDimensionTest.scanBoundariesAndDedup` 通过（真实库未改预设 40% 规则再扫一遍这些边界）。

13. 重复扫描不新增相同事件；当天/未来完整窗口被拒绝。  
    **通过** — 二次扫描 created=0, existing=1；`2026-11-13`、`2026-11-20` 返回 400，文案为只能扫描上海时区已结束的完整日。

14. NEW→PROCESSING→RESOLVED、驳回、说明及负责人校验；刷新保留历史。  
    **通过（主路径）** — 在线用与页面相同的 `POST /api/cases/{id}/transition`：缺说明 400；验收员跟进 NEW→PROCESSING（version 0→1）；再 RESOLVED（version 2）；详情含两条历史。重启后记录仍为 RESOLVED。驳回（DISMISSED）与「过期版本驳回」由 `handlingVersionAndHistory` 覆盖，**未在当前这条已解决的在线记录上再走一遍驳回**。

15. 陈旧 expectedVersion 与并发更新 409，非法状态迁移失败且无历史脏写。  
    **通过** — 在线用 version=0 再提交 RESOLVED，HTTP 409「记录已被其他操作更新，请刷新后重试」；其余非法迁移由集成测试覆盖。

16. 采集/清洗入口退出、旧处理 API 不可触发、自动任务不改变样例。  
    **通过** — 主菜单无采集/清洗/调度；旧路由重定向到看板或分析。`POST /api/collect/tasks/1/execute`、`POST /api/schedule/cron/1/run` 返回 400「该功能在美妆演示模式未启用」。自动扫描已关。限制：`/api/alerts/records/{id}/handle` 旧接口仍存在，但必须带 `expectedVersion` 且走同一套状态机，不能无版本直接改状态。`IndexConsumer` 仍会启动，队列空则空转，未见改写样例。

17. 后端测试和 package 成功、前端生产构建成功，真实 JAR 启动并访问业务。  
    **通过** — 见第 3、4 节。修订搜索页比率小数位后，再次前端构建并以 `-DskipTests` 重新打包（测试已在前一次 package 全绿），用新 jar 重启后页面好评率/差评率为 74.46% / 15.54%，与看板一致。

18. 浏览器走通「看板→商品分析→评论原因→扫描预警→跟进完成」，检查空/错/加载状态。  
    **通过（主路径页面） / 部分未执行** — 已用本机 Chrome headless 打开并截图：看板、品类与商品分析、评论搜索、预警列表、预警详情（含 11-12 快照与 NEW→PROCESSING→RESOLVED 轨迹）、基础配置。扫描与跟进是在同一次运行中先通过接口走完，浏览器复核的是完成后的列表与历史，**没有在截图中再点一次「扫描」和「确认并处理」**（当时该条已是已解决）。空数据页、接口报错页、加载闪屏 **未专门截图，视为未执行**。

## 6. 浏览器操作与截图

工具：本机 Google Chrome + puppeteer-core（安装在 `/tmp/beauty-browser-e2e`，未写入本项目依赖）。视口 1440×900。

| 文件 | 内容 |
|---|---|
| `01-dashboard.png` | 美妆舆情看板，5400 / 4021/540/839，PSI 65.47，默认日期，模拟数据横幅 |
| `02-analysis.png` | 六商品排行、模块占比/聚焦点、评论下钻 5400，价格/评分为 — |
| `03-search.png` | 搜索页 5400，好评率 74.46%，差评率 15.54%，渠道「内部模拟渠道」 |
| `03b-search-keyword.png` | 计划中的「保湿」关键词截图，**未稳定生成**（接口与 CSV 已核对 200 条） |
| `04-warning.png` | 预警中心，护肤精华 A，60.0% / 阈值 40%，状态已解决 |
| `04b-warning-detail.png` | 事实快照、规则快照、处理轨迹两条 |
| `05-admin.png` | 基础配置，版本与 5400/6/3/74，演示美妆公司 |
| `99-error.png` | 第一次脚本在配置页等待文案超时留下的页面，内容实际是配置页，不是运行错误 |

## 7. 实际修改文件（相对项目根）

### 新增

- `backend/src/main/java/com/xiaomi/eagle/common/Metrics.java`
- `backend/src/main/java/com/xiaomi/eagle/config/BeautyDemoProperties.java`
- `backend/src/main/java/com/xiaomi/eagle/controller/DemoDatasetController.java`
- `backend/src/main/java/com/xiaomi/eagle/entity/DatasetVersion.java`
- `backend/src/main/java/com/xiaomi/eagle/entity/SourceIdMapping.java`
- `backend/src/main/java/com/xiaomi/eagle/repository/DatasetVersionRepository.java`
- `backend/src/main/java/com/xiaomi/eagle/repository/SourceIdMappingRepository.java`
- `backend/src/main/java/com/xiaomi/eagle/service/BeautyDemoBootstrap.java`
- `backend/src/main/java/com/xiaomi/eagle/service/BeautyDemoDatasetService.java`
- `backend/src/main/java/com/xiaomi/eagle/service/BeautyDemoGuard.java`
- `backend/src/main/java/com/xiaomi/eagle/service/BeautyDemoImportService.java`
- `backend/src/main/resources/demo/beauty/01-results.jsonl`
- `backend/src/main/resources/demo/beauty/维度快照.json`
- `backend/src/main/resources/demo/beauty/数据清单.json`
- `backend/src/test/java/com/xiaomi/eagle/test/BeautyAlertAndDimensionTest.java`
- `backend/src/test/java/com/xiaomi/eagle/test/BeautyImportValidationTest.java`
- `backend/src/test/java/com/xiaomi/eagle/test/MetricsTest.java`
- `backend/src/test/resources/application.properties`（测试关闭美妆导入与 seed，使用内存 H2）
- `frontend/test/display.test.mjs`
- `docs/evidence-beauty-mvp/*`（证据，不含本交接文件）
- `docs/美妆MVP改造交接.md`（本文件）
- `backend/data/eagle-beauty.mv.db`（首次启动生成，属运行数据）

### 修改

- `backend/src/main/resources/application.yml`
- `backend/src/main/java/com/xiaomi/eagle/entity/AlertRule.java`、`AlertRecord.java`
- 仓储：`AlertRecordRepository`、`CommentRepository`、`CommentTagRepository`、`Product/Brand/Category/TagRepository`
- `dto/MetricQuery.java`、`dto/ViewModels.java`
- `service/StatisticsService.java`、`CommentService.java`、`CommentQueryBuilder.java`
- `service/AlertService.java`、`AlertCaseService.java`、`DimensionService.java`、`SeedDataService.java`
- `controller/AlertController.java`、`AlertCaseController.java`、`DimensionController.java`
- `controller/CrawlController.java`、`CrawlScheduleController.java`、`RequestErrors.java`
- `backend/src/test/java/com/xiaomi/eagle/service/MonitoringIntegrationTest.java`（适配 scan 返回结构等）
- 前端：`frontend/index.html`、`src/App.vue`、`src/api/index.js`、`src/router/index.js`
- `src/components/FilterBar.vue`、`MetricCard.vue`
- `src/views/Dashboard.vue`、`Analysis.vue`、`Alert.vue`、`Search.vue`、`Admin.vue`
- `README.md`（按计划第 9 节补充美妆演示的构建/启动/独立库/默认日期/样例扫描/导入失败说明）

未改：计划书及其他文档草稿。`build-local.sh` / `start-local.sh` 行为保持「不强杀无关进程、不清理数据卷」。

## 8. 已知限制与未做到的事项

1. 浏览器未专门截取空态、错误态、加载态；关键词「保湿」筛选截图未稳定生成（接口/CSV 已核对）。
2. 在线预警主路径已处理到 RESOLVED，浏览器看到的是完成后的详情；未在 UI 上重演点击扫描/填写跟进。驳回（DISMISSED）未在该条在线记录上再走，靠测试覆盖。
3. `pendingCount` 只统计状态 `NEW`，处理中不计入「待处理」。
4. 旧的 `/api/alerts/records/{id}/handle` 仍可用（须 `expectedVersion`），采集类只读接口可能仍在，但不在五个主入口中。
5. `IndexConsumer` 仍启动；员工/监控等遗留 API 未删除。
6. 没有单独的「全量 5400 导入」集成测试，全量正确性以真实启动为准。
7. 部分 Long 字段在 JSON 中可能序列化成字符串（如部分 `id`），前端已按宽松数字处理。
8. 请不要把本演示数据写成真实调研或功效结论。
9. 验收请走 `start-local.sh` 与 Hash 地址 `/#/dashboard`；直接访问 `/dashboard`（无 hash）会 404，这是 Hash 路由而非服务挂了。

## 9. 给验收人的说明

请独立按计划第 8 节复查，不要把本文的「通过」当成验收结论。建议最少核对：`/api/demo/dataset`、看板数字、分析/搜索/CSV 一致性、扫描 2026-11-12 去重、预警历史是否仍在，以及模拟数据文案。当前 8080 服务可直接打开；若需干净重演跟进，可再扫描其他已结束日（例如 2026-11-11，护肤精华 A 当日同样差评率 60%）生成新事件，**不要清空或删除** `eagle-beauty` 库和原 `eagle.mv.db`。
