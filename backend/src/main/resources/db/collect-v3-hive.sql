-- =============================================================================
-- VoiceMind 采集层 V3 Hive 归档表（Hive 4.0.1，库 voicemind_collect）
-- 时区：分区 dt 按北京时间（Asia/Shanghai）的采集业务日切分
-- 格式：TEXTFILE，行分隔为换行，字段分隔为默认 0x01；写入前清洗换行与引号
--
-- 应用首次归档时会自动执行同样的 DDL（HiveArchiveService.ensureSchema），
-- 这份脚本用于显式交付、手工核对与重建。
-- =============================================================================

CREATE DATABASE IF NOT EXISTS voicemind_collect;

-- 原始商品：保留来源商品 ID，不与 MySQL 标准商品维表混用
CREATE TABLE IF NOT EXISTS voicemind_collect.raw_product (
    task_id           BIGINT,
    event_id          STRING,
    source            STRING,
    source_product_id STRING,
    source_title      STRING,
    collected_at      STRING,
    payload           STRING
)
PARTITIONED BY (dt STRING, batch_id BIGINT)
STORED AS TEXTFILE;

-- 原始评论：字段与 RawComment 对齐，另存来源商品 ID 便于按批次回溯
CREATE TABLE IF NOT EXISTS voicemind_collect.raw_comment (
    task_id           BIGINT,
    event_id          STRING,
    source            STRING,
    source_product_id STRING,
    source_comment_id STRING,
    content           STRING,
    publish_time      STRING,
    score             INT,
    collected_at      STRING,
    raw_payload       STRING
)
PARTITIONED BY (dt STRING, batch_id BIGINT)
STORED AS TEXTFILE;
