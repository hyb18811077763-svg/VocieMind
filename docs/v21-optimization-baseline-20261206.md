# VoiceMind V2.1 实装差异修复基线快照

- **记录时间**：2026-12-06 08:39 (+08:00)
- **分支与 HEAD**：`refactor/v2.1-microservices-rabbitmq` / `2748100eeeaeaf3438162ff4f0409ad3023d0d1a`（含 59 项工作区变更/新增文件，见下文）
- **运行时环境**：JDK `17.0.20.1` (Temurin)、Apache Maven `3.9.16`、Spring Boot `3.5.16`、Spring Cloud `2025.0.0`
- **增量 DDL**：`backend/src/main/resources/db/v21-microservices-20261206.sql`（已应用至 MySQL 8 `voicemind_v3`）

## 1. 逻辑备份（脱敏记录）

- 优化前表级逻辑备份：`/Users/hanyongbo/Downloads/AI03就业项目/1-VoiceMind客户之声智能平台/voicemind_v3-pre-opt-20261206.sql`（351 KB）
- 涵盖表：`report_record (3)`、`report_job (6)`、`report_version (6)`、`report_run`、`report_snapshot`、`report_snapshot_doc`、`report_file`、`report_outbox (2)`、`report_notification`、`notify_inbox_message (4)`、`notify_consume_log (2)`、`ai_analysis_snapshot (3)`、`ai_v2_request (28)`、`ai_v2_route_draft`、`analytics_data_snapshot (4)`、`analytics_snapshot_lease (4)`

## 2. 脱敏启动开关基线（`scripts/start-microservices.sh`）

- `backend:8081`：`EAGLE_REPORT_SCHEDULER_ENABLED=false`、`EAGLE_REPORT_WORKER_ENABLED=false`、`EAGLE_REPORT_OUTBOX_ENABLED=false`、`EAGLE_REPORT_INBOX_CONSUMER_ENABLED=false`、`EAGLE_REPORT_PDF_WORKER_ENABLED=false`、`EAGLE_MQ_COLLECT_TRANSPORT=rabbitmq`、`EAGLE_MQ_OFFICIAL_TRANSPORT=rabbitmq`、`VOICEMIND_SCOPE_REDIS_ENABLED=true`
- `voicemind-analytics:8082`：`VOICEMIND_SCOPE_REDIS_ENABLED=true`（Redis `scope_reader` 只读 ACL）
- `voicemind-report:8083`：`EAGLE_REPORT_SCHEDULER_ENABLED=false`、`EAGLE_REPORT_WORKER_ENABLED=true`、`EAGLE_REPORT_OUTBOX_ENABLED=true`、`EAGLE_REPORT_INBOX_CONSUMER_ENABLED=true`、`EAGLE_REPORT_PDF_WORKER_ENABLED=true`
- `voicemind-ai:8084`：`VOICEMIND_AI_REDIS_ENABLED=true`
- `voicemind-gateway:8080`：`SPRING_PROFILES_ACTIVE=default`

## 3. 工作区纳入基线清单

- 核心聚合与脚本：`pom.xml`、`docker-compose.voicemind-v21.yml`、`infra/`、`scripts/{start-microservices,stop-microservices,verify-microservices-e2e}.sh`、`docs/v21-microservices-delivery-20261206.md`
- 微服务子模块：`voicemind-contract/`、`voicemind-gateway/`、`voicemind-analytics/`、`voicemind-report/`、`voicemind-ai/`
- `backend/` 迁移文件：Product/Auth 边界、`ai/v2/harness/`、RabbitMQ 采集与投影双写/切换路由、Outbox/Inbox/OnDemand 报告相关类及 `db/v21-microservices-20261206.sql`
- `frontend/`：`notificationApi.js`、`App.vue`、`AiChat.vue`、`AiAssistantPanel.vue`
