# VoiceMind V2.1 微服务拆分与 RabbitMQ 重构交付报告

> 交付时间：2026-12-06
> 当前分支：`refactor/v2.1-microservices-rabbitmq`
> 运行入口（统一网关）：`http://127.0.0.1:8080/`

---

## 1. 备份与一键回滚基线

重构前已保留以下三层完整基线（未做修改）：

1. **物理源码备份**：`VoiceMind-backup-20261206.tar.gz`（27 MB）
   路径：`/Users/hanyongbo/Downloads/AI03就业项目/1-VoiceMind客户之声智能平台/VoiceMind-backup-20261206.tar.gz`
2. **MySQL 逻辑备份**：`voicemind_v3-backup-20261206.sql`（18 MB）
   路径：`/Users/hanyongbo/Downloads/AI03就业项目/1-VoiceMind客户之声智能平台/voicemind_v3-backup-20261206.sql`
3. **Git 基线**：
   - 分支：`backup/pre-refactor-20261206`
   - 标签：`v2.0-pre-refactor-20261206`

**回滚命令（如需要）**：
```bash
./scripts/stop-microservices.sh
git checkout backup/pre-refactor-20261206
# 或从 tag 恢复：git checkout v2.0-pre-refactor-20261206
```

---

## 2. 微服务拆分拓扑与端口清单

根目录多模块 Maven 聚合工程（`pom.xml`，`voicemind-parent:2.1.0`，Spring Boot `3.5.16` + Spring Cloud `2025.0.0`）包含以下 6 个子模块，其中 5 个可独立启动服务已全部托管运行于 `127.0.0.1`：

| 服务 / 模块 | 端口 | 核心职责 | 说明 |
| :--- | :--- | :--- | :--- |
| `voicemind-contract` | (库模块) | 跨服务 DTO、HMAC 服务签名与 `ScopeRefToken` 编解码、RabbitMQ 拓扑与可靠性工具 | 被各服务共享 |
| `voicemind-gateway` | **8080** | Spring Cloud Gateway 统一边缘入口、剥离客户端伪造内部头、注入 `X-Trace-Id` 与 HMAC `X-Authenticated-User` / `X-Gateway-Verified`、封禁外网 `/internal/**` (HTTP 403)、300s SSE 长连接超时 | 唯一对外端口 |
| `backend` (`eagle-mvp`) | **8081** | Product/Auth 边界 (`/internal/v1/products/resolve`, `/internal/v1/auth/scope-token`, `/internal/v1/auth/revoke`, `/internal/v1/auth/recipients`)、前端静态产物兜底、数据采集与投影 RabbitMQ 迁出/消费；已关闭 report writers 避免双写 | 关闭 `scheduler/worker/outbox/inbox-consumer/pdf-worker` |
| `voicemind-analytics` | **8082** | 零信任 `AnalyticsScopeVerifier`（基于 Redis `scope_reader` 只读 ACL，Redis 不可用 Fail-Closed 503）、`INTERACTIVE`/`BATCH` Semaphore 舱壁限流 (HTTP 429)、ES 指标/证据查询与不可变 `DataSnapshot` / `SnapshotLease` 租约管理 | 对接 ES `eagle-mvp-reviews-official-v2` 沙盒索引 |
| `voicemind-report` | **8083** | 日报/周报/按需报告编排与发布 (`ReportOnDemandService`)、向 Analytics 申请与释放 `DataSnapshotLease`、事务 Outbox + Heartbeat 租约扫描发布到 RabbitMQ、站内信 Inbox 消费与未读/已读 API (`/api/notifications/**`) | 独立 `mysql` profile (`ddl-auto: validate`) |
| `voicemind-ai` | **8084** | AI V2.1 单主控 `HarnessAnswerEngine`（`T1_DIRECT` / `T2_SINGLE_EXPERT` / `T3_MULTI_EXPERT` + `B1~B6` 按需生成日报）、`G3ToolSecurityMiddleware` + `ResultRegistry` + `AnalysisSnapshotStore`、Redis Lua 单飞门禁 (`RedisAiSessionGate`)、Redis Stream SSE (`Last-Event-ID` 断点续传)、Redis Pub/Sub 跨实例取消 (`RedisCancelCoordinator`) | 经 HMAC 签名调用 `backend:8081`、`analytics:8082`、`report:8083` |

### 伴随基础设施（OrbStack Docker）

通过 `docker-compose.voicemind-v21.yml` 与现有基础环境配合运行：
- `voicemind-redis`（`127.0.0.1:6379`）：关闭淘汰策略（`noeviction`），配置独立 Writer/Reader Redis ACL（`scope_writer` / `scope_reader`）。
- `voicemind-rabbitmq`（`127.0.0.1:5672`、`15672`）：vhost `/voicemind`，用户 `voicemind`。
- 既有数据基础设施：`voicemind-infra-mysql-1`（`127.0.0.1:13306`，库 `voicemind_v3`，已应用增量 DDL `backend/src/main/resources/db/v21-microservices-20261206.sql`）、`cc-elasticsearch`（`9200`）、`cc-mongodb`（`27017`）等均健康运行。

---

## 3. RocketMQ -> RabbitMQ 迁移与可靠性设计

1. **统一拓扑（`RabbitMqTopology`）**：
   - 交换机：`vm.report`、`vm.collect`、`vm.ingestion`（Topic）、`vm.retry`、`vm.dlx`（Direct）
   - 队列与路由键：
     - 报告发布站内信：`vm.notification.report-published.q`（`report.published.v1`）
     - 采集任务：`vm.collect.worker.task.q`（`collect.task.requested.v1`）
     - 采集结果：`vm.collect.result.q`（`collect.result.received.v1`）
     - 官方投影同步：`vm.ingestion.projection.q`（`official.projection.requested.v1`）
   - **发送可靠性（`ReliableRabbitPublisher`）**：开启 `publisher-confirm-type: correlated` 与 `publisher-returns: true`，强制分离 `eventId` 与 `attemptId`，等待 Broker Confirm ACK 且无 ReturnCallback 退回才算发布成功。
   - **消费可靠性（`SteppedRetryHandler`）**：手动 ACK（`acknowledge-mode: manual`、`default-requeue-rejected: false`），消费异常进入 `10s -> 1m -> 5m` 阶梯 TTL 重试队列，耗尽后进入 `.dlq` 死信队列隔离。
2. **双模灰度开关（`backend`）**：
   - `eagle.mq.collect.transport`（支持 `rocketmq` / `rabbitmq` / `shadow`，当前微服务运行脚本已切至 `rabbitmq`）
   - `eagle.mq.official.transport`（支持 `rocketmq` / `rabbitmq` / `shadow`，当前微服务运行脚本已切至 `rabbitmq`）
3. **3 节点 RabbitMQ Quorum 故障注入演练**：
   - 使用 `docker-compose.voicemind-v21.yml --profile quorum-cluster` 拉起 `rabbit@voicemind-rmq-1` / `-2` / `-3`，声明仲裁队列 `vm.quorum.drill.q`。
   - 先发布 20 条消息，随后强制停止节点 `voicemind-rmq-2`，再发布 10 条消息并消费全量消息：
   - 实测结果：`QUORUM DRILL PASSED: total_published=30, delivered=30, lost=0, duplicates=0`。

---

## 4. 前端增强与构建集成

- 新增 `frontend/src/api/notificationApi.js`（站内信列表、未读数、单条已读、全部已读 API 封装）。
- 更新 `frontend/src/App.vue`：顶部栏新增未读铃铛徽标与站内信抽屉（Notification Inbox Drawer），点击通知跳转对应报告版本并同步标记已读。
- 更新 `frontend/src/views/AiChat.vue` 与 `frontend/src/components/AiAssistantPanel.vue`：新增「生成日报」触发按钮，直接复用当前会话分析上下文发起按需日报请求。
- 已构建并打包嵌入 `backend/target/classes/static`。

---

## 5. 测试与实测验收结果

### 5.1 全量 Maven 6 模块单元测试与打包（最终代码状态实跑通过）

执行命令：`"$MVN" -B test && "$MVN" -B package -DskipTests` -> **BUILD SUCCESS**

| 模块 | 执行类 / 结果 |
| :--- | :--- |
| `voicemind-contract` | `Tests run: 6, Failures: 0, Errors: 0, Skipped: 0`（`ContractSecurityAndMqTest`） |
| `eagle-mvp` (`backend`) | `Tests run: 855, Failures: 0, Errors: 0, Skipped: 3`（跳过项为需外部条件的 `SchemaValidateSmokeTest`、`NacosLiveConfigTest`、`AiLiveEvaluationTest`；包含 `MqShadowAndRabbitMigrationTest` 等全部 852 条活动测试通过） |
| `voicemind-analytics` | `Tests run: 3, Failures: 0, Errors: 0, Skipped: 0`（`AnalyticsSecurityAndSnapshotTest`） |
| `voicemind-gateway` | `Tests run: 1, Failures: 0, Errors: 0, Skipped: 0`（`GatewaySecurityAndRoutingTest`） |
| `voicemind-report` | `Tests run: 3, Failures: 0, Errors: 0, Skipped: 0`（`ReportServiceSmokeAndLeaseTest`） |
| `voicemind-ai` | `Tests run: 1, Failures: 0, Errors: 0, Skipped: 0`（`AiServiceDistributedAndHarnessTest`） |

### 5.2 前端单元测试（最终代码状态实跑通过）

执行命令：`cd frontend && node --test test/*.test.* tests/*.test.mjs`
- 结果：`tests 89`, `pass 89`, `fail 0`, `skipped 0`。

### 5.3 5 服务联调全链路端到端验证（`./scripts/verify-microservices-e2e.sh`，退出码 `0`）

1. **网关边缘安全与路由**：
   - `GET /api/demo/dataset` 通过网关转发正常（`200`）；
   - `GET /internal/**` 外网直访拦截返回 `403`；
   - 前端 SPA `/` 返回 `200`。
2. **零信任 Analytics 与 DataSnapshot**：
   - `ScopeRefToken` 签名 + Redis ACL 鉴权后直查真实 ES 沙盒数据：`status=OK total=56 N/C=33.93 PSI=30.91`；
   - 窄权限调用方读取更宽 `DataSnapshot` 返回 `HTTP 403`；
   - `DataSnapshot` 租约获取（`ACTIVE`）与释放（`RELEASED`）通过。
3. **AI Harness + 按需日报 + RabbitMQ Outbox -> 站内信全链路**：
   - `T1_DIRECT` 问答请求经网关完成，返回 `state=SUCCEEDED`；
   - `SSE Last-Event-ID` 断线续传经网关返回 `200`；
   - 基于会话分析快照发起按需生成日报，完成并落库版本，返回 `state=SUCCEEDED`；
   - `ReportOutbox` -> RabbitMQ -> `ReportInboxRabbitConsumer` 消费入库，用户 `demo` 收到站内信（`id=1 versionId=15 title=智能日报已发布 2026-12-06（完整版）`），未读计数 `{'unreadCount': 1}` 与 `mark-read` 全流程验证通过。

---

## 6. 运维脚本说明

- 启动全套 5 个微服务（日志位于 `logs/microservices/*.log`，PID 位于 `logs/microservices/*.pid`）：
  ```bash
  ./scripts/start-microservices.sh
  ```
- 停止 5 个微服务：
  ```bash
  ./scripts/stop-microservices.sh
  ```
- 执行端到端回归验证：
  ```bash
  ./scripts/verify-microservices-e2e.sh
  ```
