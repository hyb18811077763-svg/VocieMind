package com.xiaomi.eagle.analytics;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

@Getter
@Setter
@Entity
@Table(name = "analytics_data_snapshot",
        indexes = {
                @Index(name = "idx_analytics_snap_scope", columnList = "scope_hash,data_version"),
                @Index(name = "idx_analytics_snap_exp", columnList = "expires_at")
        })
public class DataSnapshotEntity {

    @Id
    @Column(name = "snapshot_id", length = 64)
    private String snapshotId;

    @Column(name = "dataset_key", nullable = false, length = 160)
    private String datasetKey;

    @Column(name = "scope_hash", nullable = false, length = 128)
    private String scopeHash;

    @Column(name = "skus_json", columnDefinition = "TEXT", nullable = false)
    private String skusJson;

    @Column(name = "platforms_json", columnDefinition = "TEXT")
    private String platformsJson;

    @Column(name = "from_date", nullable = false, length = 16)
    private String fromDate;

    @Column(name = "to_date", nullable = false, length = 16)
    private String toDate;

    @Column(name = "metric_contract_version", nullable = false, length = 64)
    private String metricContractVersion;

    @Column(name = "policy_version", nullable = false, length = 64)
    private String policyVersion;

    @Column(name = "data_version", length = 128)
    private String dataVersion;

    @Column(name = "result_version", length = 128)
    private String resultVersion;

    @Column(name = "visibility_policy", nullable = false, length = 64)
    private String visibilityPolicy = "STANDARD";

    @Column(name = "content_digest", nullable = false, length = 128)
    private String contentDigest;

    @Column(name = "payload_json", columnDefinition = "LONGTEXT", nullable = false)
    private String payloadJson;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;
}
