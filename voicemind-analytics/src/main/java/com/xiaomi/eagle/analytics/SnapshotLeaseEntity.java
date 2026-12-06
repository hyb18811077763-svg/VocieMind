package com.xiaomi.eagle.analytics;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

@Getter
@Setter
@Entity
@Table(name = "analytics_snapshot_lease",
        uniqueConstraints = @UniqueConstraint(name = "uk_analytics_lease_snap_ver",
                columnNames = {"snapshot_id", "report_version_id"}),
        indexes = @Index(name = "idx_analytics_lease_status", columnList = "snapshot_id,status"))
public class SnapshotLeaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "snapshot_id", nullable = false, length = 64)
    private String snapshotId;

    @Column(name = "report_version_id", nullable = false, length = 64)
    private String reportVersionId;

    @Column(nullable = false, length = 24)
    private String status = "ACTIVE";

    @Column(name = "lease_until", nullable = false)
    private LocalDateTime leaseUntil;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
