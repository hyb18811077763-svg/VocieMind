-- VoiceMind V2.1 additive schema (MySQL 8 / Hibernate 6 validate compatible)
-- Never drop or alter existing tables; safe to execute repeatedly.

CREATE TABLE IF NOT EXISTS report_outbox (
    id BIGINT NOT NULL AUTO_INCREMENT,
    event_id VARCHAR(128) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    exchange_name VARCHAR(128) NOT NULL,
    routing_key VARCHAR(128) NOT NULL,
    aggregate_id VARCHAR(64) NULL,
    aggregate_version BIGINT NOT NULL DEFAULT 1,
    payload LONGTEXT NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    attempts INT NOT NULL DEFAULT 0,
    last_attempt_id VARCHAR(64) NULL,
    last_error VARCHAR(500) NULL,
    next_attempt_at DATETIME(6) NULL,
    sent_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_report_outbox_event (event_id),
    KEY idx_report_outbox_due (status, next_attempt_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS notify_consume_log (
    id BIGINT NOT NULL AUTO_INCREMENT,
    event_id VARCHAR(128) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    consumer_group VARCHAR(64) NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'PROCESSED',
    processed_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_notify_consume_event (event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS notify_inbox_message (
    id BIGINT NOT NULL AUTO_INCREMENT,
    event_id VARCHAR(128) NOT NULL,
    report_id BIGINT NOT NULL,
    report_version_id BIGINT NOT NULL,
    report_type VARCHAR(24) NOT NULL,
    mode VARCHAR(24) NOT NULL,
    report_scope_ref VARCHAR(255) NOT NULL,
    receiver_user_id VARCHAR(128) NOT NULL,
    title VARCHAR(255) NOT NULL,
    summary VARCHAR(500) NULL,
    read_status TINYINT(1) NOT NULL DEFAULT 0,
    read_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_notify_inbox_ver_user (report_version_id, receiver_user_id),
    KEY idx_notify_inbox_user_read (receiver_user_id, read_status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS ai_analysis_snapshot (
    id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    request_id VARCHAR(64) NOT NULL,
    owner_hash VARCHAR(64) NOT NULL,
    dataset_key VARCHAR(160) NOT NULL,
    scope_key VARCHAR(255) NULL,
    skus_json TEXT NULL,
    start_date VARCHAR(16) NULL,
    end_date VARCHAR(16) NULL,
    data_version VARCHAR(128) NULL,
    metric_contract_version VARCHAR(64) NULL,
    result_version VARCHAR(128) NULL,
    data_snapshot_id VARCHAR(64) NULL,
    findings_json LONGTEXT NOT NULL,
    conclusion TEXT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_ai_snap_session (session_id, created_at),
    KEY idx_ai_snap_req (request_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS analytics_data_snapshot (
    snapshot_id VARCHAR(64) NOT NULL,
    dataset_key VARCHAR(160) NOT NULL,
    scope_hash VARCHAR(128) NOT NULL,
    skus_json TEXT NOT NULL,
    platforms_json TEXT NULL,
    from_date VARCHAR(16) NOT NULL,
    to_date VARCHAR(16) NOT NULL,
    metric_contract_version VARCHAR(64) NOT NULL,
    policy_version VARCHAR(64) NOT NULL,
    data_version VARCHAR(128) NULL,
    result_version VARCHAR(128) NULL,
    visibility_policy VARCHAR(64) NOT NULL DEFAULT 'STANDARD',
    content_digest VARCHAR(128) NOT NULL,
    payload_json LONGTEXT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    PRIMARY KEY (snapshot_id),
    KEY idx_analytics_snap_scope (scope_hash, data_version),
    KEY idx_analytics_snap_exp (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS analytics_snapshot_lease (
    id BIGINT NOT NULL AUTO_INCREMENT,
    snapshot_id VARCHAR(64) NOT NULL,
    report_version_id VARCHAR(64) NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'ACTIVE',
    lease_until DATETIME(6) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_analytics_lease_snap_ver (snapshot_id, report_version_id),
    KEY idx_analytics_lease_status (snapshot_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
