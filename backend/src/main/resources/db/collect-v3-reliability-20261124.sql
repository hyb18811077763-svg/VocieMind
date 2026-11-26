-- VoiceMind 采集层 V3 —— 可靠性轮增量迁移（MySQL 8.0+）
--
-- 目的：在已有 collect_* 表上补齐可靠性修复所需的列与索引，保留旧任务与旧台账。
-- 特性：可重复执行。MySQL 8 不支持 ADD COLUMN IF NOT EXISTS，这里用 information_schema
--       判断后再执行，重复跑不会报错、不会丢数据。
-- 用法：mysql -h127.0.0.1 -P13306 -u<user> -p <schema> < collect-v3-reliability-20261124.sql
--       演练请用测试 schema（如 voicemind_v3），不要直接对生产库执行。

-- ---------------------------------------------------------------- 幂等 DDL 工具
DROP PROCEDURE IF EXISTS collect_v3_add_column;
DROP PROCEDURE IF EXISTS collect_v3_add_index;

DELIMITER $$
CREATE PROCEDURE collect_v3_add_column(IN tbl VARCHAR(64), IN col VARCHAR(64), IN ddl VARCHAR(255))
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                   WHERE table_schema = DATABASE() AND table_name = tbl AND column_name = col) THEN
        SET @ddl = CONCAT('ALTER TABLE `', tbl, '` ADD COLUMN `', col, '` ', ddl);
        PREPARE stmt FROM @ddl;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
    END IF;
END$$

CREATE PROCEDURE collect_v3_add_index(IN tbl VARCHAR(64), IN idx VARCHAR(64), IN ddl VARCHAR(255))
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.statistics
                   WHERE table_schema = DATABASE() AND table_name = tbl AND index_name = idx) THEN
        SET @ddl = CONCAT('ALTER TABLE `', tbl, '` ADD ', ddl);
        PREPARE stmt FROM @ddl;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
    END IF;
END$$
DELIMITER ;

-- ---------------------------------------------------------------- ① 任务终态一致提交
-- 批次总截止时间：超时仍未终结的任务由老板侧对账收敛，批次不会永久 RUNNING。
CALL collect_v3_add_column('collect_batch', 'deadline_at', 'DATETIME(6) NULL COMMENT ''批次总截止时间''');

-- ---------------------------------------------------------------- ③ 归档按稳定键重放
-- 归档键 taskId:resultKey:chunkIndex，同时是 Hive 分区值；仅靠 MySQL 唯一索引挡不住 Hive 追加。
CALL collect_v3_add_column('collect_archive', 'archive_key', 'VARCHAR(200) NOT NULL DEFAULT '''' COMMENT ''稳定归档键，Hive 分区值''');
CALL collect_v3_add_column('collect_archive', 'expected_comments', 'INT NOT NULL DEFAULT 0 COMMENT ''预期评论条数''');
CALL collect_v3_add_column('collect_archive', 'expected_products', 'INT NOT NULL DEFAULT 0 COMMENT ''预期商品条数''');
CALL collect_v3_add_column('collect_archive', 'payload_digest', 'VARCHAR(64) NULL COMMENT ''载荷 SHA-256，用于拒绝同键不同内容''');
CALL collect_v3_add_column('collect_archive', 'claim_owner', 'VARCHAR(64) NULL COMMENT ''归档领取者''');
CALL collect_v3_add_column('collect_archive', 'claim_expires_at', 'DATETIME(6) NULL COMMENT ''领取租约到期，过期可接管''');
CALL collect_v3_add_column('collect_archive', 'last_error', 'VARCHAR(1024) NULL COMMENT ''最近一次归档失败原因''');
CALL collect_v3_add_index('collect_archive', 'uk_collect_archive_unit',
    'UNIQUE KEY `uk_collect_archive_unit` (`task_id`, `result_key`, `chunk_index`)');

-- 旧台账补 archive_key：存量数据按同样的规则回填，保证重放能命中同一归档单元。
UPDATE collect_archive
SET archive_key = CONCAT(task_id, ':', result_key, ':', chunk_index)
WHERE archive_key = '' OR archive_key IS NULL;

-- ---------------------------------------------------------------- ② 员工执行权与结果送达
CALL collect_v3_add_column('collect_execution', 'generation', 'INT NOT NULL DEFAULT 1 COMMENT ''执行代次，接管 +1，旧执行者写不进''');
CALL collect_v3_add_column('collect_execution', 'lease_until', 'DATETIME(6) NULL COMMENT ''执行租约到期，过期允许接管''');

CALL collect_v3_add_column('collect_result_outbox', 'result_status', 'VARCHAR(16) NULL COMMENT ''结果判定 SUCCESS/FAILED''');
CALL collect_v3_add_column('collect_result_outbox', 'failure_class', 'VARCHAR(48) NULL COMMENT ''无法送达时的分类，供老板侧对账''');
CALL collect_v3_add_column('collect_result_outbox', 'replay_count', 'INT NOT NULL DEFAULT 0 COMMENT ''人工/对账重放次数''');
CALL collect_v3_add_column('collect_result_outbox', 'delivered_at', 'DATETIME(6) NULL COMMENT ''确认送达时间''');

-- 派发事件用稳定业务键：重投/对账不得重复下发
CALL collect_v3_add_index('collect_outbox', 'uk_collect_outbox_event',
    'UNIQUE KEY `uk_collect_outbox_event` (`event_id`)');
CALL collect_v3_add_index('collect_result_outbox', 'uk_collect_result_outbox_event',
    'UNIQUE KEY `uk_collect_result_outbox_event` (`event_id`)');

-- ---------------------------------------------------------------- 留痕
CREATE TABLE IF NOT EXISTS `collect_audit_log` (
    `id`         BIGINT       NOT NULL AUTO_INCREMENT,
    `task_id`    BIGINT       NULL,
    `batch_id`   BIGINT       NULL,
    `kind`       VARCHAR(48)  NOT NULL COMMENT 'DISPATCH_FAILED/COLLECT_FAILED/RESULT_DELIVERY_FAILED/HIVE_ARCHIVE_FAILED/LATE_RESULT/ARCHIVE_KEY_CONFLICT/...',
    `detail`     TEXT         NULL,
    `actor`      VARCHAR(32)  NULL COMMENT 'consumer/employee/outbox/deadline/reconcile/archive',
    `created_at` DATETIME(6)  NOT NULL,
    PRIMARY KEY (`id`),
    KEY `idx_collect_audit_task` (`task_id`),
    KEY `idx_collect_audit_kind` (`kind`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '采集层异常与迟到消息留痕';

-- ---------------------------------------------------------------- 清理工具过程
DROP PROCEDURE IF EXISTS collect_v3_add_column;
DROP PROCEDURE IF EXISTS collect_v3_add_index;
