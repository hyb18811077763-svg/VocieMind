package com.xiaomi.eagle.ai.v2.harness;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

/**
 * AI 会话级已验收分析成果快照（ai_analysis_snapshot），供按需日报分支 B3 复用。
 */
@Getter
@Setter
@Entity
@Table(name = "ai_analysis_snapshot",
        indexes = {
                @Index(name = "idx_ai_snap_session", columnList = "session_id,created_at"),
                @Index(name = "idx_ai_snap_req", columnList = "request_id")
        })
public class AnalysisSnapshotEntity {

    @Id
    @Column(length = 64)
    private String id;

    @Column(name = "session_id", nullable = false, length = 64)
    private String sessionId;

    @Column(name = "request_id", nullable = false, length = 64)
    private String requestId;

    @Column(name = "owner_hash", nullable = false, length = 64)
    private String ownerHash;

    @Column(name = "dataset_key", nullable = false, length = 160)
    private String datasetKey;

    @Column(name = "scope_key", length = 255)
    private String scopeKey;

    @Column(name = "skus_json", columnDefinition = "TEXT")
    private String skusJson;

    @Column(name = "start_date", length = 16)
    private String startDate;

    @Column(name = "end_date", length = 16)
    private String endDate;

    @Column(name = "data_version", length = 128)
    private String dataVersion;

    @Column(name = "metric_contract_version", length = 64)
    private String metricContractVersion;

    @Column(name = "result_version", length = 128)
    private String resultVersion;

    @Column(name = "data_snapshot_id", length = 64)
    private String dataSnapshotId;

    @Column(name = "findings_json", columnDefinition = "LONGTEXT", nullable = false)
    private String findingsJson;

    @Column(columnDefinition = "TEXT")
    private String conclusion;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
}
