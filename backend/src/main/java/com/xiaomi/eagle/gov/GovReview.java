package com.xiaomi.eagle.gov;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/** 治理风险的人工复核记录（表 gov_review，由 Spark 作业写入风险项）。 */
@Data
@Entity
@Table(name = "gov_review")
public class GovReview {

    public static final String PENDING = "PENDING";
    public static final String CONFIRMED = "CONFIRMED";
    public static final String APPLIED = "APPLIED";
    public static final String SUPERSEDED = "SUPERSEDED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "review_key", nullable = false, length = 160)
    private String reviewKey;
    @Column(name = "archive_key", length = 200)
    private String archiveKey;
    @Column(name = "task_id")
    private Long taskId;
    @Column(name = "execution_version")
    private Integer executionVersion;
    @Column(name = "batch_id")
    private Long batchId;
    @Column(length = 40)
    private String source;
    @Column(name = "source_product_id", length = 80)
    private String sourceProductId;
    @Column(name = "source_comment_id", length = 120)
    private String sourceCommentId;
    @Column(length = 80)
    private String sku;
    @Column(columnDefinition = "LONGTEXT")
    private String content;
    @Column(name = "publish_time", length = 40)
    private String publishTime;
    @Column(name = "risk_flags", nullable = false, length = 300)
    private String riskFlags;
    @Column(nullable = false, length = 20)
    private String status = PENDING;
    @Column(name = "decision_sku", length = 80)
    private String decisionSku;
    @Column(name = "decision_note", length = 300)
    private String decisionNote;
    @Column(name = "decided_by", length = 80)
    private String decidedBy;
    @Column(name = "decided_at")
    private LocalDateTime decidedAt;
    @Column(name = "gov_version")
    private Integer govVersion;
    @Column(name = "applied_gov_version")
    private Integer appliedGovVersion;
    @Column(name = "created_at")
    private LocalDateTime createdAt;
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
