package com.xiaomi.eagle.report;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 数据快照：一次执行一份，重试模型与发布都读这一份。
 *
 * <p>为什么必须落库而不是留在内存：模型重试期间源数据可能被重灌，
 * 「报告里的数字」必须是当时那一刻的数字，否则页面上图表和结论对不上。
 */
@Getter
@Setter
@Entity
@Table(name = "report_snapshot",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_report_snapshot_id", columnNames = "snapshot_id"),
                @UniqueConstraint(name = "uk_report_snapshot_run", columnNames = "run_id")})
public class ReportSnapshot {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "snapshot_id", nullable = false, length = 64)
    private String snapshotId;

    @Column(name = "job_id", nullable = false)
    private Long jobId;

    @Column(name = "run_id", nullable = false, length = 64)
    private String runId;

    @Column(name = "biz_date", nullable = false)
    private LocalDate bizDate;

    @Column(name = "scope_key", nullable = false, length = 160)
    private String scopeKey;

    /** 数据集版本 + 评论水位，用于判断「源数据变了要不要重新取数」。 */
    @Column(name = "data_version", length = 255)
    private String dataVersion;

    /** 指标口径版本。 */
    @Column(name = "metric_version", nullable = false, length = 64)
    private String metricVersion;

    /** 结构化统计 + 证据，JSON。 */
    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(nullable = false, columnDefinition = "LONGTEXT")
    private String payload;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();
}
