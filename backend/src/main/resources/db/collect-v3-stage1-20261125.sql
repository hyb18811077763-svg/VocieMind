-- =====================================================================================
-- 第一阶段采集管理（连续水位 / 范围规划 / 人工补偿 / 业务执行版本）增量脚本
--
-- 目标：可重复执行，兼容已有任务、执行记录与归档台账。
-- MySQL 8 没有 ADD COLUMN IF NOT EXISTS / CREATE INDEX IF NOT EXISTS，统一用
-- information_schema 判断 + PREPARE 执行；重复跑不会报错，也不会改动已有数据。
-- =====================================================================================

USE voicemind_v3;

-- ------------------------------------------------------------------ 工具过程
DROP PROCEDURE IF EXISTS add_column_if_missing;
DELIMITER $$
CREATE PROCEDURE add_column_if_missing(IN tbl VARCHAR(64), IN col VARCHAR(64), IN ddl VARCHAR(512))
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                   WHERE table_schema = DATABASE() AND table_name = tbl AND column_name = col) THEN
        SET @s = CONCAT('ALTER TABLE `', tbl, '` ADD COLUMN `', col, '` ', ddl);
        PREPARE stmt FROM @s;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
    END IF;
END$$
DELIMITER ;

DROP PROCEDURE IF EXISTS add_index_if_missing;
DELIMITER $$
CREATE PROCEDURE add_index_if_missing(IN tbl VARCHAR(64), IN idx VARCHAR(64), IN cols VARCHAR(256))
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.statistics
                   WHERE table_schema = DATABASE() AND table_name = tbl AND index_name = idx) THEN
        SET @s = CONCAT('ALTER TABLE `', tbl, '` ADD INDEX `', idx, '` (', cols, ')');
        PREPARE stmt FROM @s;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
    END IF;
END$$
DELIMITER ;

-- ------------------------------------------------------------------ 日级覆盖记录
-- 唯一键 (scope_key, biz_date) 是「重叠窗口/多实例并发只建一条任务」的最终防线
CREATE TABLE IF NOT EXISTS collect_coverage (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    scope_key    VARCHAR(160) NOT NULL COMMENT '平台|商品|采集类型',
    platform     VARCHAR(32)  NOT NULL,
    product_id   BIGINT       NOT NULL COMMENT 'dim_product.id（MySQL 商品维表稳定标识）',
    task_type    VARCHAR(16)  NOT NULL,
    biz_date     DATE         NOT NULL COMMENT '业务日（Asia/Shanghai）',
    task_id      BIGINT       NULL,
    batch_id     BIGINT       NULL,
    status       VARCHAR(24)  NOT NULL DEFAULT 'PLANNED' COMMENT 'PLANNED/COMPLETE/COMPLETE_EMPTY/GAP',
    planned_at   DATETIME     NOT NULL,
    verified_at  DATETIME     NULL,
    note         TEXT         NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_collect_coverage_day (scope_key, biz_date),
    KEY idx_collect_coverage_task (task_id),
    KEY idx_collect_coverage_batch (batch_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '采集日级覆盖记录';

-- ------------------------------------------------------------------ 连续水位
CREATE TABLE IF NOT EXISTS collect_watermark (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    scope_key      VARCHAR(160) NOT NULL,
    platform       VARCHAR(32)  NOT NULL,
    product_id     BIGINT       NOT NULL,
    task_type      VARCHAR(16)  NOT NULL,
    watermark_date DATE         NOT NULL COMMENT '最后一个连续完整的业务日',
    updated_at     DATETIME     NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_collect_watermark_scope (scope_key)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '采集连续水位';

-- ------------------------------------------------------------------ 任务：范围 / 业务日 / 业务版本
CALL add_column_if_missing('collect_task', 'scope_key',
    "VARCHAR(160) NULL COMMENT '平台|商品|采集类型，手工直提为空'");
CALL add_column_if_missing('collect_task', 'biz_date',
    "DATE NULL COMMENT '业务日（Asia/Shanghai）'");
CALL add_column_if_missing('collect_task', 'execution_version',
    "INT NOT NULL DEFAULT 1 COMMENT '业务执行版本：补偿 +1'");
CALL add_index_if_missing('collect_task', 'idx_collect_task_scope_day', '`scope_key`, `biz_date`');

-- ------------------------------------------------------------------ 归档台账：版本
CALL add_column_if_missing('collect_archive', 'execution_version',
    "INT NOT NULL DEFAULT 1 COMMENT '归档所属业务执行版本'");

-- ------------------------------------------------------------------ 执行记录：版本 + 唯一键改为 (task, version)
CALL add_column_if_missing('collect_execution', 'execution_version',
    "INT NOT NULL DEFAULT 1 COMMENT '业务执行版本：每轮执行一条记录'");

DROP PROCEDURE IF EXISTS replace_execution_unique;
DELIMITER $$
CREATE PROCEDURE replace_execution_unique()
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.statistics
               WHERE table_schema = DATABASE() AND table_name = 'collect_execution'
                 AND index_name = 'uk_collect_execution_task') THEN
        ALTER TABLE collect_execution DROP INDEX uk_collect_execution_task;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.statistics
                   WHERE table_schema = DATABASE() AND table_name = 'collect_execution'
                     AND index_name = 'uk_collect_execution_task_version') THEN
        ALTER TABLE collect_execution
            ADD UNIQUE KEY uk_collect_execution_task_version (task_id, execution_version);
    END IF;
END$$
DELIMITER ;
CALL replace_execution_unique();
DROP PROCEDURE IF EXISTS replace_execution_unique;

DROP PROCEDURE IF EXISTS add_column_if_missing;
DROP PROCEDURE IF EXISTS add_index_if_missing;

-- ------------------------------------------------------------------ 存量核对
-- 升级后执行：
--   SELECT execution_version, status, COUNT(*) FROM collect_task GROUP BY 1,2;
--   SELECT COUNT(*) FROM collect_task WHERE execution_version <> 1;   -- 应为 0
--   SELECT COUNT(*) FROM collect_coverage;                            -- 新表，应为 0
SELECT 'stage1 migration done' AS result;
