-- =============================================================================
-- VoiceMind 采集层 V3 增量 DDL（MySQL 8.0）
-- 库：voicemind（本机 127.0.0.1:13306）
--
-- 与 JPA 实体一一对应（collect.caifeng / collect.micrawler）。
-- 应用默认 ddl-auto=update 也能建表，这份脚本用于显式交付与生产库预建。
-- 全部为增量表，不改动既有业务表；回滚只需停入口，不要删数据。
-- =============================================================================

-- 1. 批次：一次提交一个批次，定时触发用 trigger_key 做时间窗幂等
CREATE TABLE IF NOT EXISTS collect_batch (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    batch_no      VARCHAR(64)  NOT NULL,
    trigger_type  VARCHAR(16)  NOT NULL COMMENT 'MANUAL / SCHEDULE',
    trigger_key   VARCHAR(128) NULL COMMENT '定时触发稳定键：schedule:{id}:{yyyyMMddHH}',
    status        VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/RUNNING/SUCCESS/PARTIAL/FAILED',
    total_tasks   INT          NOT NULL DEFAULT 0,
    success_tasks INT          NOT NULL DEFAULT 0,
    failed_tasks  INT          NOT NULL DEFAULT 0,
    remark        VARCHAR(512) NULL,
    message       VARCHAR(1024) NULL COMMENT '部分成功时记录成功/失败任务范围',
    created_at    DATETIME(6)  NOT NULL,
    finished_at   DATETIME(6)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_collect_batch_no (batch_no),
    UNIQUE KEY uk_collect_batch_trigger (trigger_key)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '采集批次（老板侧）';

-- 2. 任务：批次一对多；event_id 唯一，重复派发被数据库挡住
CREATE TABLE IF NOT EXISTS collect_task (
    id                 BIGINT        NOT NULL AUTO_INCREMENT,
    batch_id           BIGINT        NOT NULL,
    task_no            VARCHAR(64)   NOT NULL,
    client_key         VARCHAR(64)   NULL COMMENT '批次内业务键，用于依赖表达',
    task_type          VARCHAR(32)   NOT NULL COMMENT 'PRODUCT / COMMENT',
    source             VARCHAR(32)   NOT NULL COMMENT '受控数据源名（配置键）',
    target             VARCHAR(1024) NOT NULL COMMENT '外部目标 URL',
    product_id         BIGINT        NULL COMMENT '标准商品 ID（关联候选，不覆盖 SKU）',
    product_title      VARCHAR(512)  NULL,
    depends_on_task_id BIGINT        NULL,
    max_items          INT           NOT NULL DEFAULT 50,
    status             VARCHAR(16)   NOT NULL DEFAULT 'PENDING'
        COMMENT 'PENDING/DISPATCHED/RUNNING/SUCCESS/PARTIAL/FAILED/BLOCKED',
    attempt            INT           NOT NULL DEFAULT 0,
    event_id           VARCHAR(64)   NULL,
    error_code         VARCHAR(64)   NULL,
    error_message      TEXT          NULL,
    result_key         VARCHAR(128)  NULL,
    archived_comments  INT           NOT NULL DEFAULT 0,
    archived_products  INT           NOT NULL DEFAULT 0,
    dispatched_at      DATETIME(6)   NULL,
    started_at         DATETIME(6)   NULL,
    finished_at        DATETIME(6)   NULL,
    created_at         DATETIME(6)   NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_collect_task_no (task_no),
    UNIQUE KEY uk_collect_task_event (event_id),
    KEY idx_collect_task_batch (batch_id),
    KEY idx_collect_task_depends (depends_on_task_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '采集子任务（老板侧）';

-- 3. 派发 Outbox：任务消息先落库再发送，Broker 抖动不丢任务
CREATE TABLE IF NOT EXISTS collect_outbox (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    event_id        VARCHAR(64)  NOT NULL,
    task_id         BIGINT       NOT NULL,
    batch_id        BIGINT       NOT NULL,
    topic           VARCHAR(128) NOT NULL,
    message         LONGTEXT     NOT NULL,
    status          VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/SENDING/SENT/FAILED',
    attempts        INT          NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6)  NOT NULL,
    last_error      TEXT         NULL,
    created_at      DATETIME(6)  NOT NULL,
    sent_at         DATETIME(6)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_collect_outbox_event (event_id),
    KEY idx_collect_outbox_state (status, next_attempt_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '任务派发 Outbox';

-- 4. 归档台账：Hive 与 MySQL 两个提交边界之间的锚点
CREATE TABLE IF NOT EXISTS collect_archive (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    task_id      BIGINT       NOT NULL,
    batch_id     BIGINT       NOT NULL,
    result_key   VARCHAR(128) NOT NULL,
    chunk_index  INT          NOT NULL DEFAULT 1,
    chunk_total  INT          NOT NULL DEFAULT 1,
    event_id     VARCHAR(64)  NOT NULL,
    dt           VARCHAR(16)  NOT NULL COMMENT 'Hive 分区：采集业务日（北京时间）',
    hive_batch_id BIGINT      NOT NULL COMMENT 'Hive 分区：批次',
    product_rows INT          NOT NULL DEFAULT 0,
    comment_rows INT          NOT NULL DEFAULT 0,
    status       VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/VERIFIED/FAILED',
    attempts     INT          NOT NULL DEFAULT 0,
    last_error   VARCHAR(1024) NULL,
    created_at   DATETIME(6)  NOT NULL,
    archived_at  DATETIME(6)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_collect_archive_key (task_id, result_key, chunk_index),
    KEY idx_collect_archive_task (task_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = 'Hive 归档台账（去重与重放依据）';

-- 5. 员工执行记录：task_id 唯一，重复投递不重复抓取
CREATE TABLE IF NOT EXISTS collect_execution (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    task_id      BIGINT       NOT NULL,
    batch_id     BIGINT       NOT NULL,
    event_id     VARCHAR(64)  NOT NULL,
    status       VARCHAR(16)  NOT NULL DEFAULT 'RUNNING' COMMENT 'RUNNING/COMPLETED/FAILED',
    attempts     INT          NOT NULL DEFAULT 1,
    result_key   VARCHAR(128) NULL,
    message      VARCHAR(512) NULL,
    started_at   DATETIME(6)  NOT NULL,
    heartbeat_at DATETIME(6)  NOT NULL,
    finished_at  DATETIME(6)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_collect_execution_task (task_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '员工执行记录（可恢复/可接管）';

-- 6. 结果 Outbox：员工先落库再发送，Broker 恢复后补发
CREATE TABLE IF NOT EXISTS collect_result_outbox (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    event_id        VARCHAR(64)  NOT NULL,
    task_id         BIGINT       NOT NULL,
    batch_id        BIGINT       NOT NULL,
    topic           VARCHAR(128) NOT NULL,
    message         LONGTEXT     NOT NULL,
    status          VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/SENDING/SENT/FAILED',
    attempts        INT          NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6)  NOT NULL,
    last_error      TEXT         NULL,
    created_at      DATETIME(6)  NOT NULL,
    sent_at         DATETIME(6)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_collect_result_outbox_event (event_id),
    KEY idx_collect_result_outbox_state (status, next_attempt_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '结果待发送记录（员工侧）';
