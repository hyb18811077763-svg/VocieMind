-- 前四层交付：Spark 治理 / 人工回流的 MySQL 增量脚本（可重复执行）
-- 幂等写法：CREATE TABLE IF NOT EXISTS + 唯一键；不删表、不改存量数据。
-- 表用途：
--   gov_archive_progress 一条已核验归档一行，是「重复运行不重复处理」的进度锚点
--   gov_run              每次治理运行一行（治理版本单调递增，Hive 分区按版本切）
--   gov_review           待人工复核 / 已确认结论；Spark 下一轮读它重算

CREATE TABLE IF NOT EXISTS gov_archive_progress (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  archive_key VARCHAR(200) NOT NULL COMMENT 'Hive 归档键，也是 Hive 分区值',
  task_id BIGINT NULL,
  execution_version INT NULL,
  batch_id BIGINT NULL,
  dt VARCHAR(20) NULL,
  comment_rows INT NOT NULL DEFAULT 0,
  status VARCHAR(24) NOT NULL COMMENT 'PROCESSED / PENDING_REFLOW / FAILED',
  gov_version INT NULL COMMENT '最后一次处理它的治理版本',
  pending_review_key VARCHAR(160) NULL COMMENT '触发重算的人工结论',
  attempts INT NOT NULL DEFAULT 0,
  last_error VARCHAR(500) NULL,
  updated_at DATETIME NULL,
  UNIQUE KEY uk_gov_progress_archive (archive_key),
  KEY idx_gov_progress_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='治理进度：按已核验归档登记';

CREATE TABLE IF NOT EXISTS gov_run (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  run_key VARCHAR(64) NOT NULL,
  gov_version INT NOT NULL,
  archives INT NOT NULL DEFAULT 0,
  raw_rows INT NOT NULL DEFAULT 0,
  pass_rows INT NOT NULL DEFAULT 0,
  review_rows INT NOT NULL DEFAULT 0,
  rejected_rows INT NOT NULL DEFAULT 0,
  dup_rows INT NOT NULL DEFAULT 0,
  status VARCHAR(20) NOT NULL,
  note VARCHAR(300) NULL,
  started_at DATETIME NULL,
  finished_at DATETIME NULL,
  UNIQUE KEY uk_gov_run_key (run_key),
  UNIQUE KEY uk_gov_run_version (gov_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='治理运行台账';

CREATE TABLE IF NOT EXISTS gov_review (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  review_key VARCHAR(160) NOT NULL COMMENT 'archive|source|comment 的稳定派生键',
  archive_key VARCHAR(200) NULL,
  task_id BIGINT NULL,
  execution_version INT NULL,
  batch_id BIGINT NULL,
  source VARCHAR(40) NULL,
  source_product_id VARCHAR(80) NULL,
  source_comment_id VARCHAR(120) NULL,
  sku VARCHAR(80) NULL,
  content TEXT NULL,
  publish_time VARCHAR(40) NULL,
  risk_flags VARCHAR(300) NOT NULL,
  status VARCHAR(20) NOT NULL COMMENT 'PENDING / CONFIRMED / APPLIED / SUPERSEDED',
  decision_sku VARCHAR(80) NULL,
  decision_note VARCHAR(300) NULL,
  decided_by VARCHAR(80) NULL,
  decided_at DATETIME NULL,
  gov_version INT NULL,
  applied_gov_version INT NULL,
  created_at DATETIME NULL,
  updated_at DATETIME NULL,
  UNIQUE KEY uk_gov_review_key (review_key),
  KEY idx_gov_review_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='治理风险的人工复核与结论';
