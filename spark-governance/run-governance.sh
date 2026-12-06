#!/bin/bash
# 治理作业受控运行入口：编译（容器内 javac）→ spark-submit → 注册 Hive 分区 → 核验分区可读 → 输出结构化状态。
# 状态约定：
#   exit 0  + GOV_STATUS=NO_NEW_ARCHIVES
#   exit 0  + GOV_STATUS=SUCCEEDED version=<V> rows=<R>
#   exit 20 + GOV_STATUS=SUBMIT_FAILED exit=<S>
#   exit 21 + GOV_STATUS=HIVE_REGISTER_FAILED version=<V>
set -euo pipefail

# ① 从脚本位置解析项目目录，限制允许透传的受控参数（禁止注入任意命令）。
PROJ="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
INFRA="${VOICEMIND_INFRA_DIR:-/Users/hanyongbo/就业项目/voicemind-infra}"
SPARK="${VOICEMIND_SPARK_CONTAINER:-voicemind-infra-spark-master-1}"
HIVE="${VOICEMIND_HIVE_CONTAINER:-voicemind-infra-hive-1}"
SCHEMA="${SCHEMA:-voicemind_v3}"

SAFE_GOV_ARGS=()
for arg in "$@"; do
  case "$arg" in
    --force|--dry-run|--datasetKey=[A-Za-z0-9:_-]*)
      SAFE_GOV_ARGS+=("$arg")
      ;;
    *)
      echo "GOV_STATUS=SUBMIT_FAILED reason=UNSUPPORTED_ARG:${arg}"
      exit 20
      ;;
  esac
done

if [ -f "$INFRA/.env" ]; then
  set -a; . "$INFRA/.env"; set +a
fi
MYSQL_PWD_EFFECTIVE="${MYSQL_ROOT_PASSWORD:-root123}"

# ② 同步受版本控制的 GovernanceJob 源码与 MySQL 驱动进共享卷。
docker exec "$SPARK" mkdir -p /opt/governance/src /opt/governance/build /opt/governance/jars
docker cp "$PROJ/spark-governance/src/main/java/com/xiaomi/eagle/gov/GovernanceJob.java" \
  "$SPARK:/opt/governance/src/GovernanceJob.java" >/dev/null
if ! docker exec "$SPARK" test -f /opt/governance/jars/mysql-connector-j.jar; then
  JAR_CANDIDATE=""
  for p in \
    "/Users/hanyongbo/Maven/maven_repository/com/mysql/mysql-connector-j/9.7.0/mysql-connector-j-9.7.0.jar" \
    "$HOME/.m2/repository/com/mysql/mysql-connector-j/9.7.0/mysql-connector-j-9.7.0.jar" \
    $(find /Users/hanyongbo/Maven/maven_repository/com/mysql/mysql-connector-j -name "mysql-connector-j-*.jar" 2>/dev/null | head -n 1); do
    if [ -n "$p" ] && [ -f "$p" ]; then
      JAR_CANDIDATE="$p"
      break
    fi
  done
  if [ -z "$JAR_CANDIDATE" ]; then
    echo "GOV_STATUS=SUBMIT_FAILED reason=MYSQL_DRIVER_NOT_FOUND"
    exit 20
  fi
  docker cp "$JAR_CANDIDATE" "$SPARK:/opt/governance/jars/mysql-connector-j.jar" >/dev/null
fi

# ③ 容器内编译打包并执行 spark-submit。
set +e
docker exec "$SPARK" sh -c 'rm -rf /opt/governance/build/* && cd /opt/governance && \
  javac -proc:none -cp "/opt/spark/jars/*:/opt/governance/jars/mysql-connector-j.jar" -d build src/GovernanceJob.java && \
  cd build && jar cf /opt/governance/gov.jar .'
COMPILE_RC=$?
if [ "$COMPILE_RC" -ne 0 ]; then
  echo "GOV_STATUS=SUBMIT_FAILED exit=${COMPILE_RC} stage=COMPILE"
  exit 20
fi

OUT=$(docker exec "$SPARK" /opt/spark/bin/spark-submit \
  --master 'local[2]' --class com.xiaomi.eagle.gov.GovernanceJob \
  --jars /opt/governance/jars/mysql-connector-j.jar \
  --conf spark.ui.enabled=false --conf spark.sql.session.timeZone=Asia/Shanghai \
  --conf spark.sql.sources.partitionOverwriteMode=dynamic \
  /opt/governance/gov.jar \
  --mysql.url="jdbc:mysql://mysql:3306/${SCHEMA}?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true" \
  --mysql.user=root --mysql.password="${MYSQL_PWD_EFFECTIVE}" "${SAFE_GOV_ARGS[@]}" 2>&1)
STATUS=$?
set -e

echo "$OUT" | grep -E "^\[GOV\]|Exception|Caused by|ERROR" | tail -20 || true
if [ "$STATUS" -ne 0 ]; then
  echo "spark-submit 失败（exit=$STATUS），最后 30 行："
  echo "$OUT" | tail -30
  echo "GOV_STATUS=SUBMIT_FAILED exit=${STATUS}"
  exit 20
fi

VERSION=$(echo "$OUT" | sed -n 's/.*GOV_DONE version=\([0-9]*\).*/\1/p' | tail -1)
if [ -z "$VERSION" ]; then
  echo "没有产出治理版本：NO_NEW_ARCHIVES（无新归档且无待回流结论）"
  echo "GOV_STATUS=NO_NEW_ARCHIVES"
  exit 0
fi

# ④ 向 HiveServer2 注册新治理版本分区，并强制执行 SELECT COUNT(1) 验证分区可读（区分部分产出失败）。
cat > /tmp/gov-part.sql <<SQL
ALTER TABLE voicemind_gov.gov_comment ADD IF NOT EXISTS PARTITION (gov_version=${VERSION})
  LOCATION '/opt/governance/gov_comment/gov_version=${VERSION}';
ALTER TABLE voicemind_gov.gov_decision ADD IF NOT EXISTS PARTITION (gov_version=${VERSION})
  LOCATION '/opt/governance/gov_decision/gov_version=${VERSION}';
SQL
docker cp /tmp/gov-part.sql "$HIVE:/tmp/gov-part.sql" >/dev/null

set +e
REG_OUT=$(docker exec "$HIVE" sh -c "beeline -u jdbc:hive2://localhost:10000 -n hive -f /tmp/gov-part.sql" 2>&1)
REG_RC=$?
READ_OUT=$(docker exec "$HIVE" sh -c "beeline --silent=true --outputformat=csv2 -u jdbc:hive2://localhost:10000 -n hive \
  -e 'SELECT COUNT(1) AS cnt FROM voicemind_gov.gov_comment WHERE gov_version=${VERSION}'" 2>&1)
READ_RC=$?
set -e

PART_ROWS=$(echo "$READ_OUT" | grep -E '^[0-9]+$' | tail -1 || true)
if [ "$REG_RC" -ne 0 ] || [ "$READ_RC" -ne 0 ] || [ -z "$PART_ROWS" ]; then
  echo "$REG_OUT" | tail -20
  echo "$READ_OUT" | tail -20
  echo "GOV_VERSION=${VERSION}"
  echo "GOV_STATUS=HIVE_REGISTER_FAILED version=${VERSION}"
  exit 21
fi

# ⑤ 清理物理目录已不存在的历史失效分区元数据，保护全表查询稳定性。
EXISTING=$(docker exec "$HIVE" sh -c "beeline --silent=true -u jdbc:hive2://localhost:10000 -n hive \
  -e 'show partitions voicemind_gov.gov_comment'" 2>/dev/null \
  | sed -n 's/^| *gov_version=\([0-9]*\).*/\1/p' || true)
: > /tmp/gov-prune.sql
for v in $EXISTING; do
  if [ "$v" != "$VERSION" ] && ! docker exec "$HIVE" test -d "/opt/governance/gov_comment/gov_version=$v"; then
    echo "ALTER TABLE voicemind_gov.gov_comment DROP IF EXISTS PARTITION (gov_version=$v);" >> /tmp/gov-prune.sql
    echo "PRUNE_METADATA gov_version=$v (目录已不存在)"
  fi
done
if [ -s /tmp/gov-prune.sql ]; then
  docker cp /tmp/gov-prune.sql "$HIVE:/tmp/gov-prune.sql" >/dev/null
  docker exec "$HIVE" sh -c "beeline -u jdbc:hive2://localhost:10000 -n hive -f /tmp/gov-prune.sql" 2>&1 \
    | grep -E "No rows affected|Error" || true
fi

echo "GOV_VERSION=${VERSION}"
echo "GOV_STATUS=SUCCEEDED version=${VERSION} rows=${PART_ROWS}"
