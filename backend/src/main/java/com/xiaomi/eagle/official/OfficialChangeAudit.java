package com.xiaomi.eagle.official;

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

/**
 * 关键变更审计（{@code official_nlp_change_audit}）。
 *
 * <p>只记"改变了真源或被拒绝"的结论（OK / STALE / CONFLICT），不记幂等重投——
 * 幂等重投没有变化，记进来只会把审计表变成访问日志。
 *
 * <p>为什么不复用 {@code nlp_review_doc}：那张表按 task_key + doc_version 保存复核文档全文，
 * 是内容审计；这里记的是"哪条结论在什么版本上被接受/被拒、改了哪些字段"，
 * 供排障与上游对账，两者职责不重叠（规格 §2.2 注）。
 */
@Getter
@Setter
@Entity
@Table(name = "official_nlp_change_audit", indexes = {
        @Index(name = "idx_official_audit_key", columnList = "official_key, id"),
        @Index(name = "idx_official_audit_batch", columnList = "ingest_batch_id")
})
public class OfficialChangeAudit {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "official_key", length = 200, nullable = false)
    private String officialKey;

    @Column(name = "task_id", length = 240)
    private String taskId;

    @Column(name = "dataset_key", length = 64)
    private String datasetKey;

    @Column(name = "ingest_batch_id", length = 96)
    private String ingestBatchId;

    @Column(name = "event_id", length = 64)
    private String eventId;

    @Column(name = "source_comment_id", length = 120)
    private String sourceCommentId;

    @Column(name = "from_version")
    private Integer fromVersion;

    @Column(name = "to_version")
    private Integer toVersion;

    /** OK / STALE / CONFLICT。 */
    @Column(length = 16, nullable = false)
    private String outcome;

    /** 变更字段名（逗号分隔），例如 content,sku,sentiment。仅 OK 时非空。 */
    @Column(name = "changed_fields", length = 400)
    private String changedFields;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
