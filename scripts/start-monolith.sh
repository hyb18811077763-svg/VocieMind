#!/usr/bin/env bash
# VoiceMind V2.1 模块化单体启动入口（生产/联调）
#
# 单端口 8080 承载：前端静态资源 + 商品/权限 + Analytics + AI + Report + Notification。
# Spark Executor 仍独立运行（可选），Redis / RabbitMQ / XXL-JOB Admin 为外部基础设施。
#
# 用法：
#   scripts/start-monolith.sh               # 仅启动 backend（默认）
#   START_SPARK_EXECUTOR=true scripts/start-monolith.sh
#
# 环境变量：
#   SPRING_PROFILES_ACTIVE=mysql            # 默认 mysql；本地演示可显式改为 default
#   VOICEMIND_XXLJOB_ENABLED=true           # 开启 XXL-JOB 执行器（自动周报/采集/对账）
#   VOICEMIND_AI_REDIS_ENABLED=true         # 多副本/重启续传必须开启
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOG_DIR="$ROOT_DIR/logs/monolith"
mkdir -p "$LOG_DIR"

for f in idea-local.env ai.env baidu-nlp.env oss.env; do
  if [[ -f "$HOME/.config/voicemind/$f" ]]; then
    # shellcheck disable=SC1090
    source "$HOME/.config/voicemind/$f"
  fi
done

export SPRING_PROFILES_ACTIVE="${SPRING_PROFILES_ACTIVE:-mysql}"
export SPRING_JPA_HIBERNATE_DDL_AUTO="${SPRING_JPA_HIBERNATE_DDL_AUTO:-validate}"
export VOICEMIND_MYSQL_HOST="${VOICEMIND_MYSQL_HOST:-127.0.0.1}"
export VOICEMIND_MYSQL_PORT="${VOICEMIND_MYSQL_PORT:-13306}"
export VOICEMIND_MYSQL_DB="${VOICEMIND_MYSQL_DB:-voicemind_v3}"
export SPRING_DATASOURCE_USERNAME="${SPRING_DATASOURCE_USERNAME:-root}"
export SPRING_DATASOURCE_PASSWORD="${SPRING_DATASOURCE_PASSWORD:-}"
export DEEPSEEK_API_KEY="${DEEPSEEK_API_KEY:-${EAGLE_AI_API_KEY:-}}"
export VOICEMIND_REDIS_HOST="${VOICEMIND_REDIS_HOST:-127.0.0.1}"
export VOICEMIND_REDIS_PORT="${VOICEMIND_REDIS_PORT:-6379}"
export VOICEMIND_AI_REDIS_ENABLED="${VOICEMIND_AI_REDIS_ENABLED:-true}"
export EAGLE_AI_V2_DRAFT_STORE="${EAGLE_AI_V2_DRAFT_STORE:-redis}"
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

# 报告读取鉴权：生产通过网关注入身份；单体直连时由 ReportAccessGuard 校验白名单。
export EAGLE_REPORT_ACCESS_REQUIRE_AUTH="${EAGLE_REPORT_ACCESS_REQUIRE_AUTH:-true}"
export EAGLE_REPORT_ACCESS_TRUST_GATEWAY="${EAGLE_REPORT_ACCESS_TRUST_GATEWAY:-false}"
export EAGLE_REPORT_ACCESS_REQUIRE_PROXY=false
export EAGLE_REPORT_ACCESS_USERS="${EAGLE_REPORT_ACCESS_USERS:-demo,analyst,voicemind-review}"
export EAGLE_REPORT_ACCESS_SCOPE_KEYS="${EAGLE_REPORT_ACCESS_SCOPE_KEYS:-ds:电商:official,ds:电商:demo,ds:电商:user}"
export EAGLE_REPORT_ACCESS_GRANTS="${EAGLE_REPORT_ACCESS_GRANTS:-demo=ds:电商:official|sku:*|ds:电商:demo|sku:*;analyst=ds:电商:demo|sku:*|ds:电商:official|sku:*;voicemind-review=ds:电商:official|sku:*}"

export VOICEMIND_XXLJOB_ENABLED="${VOICEMIND_XXLJOB_ENABLED:-true}"
export VOICEMIND_XXLJOB_ADMIN_ADDRESSES="${VOICEMIND_XXLJOB_ADMIN_ADDRESSES:-http://127.0.0.1:18088/xxl-job-admin}"
export VOICEMIND_XXLJOB_APPNAME="${VOICEMIND_XXLJOB_APPNAME:-voicemind-backend-executor}"
export VOICEMIND_XXLJOB_PORT="${VOICEMIND_XXLJOB_PORT:-9991}"

export EAGLE_MQ_COLLECT_TRANSPORT="${EAGLE_MQ_COLLECT_TRANSPORT:-rabbitmq}"
export EAGLE_MQ_OFFICIAL_TRANSPORT="${EAGLE_MQ_OFFICIAL_TRANSPORT:-rabbitmq}"
export EAGLE_MQ_COLLECT_RABBIT_CONSUMER="${EAGLE_MQ_COLLECT_RABBIT_CONSUMER:-true}"
export EAGLE_MQ_OFFICIAL_RABBIT_CONSUMER="${EAGLE_MQ_OFFICIAL_RABBIT_CONSUMER:-true}"

BACKEND_JAR="$ROOT_DIR/backend/target/eagle-mvp-1.0.0.jar"
SPARK_EXECUTOR_JAR="$ROOT_DIR/voicemind-spark-executor/target/voicemind-spark-executor-2.1.0.jar"

if [[ ! -f "$BACKEND_JAR" ]]; then
  echo "Missing build artifact: $BACKEND_JAR (run: mvn -pl backend -am -DskipTests package)" >&2
  exit 1
fi

if [[ "${START_SPARK_EXECUTOR:-false}" == "true" && ! -f "$SPARK_EXECUTOR_JAR" ]]; then
  echo "Missing build artifact: $SPARK_EXECUTOR_JAR" >&2
  exit 1
fi

echo "==> 停止旧单体进程（只处理本脚本登记的 PID，不按端口误杀其他项目）"
"$ROOT_DIR/scripts/stop-monolith.sh" >/dev/null 2>&1 || true
if command -v lsof >/dev/null 2>&1 && lsof -nP -iTCP:8080 -sTCP:LISTEN >/dev/null 2>&1; then
  echo "[ERROR] 端口 8080 已被其他进程占用，请先确认并释放：" >&2
  lsof -nP -iTCP:8080 -sTCP:LISTEN >&2 || true
  exit 1
fi

JDBC_URL="jdbc:mysql://$VOICEMIND_MYSQL_HOST:$VOICEMIND_MYSQL_PORT/$VOICEMIND_MYSQL_DB?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true"

echo "==> 启动 backend（唯一在线 Java 部署单元，端口 8080）"
nohup java -Xms256m -Xmx1024m -Dfile.encoding=UTF-8 -jar "$BACKEND_JAR" \
  --server.port=8080 \
  --spring.datasource.url="$JDBC_URL" \
  --spring.datasource.username="$SPRING_DATASOURCE_USERNAME" \
  --spring.datasource.password="$SPRING_DATASOURCE_PASSWORD" \
  > "$LOG_DIR/backend.log" 2>&1 &
echo "$!" > "$LOG_DIR/backend.pid"

if [[ "${START_SPARK_EXECUTOR:-false}" == "true" ]]; then
  echo "==> 启动 Spark Executor（独立进程，由 XXL-JOB 调度）"
  VOICEMIND_SPARK_XXLJOB_ENABLED=true \
  VOICEMIND_SPARK_DB_URL="${VOICEMIND_SPARK_DB_URL:-jdbc:mysql://$VOICEMIND_MYSQL_HOST:$VOICEMIND_MYSQL_PORT/$VOICEMIND_MYSQL_DB?serverTimezone=Asia/Shanghai&characterEncoding=UTF-8}" \
  VOICEMIND_SPARK_DB_USER="${VOICEMIND_SPARK_DB_USER:-$SPRING_DATASOURCE_USERNAME}" \
  VOICEMIND_SPARK_DB_PASSWORD="${VOICEMIND_SPARK_DB_PASSWORD:-$SPRING_DATASOURCE_PASSWORD}" \
  VOICEMIND_SPARK_DB_DRIVER=com.mysql.cj.jdbc.Driver \
    nohup java -Xms256m -Xmx512m -jar "$SPARK_EXECUTOR_JAR" --server.address=127.0.0.1 \
    > "$LOG_DIR/spark-executor.log" 2>&1 &
  echo "$!" > "$LOG_DIR/spark-executor.pid"
fi

echo "==> 等待单体就绪（身份校验：200 + application/json）"
for _ in $(seq 1 120); do
  CT=$(curl -s -m 3 -o /dev/null -w '%{http_code} %{content_type}' http://127.0.0.1:8080/api/dashboard/overview 2>/dev/null || true)
  if [[ "$CT" == 200\ application/json* ]]; then
    echo "    READY http://127.0.0.1:8080"
    echo "    日志：$LOG_DIR"
    exit 0
  fi
  sleep 2
done

echo "[ERROR] backend 240 秒内未就绪；日志尾部：" >&2
tail -n 80 "$LOG_DIR/backend.log" >&2 || true
exit 1
