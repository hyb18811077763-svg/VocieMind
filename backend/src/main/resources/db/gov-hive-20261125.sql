-- 前四层交付：治理结果 Hive 库/表（可重复执行）
-- 为什么是「外部表 + 指定 LOCATION」：
--   HS2 用的是内嵌 Derby metastore，Spark 无法共享元数据；治理结果由 Spark 落 Parquet 到
--   /opt/governance（Spark 与 HS2 都挂载的可写卷），再在这里注册外部表读同一份文件。
CREATE DATABASE IF NOT EXISTS voicemind_gov
  COMMENT 'Spark 治理结果域：原始归档 -> 治理记录' LOCATION '/opt/governance/voicemind_gov.db';

CREATE EXTERNAL TABLE IF NOT EXISTS voicemind_gov.gov_comment (
  archive_key STRING,
  task_id BIGINT,
  execution_version INT,
  batch_id BIGINT,
  dt STRING,
  source STRING,
  source_product_id STRING,
  source_comment_id STRING,
  content STRING,
  publish_time STRING,
  publish_time_norm STRING,
  score INT,
  collected_at STRING,
  sku STRING,
  dedupe_status STRING COMMENT 'UNIQUE / DUP_SAME_IDENTITY',
  duplicate_of STRING,
  fingerprint STRING,
  simhash STRING,
  risk_flags STRING,
  gate STRING COMMENT 'PASS / REVIEW / REJECTED',
  gate_reason STRING,
  rule_version STRING,
  gov_at STRING
)
COMMENT '治理结果：一条原始评论一行，按治理版本分区保留历史'
PARTITIONED BY (gov_version INT)
STORED AS PARQUET
LOCATION '/opt/governance/gov_comment';

-- 人工结论回流时 Spark 会重算整批，新版本分区里同一 review 会带 decision 元信息，
-- 因此再加一张「结论快照」表，供 Vue 与审计回看（写入方式与上表相同）。
CREATE EXTERNAL TABLE IF NOT EXISTS voicemind_gov.gov_decision (
  review_key STRING,
  archive_key STRING,
  source_comment_id STRING,
  sku STRING,
  risk_flags STRING,
  decision_note STRING,
  decided_by STRING,
  decided_at STRING
)
PARTITIONED BY (gov_version INT)
STORED AS PARQUET
LOCATION '/opt/governance/gov_decision';
