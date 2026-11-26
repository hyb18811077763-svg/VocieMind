-- VoiceMind 定时采集 —— 计划触发痕迹增量迁移（MySQL 8.0+）
--
-- 目的：在 ops_crawl_schedule 上补两列，记录「最近一次触发提交了哪个批次」和触发结果。
--       这两列只描述提交事实；抓取与归档是否成功仍读 collect_batch / collect_task。
-- 特性：可重复执行（information_schema 判重后 ALTER），不删旧数据、不改旧列。
-- 用法：mysql -h127.0.0.1 -P13306 -u<user> -p <schema> < schedule-trigger-20261126.sql

DROP PROCEDURE IF EXISTS schedule_add_column;

DELIMITER $$
CREATE PROCEDURE schedule_add_column(IN tbl VARCHAR(64), IN col VARCHAR(64), IN ddl VARCHAR(255))
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                   WHERE table_schema = DATABASE() AND table_name = tbl AND column_name = col) THEN
        SET @ddl = CONCAT('ALTER TABLE `', tbl, '` ADD COLUMN `', col, '` ', ddl);
        PREPARE stmt FROM @ddl;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
    END IF;
END$$
DELIMITER ;

CALL schedule_add_column('ops_crawl_schedule', 'last_batch_id',
    'BIGINT NULL COMMENT ''最近一次触发提交的批次 ID（只表示已提交）''');
CALL schedule_add_column('ops_crawl_schedule', 'last_trigger_status',
    'VARCHAR(32) NULL COMMENT ''最近一次触发结果：SUBMITTED/DEDUPED/SKIPPED_EMPTY/FAILED''');

DROP PROCEDURE IF EXISTS schedule_add_column;
