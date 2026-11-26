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
 * 报告版本：一次成功（或降级）发布一行。
 *
 * <p>版本关联执行与快照，保留生成模式（FULL / BASIC）与校验结果，
 * 历史回看据此还原「当时的数字和当时的证据」。
 */
@Getter
@Setter
@Entity
@Table(name = "report_version",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_report_version_no",
                        columnNames = {"record_id", "version_no"}),
                @UniqueConstraint(name = "uk_report_version_run", columnNames = "run_id")},
        indexes = @Index(name = "idx_report_version_record", columnList = "record_id,published_at"))
public class ReportVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "record_id", nullable = false)
    private Long recordId;

    @Column(name = "job_id", nullable = false)
    private Long jobId;

    @Column(name = "run_id", nullable = false, length = 64)
    private String runId;

    @Column(name = "snapshot_id", nullable = false, length = 64)
    private String snapshotId;

    /** 同一记录内递增，页面按它切换版本。 */
    @Column(name = "version_no", nullable = false)
    private int versionNo;

    /** FULL / BASIC */
    @Column(nullable = false, length = 16)
    private String mode;

    /**
     * 发布阶段：PREPARING（已分配版本与摘要、正文还没确认）→ PUBLISHED。
     *
     * <p>两阶段的意义：Mongo/OSS 写完但 MySQL 没提交时，PREPARING 行还在，
     * 恢复时按同一版本补齐发布而不是再造一版；页面只读 PUBLISHED。
     */
    @Column(nullable = false, length = 16)
    private String status = "PUBLISHED";

    /** 正文 SHA-256：同版本重写内容不一致即冲突，也是断点恢复的核验依据。 */
    @Column(name = "content_digest", length = 64)
    private String contentDigest;

    /** 不可变数据快照文档 ID（MongoDB `_id` 或 report_snapshot_doc.doc_id）。 */
    @Column(name = "snapshot_ref", length = 160)
    private String snapshotRef;

    /** 不可变数据快照摘要；与快照文档里的摘要比对，防止「同一版本换了数据」。 */
    @Column(name = "snapshot_sha256", length = 64)
    private String snapshotSha256;

    /** 快照步骤记录（JSON 数组）：就绪判定、取数、冻结、分析、写正文、发布各一步。 */
    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(name = "snapshot_steps", columnDefinition = "LONGTEXT")
    private String snapshotSteps;

    /** 完整报告 JSON：快照统计 + 模型解读 + 校验结论。MongoDB 模式下正文不落这里。 */
    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(columnDefinition = "LONGTEXT")
    private String payload;

    /** 正文存储类型：RDB / MONGO。 */
    @Column(length = 16)
    private String storage = "RDB";

    /** PASSED / DEGRADED */
    @Column(name = "validation_status", nullable = false, length = 16)
    private String validationStatus;

    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(name = "validation_detail", columnDefinition = "LONGTEXT")
    private String validationDetail;

    @Column(name = "published_at", nullable = false)
    private LocalDateTime publishedAt = LocalDateTime.now();

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();
}
