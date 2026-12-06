#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOG_DIR="$ROOT_DIR/logs/microservices"
mkdir -p "$LOG_DIR"

for f in idea-local.env ai.env baidu-nlp.env oss.env; do
  if [[ -f "$HOME/.config/voicemind/$f" ]]; then
    # shellcheck disable=SC1090
    source "$HOME/.config/voicemind/$f"
  fi
done


export SPRING_PROFILES_ACTIVE=mysql
export SPRING_JPA_HIBERNATE_DDL_AUTO=validate
export VOICEMIND_MYSQL_HOST="${VOICEMIND_MYSQL_HOST:-127.0.0.1}"
export VOICEMIND_MYSQL_PORT="${VOICEMIND_MYSQL_PORT:-13306}"
export VOICEMIND_MYSQL_DB="${VOICEMIND_MYSQL_DB:-voicemind_v3}"
export VOICEMIND_MYSQL_USER="${SPRING_DATASOURCE_USERNAME:-root}"
export VOICEMIND_MYSQL_PASSWORD="${SPRING_DATASOURCE_PASSWORD:-}"
export DEEPSEEK_API_KEY="${DEEPSEEK_API_KEY:-${EAGLE_AI_API_KEY:-}}"
export VOICEMIND_REDIS_HOST="${VOICEMIND_REDIS_HOST:-127.0.0.1}"
export VOICEMIND_REDIS_PORT="${VOICEMIND_REDIS_PORT:-6379}"
export VOICEMIND_RABBITMQ_HOST="${VOICEMIND_RABBITMQ_HOST:-127.0.0.1}"
export VOICEMIND_RABBITMQ_PORT="${VOICEMIND_RABBITMQ_PORT:-5672}"
export VOICEMIND_RABBITMQ_VHOST="${VOICEMIND_RABBITMQ_VHOST:-/voicemind}"
export VOICEMIND_RABBITMQ_USER="${VOICEMIND_RABBITMQ_USER:-voicemind}"
export VOICEMIND_RABBITMQ_PASSWORD="${VOICEMIND_RABBITMQ_PASSWORD:-voicemind123}"
export SPRING_RABBITMQ_HOST="$VOICEMIND_RABBITMQ_HOST"
export SPRING_RABBITMQ_PORT="$VOICEMIND_RABBITMQ_PORT"
export SPRING_RABBITMQ_VIRTUAL_HOST="$VOICEMIND_RABBITMQ_VHOST"
export SPRING_RABBITMQ_USERNAME="$VOICEMIND_RABBITMQ_USER"
export SPRING_RABBITMQ_PASSWORD="$VOICEMIND_RABBITMQ_PASSWORD"
export SPRING_RABBITMQ_PUBLISHER_CONFIRM_TYPE=correlated
export SPRING_RABBITMQ_PUBLISHER_RETURNS=true

export EAGLE_REPORT_ACCESS_REQUIRE_AUTH=true
export EAGLE_REPORT_ACCESS_TRUST_GATEWAY=true
export EAGLE_REPORT_ACCESS_REQUIRE_PROXY=false
export EAGLE_REPORT_ACCESS_USERS='demo,analyst,narrow-user,voicemind-review'
export EAGLE_REPORT_ACCESS_SCOPE_KEYS='ds:电商:official,ds:电商:demo,ds:电商:user'
export EAGLE_REPORT_ACCESS_GRANTS='demo=ds:电商:official|sku:*|ds:电商:demo|sku:*;analyst=ds:电商:demo|sku:*|ds:电商:official|sku:*;narrow-user=ds:电商:demo|sku:P0002;voicemind-review=ds:电商:official|sku:*'

start_jar() {
  local name="$1"
  local jar="$2"
  shift 2
  echo "Starting $name..."
  nohup java -Xms256m -Xmx512m -jar "$jar" "$@" > "$LOG_DIR/$name.log" 2>&1 &
  echo "$!" > "$LOG_DIR/$name.pid"
}

wait_http() {
  local name="$1"
  local url="$2"
  for _ in $(seq 1 60); do
    if curl -sf "$url" >/dev/null 2>&1; then
      echo "$name is READY ($url)"
      return 0
    fi
    sleep 1
  done
  echo "ERROR: $name failed health check ($url). Tail of log:"
  tail -n 40 "$LOG_DIR/$name.log" || true
  return 1
}

BACKEND_JAR="$ROOT_DIR/backend/target/eagle-mvp-1.0.0.jar"
ANALYTICS_JAR="$ROOT_DIR/voicemind-analytics/target/voicemind-analytics-2.1.0.jar"
REPORT_JAR="$ROOT_DIR/voicemind-report/target/voicemind-report-2.1.0.jar"
AI_JAR="$ROOT_DIR/voicemind-ai/target/voicemind-ai-2.1.0.jar"
GATEWAY_JAR="$ROOT_DIR/voicemind-gateway/target/voicemind-gateway-2.1.0.jar"
NOTIFICATION_JAR="$ROOT_DIR/voicemind-notification/target/voicemind-notification-2.1.0.jar"
SPARK_EXECUTOR_JAR="$ROOT_DIR/voicemind-spark-executor/target/voicemind-spark-executor-2.1.0.jar"

# ① 先核对产物和调度中心，检查失败时不停止已有进程。
for jar in "$BACKEND_JAR" "$ANALYTICS_JAR" "$REPORT_JAR" "$AI_JAR" "$GATEWAY_JAR" "$NOTIFICATION_JAR" "$SPARK_EXECUTOR_JAR"; do
  if [[ ! -f "$jar" ]]; then
    echo "Missing build artifact: $jar" >&2
    exit 1
  fi
done
export VOICEMIND_XXLJOB_ADMIN_ADDRESSES="${VOICEMIND_XXLJOB_ADMIN_ADDRESSES:-http://127.0.0.1:18088/xxl-job-admin}"
IFS=',' read -r -a xxl_admin_urls <<< "$VOICEMIND_XXLJOB_ADMIN_ADDRESSES"
admin_ready=false
for admin in "${xxl_admin_urls[@]}"; do
  if curl -fsS --max-time 5 "${admin%/}/" >/dev/null; then
    admin_ready=true
    break
  fi
done
if [[ "$admin_ready" != true ]]; then
  echo "XXL-JOB Admin is not reachable. Start it before replacing running services." >&2
  exit 1
fi
"$ROOT_DIR/scripts/stop-microservices.sh"
cd "$ROOT_DIR"
biz_jdbc_url="jdbc:mysql://$VOICEMIND_MYSQL_HOST:$VOICEMIND_MYSQL_PORT/$VOICEMIND_MYSQL_DB?serverTimezone=Asia/Shanghai&characterEncoding=UTF-8"


# 1. backend (8081): Product/Auth/Dashboard/Collect(RabbitMQ) — disable report writers to prevent dual-writer
EAGLE_REPORT_SCHEDULER_ENABLED=false \
EAGLE_REPORT_WEEKLY_SCHEDULER_ENABLED=false \
EAGLE_REPORT_WORKER_ENABLED=false \
EAGLE_REPORT_OUTBOX_ENABLED=false \
EAGLE_REPORT_INBOX_CONSUMER_ENABLED=false \
EAGLE_REPORT_PDF_WORKER_ENABLED=false \
VOICEMIND_SCOPE_REDIS_ENABLED=true \
EAGLE_MQ_COLLECT_TRANSPORT=rabbitmq \
EAGLE_MQ_OFFICIAL_TRANSPORT=rabbitmq \
  start_jar "backend" "$BACKEND_JAR" \
  --voicemind.xxljob.enabled=true \
  --eagle.ai.v2.local-request-api-enabled=false \
  --server.port=8081 \
  --server.address=127.0.0.1

# 2. voicemind-analytics (8082)
VOICEMIND_SCOPE_REDIS_ENABLED=true \
  start_jar "voicemind-analytics" "$ANALYTICS_JAR" \
  --server.port=8082 \
  --server.address=127.0.0.1

# 3. voicemind-report (8083)
EAGLE_REPORT_SCHEDULER_ENABLED=false \
EAGLE_REPORT_WEEKLY_SCHEDULER_ENABLED="${EAGLE_REPORT_WEEKLY_SCHEDULER_ENABLED:-true}" \
EAGLE_REPORT_WORKER_ENABLED=true \
EAGLE_REPORT_OUTBOX_ENABLED=true \
EAGLE_REPORT_INBOX_CONSUMER_ENABLED=false \
VOICEMIND_REPORT_XXLJOB_ENABLED=true \
EAGLE_REPORT_PDF_WORKER_ENABLED=true \
  start_jar "voicemind-report" "$REPORT_JAR" \
  --server.port=8083 \
  --server.address=127.0.0.1

# 4. voicemind-ai (8084)
VOICEMIND_AI_REDIS_ENABLED=true \
VOICEMIND_REDIS_AI_PASSWORD="${VOICEMIND_REDIS_AI_PASSWORD:-voicemind_redis_pass}" \
  start_jar "voicemind-ai" "$AI_JAR" \
  --server.port=8084 \
  --server.address=127.0.0.1

# ② 独立通知进程继承 Inbox 现有表，由它独占消息消费和读写。
VOICEMIND_NOTIFICATION_DB_URL="${VOICEMIND_NOTIFICATION_DB_URL:-$biz_jdbc_url}" \
VOICEMIND_NOTIFICATION_DB_USER="${VOICEMIND_NOTIFICATION_DB_USER:-$VOICEMIND_MYSQL_USER}" \
VOICEMIND_NOTIFICATION_DB_PASSWORD="${VOICEMIND_NOTIFICATION_DB_PASSWORD:-$VOICEMIND_MYSQL_PASSWORD}" \
VOICEMIND_NOTIFICATION_DB_DRIVER=com.mysql.cj.jdbc.Driver \
VOICEMIND_NOTIFICATION_TRUST_GATEWAY=true \
  start_jar "voicemind-notification" "$NOTIFICATION_JAR" --server.address=127.0.0.1

# ③ Spark 执行器独立运行，持久化作业执行记录。
VOICEMIND_SPARK_XXLJOB_ENABLED=true \
VOICEMIND_SPARK_DB_URL="${VOICEMIND_SPARK_DB_URL:-$biz_jdbc_url}" \
VOICEMIND_SPARK_DB_USER="${VOICEMIND_SPARK_DB_USER:-$VOICEMIND_MYSQL_USER}" \
VOICEMIND_SPARK_DB_PASSWORD="${VOICEMIND_SPARK_DB_PASSWORD:-$VOICEMIND_MYSQL_PASSWORD}" \
VOICEMIND_SPARK_DB_DRIVER=com.mysql.cj.jdbc.Driver \
  start_jar "voicemind-spark-executor" "$SPARK_EXECUTOR_JAR" --server.address=127.0.0.1

# 5. voicemind-gateway (8080)
SPRING_PROFILES_ACTIVE=default \
  start_jar "voicemind-gateway" "$GATEWAY_JAR" \
  --server.port=8080 \
  --server.address=127.0.0.1

wait_http "backend" "http://127.0.0.1:8081/api/demo/dataset"
wait_http "voicemind-analytics" "http://127.0.0.1:8082/api/analytics/health"
wait_http "voicemind-report" "http://127.0.0.1:8083/api/reports/health"
wait_http "voicemind-ai" "http://127.0.0.1:8084/api/ai/health"
wait_http "voicemind-gateway" "http://127.0.0.1:8080/api/analytics/health"

wait_http "voicemind-notification" "http://127.0.0.1:8080/api/notifications/health"
wait_http "voicemind-spark-executor" "http://127.0.0.1:8086/api/spark-executor/health"

echo "All 7 VoiceMind V2.1 microservices are UP behind Gateway http://127.0.0.1:8080/"
