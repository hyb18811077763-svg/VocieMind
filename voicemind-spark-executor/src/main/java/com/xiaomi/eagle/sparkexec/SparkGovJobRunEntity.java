package com.xiaomi.eagle.sparkexec;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

@Getter
@Setter
@Entity
@Table(name = "spark_gov_job_run",
        indexes = {
                @Index(name = "idx_spark_gov_status_lease", columnList = "status,lease_until"),
                @Index(name = "idx_spark_gov_watermark", columnList = "archive_watermark,status")
        })
public class SparkGovJobRunEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "archive_watermark", nullable = false, length = 128)
    private String archiveWatermark;

    @Column(nullable = false, length = 40)
    private String status;

    @Column(name = "gov_version")
    private Long govVersion;

    @Column(name = "partition_rows")
    private Long partitionRows;

    @Column(name = "hive_partition_verified", nullable = false)
    private boolean hivePartitionVerified;

    @Column(name = "lease_owner", length = 96)
    private String leaseOwner;

    @Column(name = "lease_until")
    private LocalDateTime leaseUntil;

    @Column(name = "error_code", length = 64)
    private String errorCode;

    @Column(name = "error_message", length = 500)
    private String errorMessage;

    @Column(name = "started_at", nullable = false)
    private LocalDateTime startedAt = LocalDateTime.now();

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();
}
