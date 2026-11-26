-- =============================================================================
-- L7 报告发布 V2：幂等周期键 / 冻结 AI 配置 / 内容摘要 / 不可变快照引用
--
-- 幂等：MySQL 8 的 ADD COLUMN 不支持 IF NOT EXISTS，这里用 information_schema 判重，
-- 重复执行不会报错（与 report-file-20261125.sql 一起构成可在生产反复跑的迁移）。
-- =============================================================================
DROP PROCEDURE IF EXISTS `vm_add_column`;
DROP PROCEDURE IF EXISTS `vm_add_index`;

DELIMITER $$

CREATE PROCEDURE `vm_add_column`(IN p_table VARCHAR(64), IN p_column VARCHAR(64), IN p_ddl VARCHAR(512))
BEGIN
  IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = p_table AND COLUMN_NAME = p_column) THEN
    SET @vm_sql = CONCAT('ALTER TABLE `', p_table, '` ADD COLUMN ', p_ddl);
    PREPARE vm_stmt FROM @vm_sql;
    EXECUTE vm_stmt;
    DEALLOCATE PREPARE vm_stmt;
  END IF;
END$$

CREATE PROCEDURE `vm_add_index`(IN p_table VARCHAR(64), IN p_index VARCHAR(64), IN p_ddl VARCHAR(512))
BEGIN
  IF NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS
                 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = p_table AND INDEX_NAME = p_index) THEN
    SET @vm_sql = CONCAT('ALTER TABLE `', p_table, '` ADD ', p_ddl);
    PREPARE vm_stmt FROM @vm_sql;
    EXECUTE vm_stmt;
    DEALLOCATE PREPARE vm_stmt;
  END IF;
END$$

DELIMITER ;

-- 任务：周期键（DAILY=业务日，WEEKLY=ISO 周）+ 首次领取时冻结的 AI 配置 + 等待复查次数
CALL vm_add_column('report_job', 'period_key', '`period_key` VARCHAR(32) NULL COMMENT ''周期键：DAILY=yyyy-MM-dd，WEEKLY=yyyy-Www''');
CALL vm_add_column('report_job', 'ai_config_snapshot', '`ai_config_snapshot` MEDIUMTEXT NULL COMMENT ''首轮冻结的 AI 配置 JSON''');
CALL vm_add_column('report_job', 'ai_config_version', '`ai_config_version` VARCHAR(255) NULL COMMENT ''冻结配置版本（模型/提示词/阈值整串，与 report_run.config_version 同宽）''');
CALL vm_add_column('report_job', 'wait_checks', '`wait_checks` INT NOT NULL DEFAULT 0 COMMENT ''等待数据的复查次数（有限次）''');
CALL vm_add_index('report_job', 'uk_report_job_period',
  'UNIQUE KEY `uk_report_job_period` (`report_type`, `scope_key`, `period_key`)');

-- 版本：PREPARING/PUBLISHED 两阶段 + 正文摘要 + 不可变快照引用与步骤
CALL vm_add_column('report_version', 'status', '`status` VARCHAR(16) NOT NULL DEFAULT ''PUBLISHED'' COMMENT ''PREPARING/PUBLISHED''');
CALL vm_add_column('report_version', 'content_digest', '`content_digest` CHAR(64) NULL COMMENT ''正文 SHA-256''');
CALL vm_add_column('report_version', 'snapshot_ref', '`snapshot_ref` VARCHAR(160) NULL COMMENT ''不可变数据快照文档 ID''');
CALL vm_add_column('report_version', 'snapshot_sha256', '`snapshot_sha256` CHAR(64) NULL COMMENT ''不可变数据快照摘要''');
CALL vm_add_column('report_version', 'snapshot_steps', '`snapshot_steps` TEXT NULL COMMENT ''快照各步骤记录（JSON 数组）''');
CALL vm_add_index('report_version', 'idx_report_version_status',
  'KEY `idx_report_version_status` (`record_id`, `status`, `version_no`)');

-- 不可变数据快照文档（关系库兜底实现；MongoDB 模式写 report_snapshots 集合）
CREATE TABLE IF NOT EXISTS `report_snapshot_doc` (
  `id`         BIGINT       NOT NULL AUTO_INCREMENT,
  `doc_id`     VARCHAR(160) NOT NULL COMMENT '文档 ID（= report_version.id）',
  `sha256`     CHAR(64)     NOT NULL COMMENT '快照 JSON 摘要，同 ID 不同摘要即冲突',
  `body`       MEDIUMTEXT   NOT NULL COMMENT '快照 JSON（只写一次，不改写）',
  `created_at` DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_report_snapshot_doc` (`doc_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '报告数据快照不可变文档';

DROP PROCEDURE IF EXISTS `vm_add_column`;
DROP PROCEDURE IF EXISTS `vm_add_index`;