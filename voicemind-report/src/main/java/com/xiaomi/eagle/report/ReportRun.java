package com.xiaomi.eagle.report;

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

/**
 * 一次执行记录：任务每被领取一次就多一行。
 *
 * <p>{@code runId} 是执行标识：发布时用它做栅栏，旧执行者即使晚返回也写不进来。
 */
@Getter
@Setter
@Entity
@Table(name = "report_run",
        uniqueConstraints = @UniqueConstraint(name = "uk_report_run_id", columnNames = "run_id"),
        indexes = @Index(name = "idx_report_run_job", columnList = "job_id,attempt"))
public class ReportRun {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "job_id", nullable = false)
    private Long jobId;

    @Column(name = "run_id", nullable = false, length = 64)
    private String runId;

    @Column(nullable = false)
    private int attempt;

    /** RUNNING / SUCCEEDED / FAILED / CANCELLED */
    @Column(nullable = false, length = 24)
    private String status = "RUNNING";

    @Column(nullable = false, length = 32)
    private String stage = "CHECKING_DATA";

    @Column(name = "lease_owner", length = 96)
    private String leaseOwner;

    @Column(name = "snapshot_id", length = 64)
    private String snapshotId;

    /** FULL / BASIC / null */
    @Column(length = 16)
    private String mode;

    @Column(name = "config_version", length = 255)
    private String configVersion;

    @Column(name = "prompt_version", length = 96)
    private String promptVersion;

    @Column(name = "model_version", length = 96)
    private String modelVersion;

    @Column(name = "model_attempts", nullable = false)
    private int modelAttempts;

    /** 本轮冻结的提示词与运行参数（JSON），重试与接管都读它。 */
    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(name = "config_snapshot", columnDefinition = "LONGTEXT")
    private String configSnapshot;

    /** 数据快照标识：与 snapshot_id 同值，单独列出来是为了对齐时序图里的 dataSnapshotId。 */
    @Column(name = "data_snapshot_id", length = 64)
    private String dataSnapshotId;

    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(name = "validation_json", columnDefinition = "LONGTEXT")
    private String validationJson;

    @Column(name = "error_code", length = 64)
    private String errorCode;

    @Column(name = "error_message", length = 2000)
    private String errorMessage;

    @Column(name = "started_at", nullable = false)
    private LocalDateTime startedAt = LocalDateTime.now();

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;
}
