-- VoiceMind 采集层 V3 —— 可靠性轮 Hive 增量 DDL（Hive 4.0.1）
--
-- 归档单元按 (dt, batch_id, archive_key) 三级分区，每个单元独占一个分区。
-- 写入统一用 INSERT OVERWRITE ... PARTITION (dt=..., batch_id=..., archive_key=...)：
-- 同一个键重写只覆盖自己那一份，不会追加出第二份（这是 Hive 侧幂等的根本保证）。
--
-- 旧版 raw_product / raw_comment（分区 dt, batch_id）保留不删，历史数据照旧可查；
-- 新的归档写入两张 *_archive 表，查询时按需 union。
--
-- 用法：beeline -u jdbc:hive2://127.0.0.1:10000 -f collect-v3-hive-reliability.sql

CREATE DATABASE IF NOT EXISTS voicemind_collect;

USE voicemind_collect;

CREATE TABLE IF NOT EXISTS raw_product_archive (
    task_id           BIGINT COMMENT '任务 ID',
    event_id          STRING COMMENT '事件 ID',
    result_key        STRING COMMENT '稳定结果标识',
    chunk_index       INT COMMENT '分片序号',
    source            STRING COMMENT '来源类型（HTTP 等）',
    source_product_id STRING COMMENT '来源商品 ID，只做追溯，不覆盖标准 SKU',
    source_title      STRING COMMENT '来源商品标题',
    collected_at      STRING COMMENT '采集时间（业务时区 ISO）',
    payload           STRING COMMENT '原始载荷'
)
    PARTITIONED BY (dt STRING COMMENT '采集业务日', batch_id BIGINT COMMENT '批次', archive_key STRING COMMENT '归档单元键 taskId:resultKey:chunkIndex')
    STORED AS TEXTFILE;

CREATE TABLE IF NOT EXISTS raw_comment_archive (
    task_id           BIGINT,
    event_id          STRING,
    result_key        STRING,
    chunk_index       INT,
    source            STRING,
    source_product_id STRING,
    source_comment_id STRING COMMENT '来源评论 ID，稳定明细键',
    content           STRING,
    publish_time      STRING,
    score             INT,
    collected_at      STRING,
    raw_payload       STRING
)
    PARTITIONED BY (dt STRING, batch_id BIGINT, archive_key STRING)
    STORED AS TEXTFILE;

-- 核对用：按归档单元取条数与明细 ID（分区裁剪，本地取数）
-- SELECT COUNT(*) FROM raw_comment_archive
--  WHERE dt='2026-11-24' AND batch_id=1 AND archive_key='1:task-1-a1b2c3d4:1';
-- SELECT source_comment_id FROM raw_comment_archive
--  WHERE dt='2026-11-24' AND batch_id=1 AND archive_key='1:task-1-a1b2c3d4:1';
