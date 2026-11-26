-- 采集来源管理 + 任务来源版本追溯（2026-11-26）
-- 目标库：voicemind_v3（生产同名库）。本地 ddl-auto=update 会自动建表，这里给生产走增量。
-- 不改旧表结构语义：只加列，不动既有数据；collect_task.source 放宽到 64 以容纳页面配置的来源标识。

CREATE TABLE IF NOT EXISTS collect_source (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    code            VARCHAR(40)  NOT NULL COMMENT '稳定来源标识：写进任务与归档，创建后不可改',
    name            VARCHAR(80)  NOT NULL COMMENT '显示名',
    platform        VARCHAR(32)  NOT NULL COMMENT '绑定平台（大写）；同一平台只允许一个来源',
    source_type     VARCHAR(16)  NOT NULL DEFAULT 'HTTP' COMMENT 'HTTP / MOCK',
    base_url        VARCHAR(512) DEFAULT NULL COMMENT '允许的目标前缀',
    target_template VARCHAR(1024) DEFAULT NULL COMMENT '目标模板，支持 {sku} 与 {date}',
    enabled         TINYINT(1)   NOT NULL DEFAULT 1,
    config_version  INT          NOT NULL DEFAULT 1 COMMENT '每次保存 +1，用于追溯排队时的地址版本',
    updated_by      VARCHAR(64)  DEFAULT NULL,
    note            TEXT         DEFAULT NULL,
    created_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_collect_source_code (code),
    UNIQUE KEY uk_collect_source_platform (platform),
    KEY idx_collect_source_enabled (enabled)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '受控评论采集来源';

-- 已排队任务要能说清「提交时用的是哪一版来源地址」
ALTER TABLE collect_task
    MODIFY COLUMN source VARCHAR(64) NOT NULL COMMENT '来源标识（如 demo / test-station）';

SET @col_exists := (SELECT COUNT(*) FROM information_schema.columns
                    WHERE table_schema = DATABASE() AND table_name = 'collect_task'
                      AND column_name = 'source_version');
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE collect_task ADD COLUMN source_version INT DEFAULT NULL COMMENT ''提交时的来源配置版本；0/空表示未记录'' AFTER source',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
