#!/bin/bash
# 治理作业一键运行：编译（容器内 javac）→ spark-submit → 注册 Hive 分区 → 打印结果。
# 为什么编译也在容器里：本机没装 Spark，容器的 /opt/spark/jars 就是最省事、版本最准的 classpath。
set -euo pipefail

PROJ="/Users/hanyongbo/Downloads/AI03就业_副本/项目一-感知未来客户之声智能平台/VoiceMind（声智）— AI 客户之声数据智能平台"
INFRA="/Users/hanyongbo/就业项目/voicemind-infra"
SPARK=voicemind-infra-spark-master-1
HIVE=voicemind-infra-hive-1
SCHEMA="${SCHEMA:-voicemind_v3}"

set -a; . "$INFRA/.env"; set +a

# 1) 源码与驱动进共享卷（Spark 与 HS2 都挂载 /opt/governance）
docker exec "$SPARK" mkdir -p /opt/governance/src /opt/governance/build /opt/governance/jars
docker cp "$PROJ/spark-governance/src/main/java/com/xiaomi/eagle/gov/GovernanceJob.java" \
  "$SPARK:/opt/governance/src/GovernanceJob.java" >/dev/null
if ! docker exec "$SPARK" test -f /opt/governance/jars/mysql-connector-j.jar; then
  docker cp "$HOME/.m2/repository/com/mysql/mysql-connector-j/9.7.0/mysql-connector-j-9.7.0.jar" \
    "$SPARK:/opt/governance/jars/mysql-connector-j.jar" >/dev/null
fi

# 2) 编译 + 打包（-proc:none：Spark 的 jars 里没有注解处理器，也不需要）
docker exec "$SPARK" sh -c 'rm -rf /opt/governance/build/* && cd /opt/governance && \
  javac -proc:none -cp "/opt/spark/jars/*:/opt/governance/jars/mysql-connector-j.jar" -d build src/GovernanceJob.java && \
  cd build && jar cf /opt/governance/gov.jar .'

# 3) 提交（local 模式跑在 spark-master 容器里，避免 master/worker 内存争抢）
set +e
OUT=$(docker exec "$SPARK" /opt/spark/bin/spark-submit \
  --master 'local[2]' --class com.xiaomi.eagle.gov.GovernanceJob \
  --jars /opt/governance/jars/mysql-connector-j.jar \
  --conf spark.ui.enabled=false --conf spark.sql.session.timeZone=Asia/Shanghai \
  --conf spark.sql.sources.partitionOverwriteMode=dynamic \
  /opt/governance/gov.jar \
  --mysql.url="jdbc:mysql://mysql:3306/${SCHEMA}?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true" \
  --mysql.user=root --mysql.password="$MYSQL_ROOT_PASSWORD" ${GOV_ARGS:-} 2>&1)
STATUS=$?
set -e
echo "$OUT" | grep -E "^\[GOV\]|Exception|Caused by|ERROR" | tail -20
if [ "$STATUS" -ne 0 ]; then
  echo "spark-submit 失败（exit=$STATUS），最后 30 行："
  echo "$OUT" | tail -30
  exit 1
fi

VERSION=$(echo "$OUT" | sed -n 's/.*GOV_DONE version=\([0-9]*\).*/\1/p' | tail -1)
if [ -z "$VERSION" ]; then
  echo "没有产出治理版本：可能是 NO_NEW_ARCHIVES（无新归档且无待回流结论）"
  exit 0
fi

# 4) 把新版本分区注册给 HiveServer2（外部表 + 指定 LOCATION，Spark 不碰 metastore）
cat > /tmp/gov-part.sql <<SQL
ALTER TABLE voicemind_gov.gov_comment ADD IF NOT EXISTS PARTITION (gov_version=${VERSION})
  LOCATION '/opt/governance/gov_comment/gov_version=${VERSION}';
ALTER TABLE voicemind_gov.gov_decision ADD IF NOT EXISTS PARTITION (gov_version=${VERSION})
  LOCATION '/opt/governance/gov_decision/gov_version=${VERSION}';
SQL
docker cp /tmp/gov-part.sql "$HIVE:/tmp/gov-part.sql" >/dev/null
docker exec "$HIVE" sh -c "beeline -u jdbc:hive2://localhost:10000 -n hive -f /tmp/gov-part.sql" 2>&1 \
  | grep -E "No rows affected|Error" || true
# 5) 清理「元数据在、目录没了」的旧分区
#    为什么必须有：Hive 一旦登记了不存在的 LOCATION，任何全表查询（包括 select max(gov_version)）
#    都会以 Input path does not exist 失败，把整个 NLP 调度带崩。
#    只删元数据、不删目录：物理历史仍在磁盘上，能查能审计。
EXISTING=$(docker exec "$HIVE" sh -c "beeline --silent=true -u jdbc:hive2://localhost:10000 -n hive \
  -e 'show partitions voicemind_gov.gov_comment'" 2>/dev/null \
  | sed -n 's/^| *gov_version=\([0-9]*\).*/\1/p')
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
