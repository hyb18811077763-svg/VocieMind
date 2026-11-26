package com.xiaomi.eagle.official.reconcile;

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

/** 对账/补偿审计记录（{@code official_index_reconcile}）。 */
@Getter
@Setter
@Entity
@Table(name = "official_index_reconcile", indexes = {
        @Index(name = "idx_official_reconcile_key", columnList = "official_key"),
        @Index(name = "idx_official_reconcile_created", columnList = "created_at")
})
public class OfficialReconcileRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "dataset_key", length = 128)
    private String datasetKey;

    @Column(name = "official_key", length = 256)
    private String officialKey;

    @Column(name = "es_doc_id")
    private Long docId;

    @Column(name = "category", length = 48)
    private String category;

    @Column(name = "mongo_task_id", length = 64)
    private String mongoTaskId;

    @Column(name = "mongo_version")
    private Long mongoVersion;

    @Column(name = "es_version")
    private Long esVersion;

    /** SCAN / REQUEUE / SKIP / ALREADY_PENDING。 */
    @Column(name = "action", length = 32)
    private String action;

    @Column(name = "operator", length = 128)
    private String operator;

    @Column(name = "reason", length = 512)
    private String reason;

    @Column(name = "result", length = 64)
    private String result;

    @Column(name = "detail", length = 1024)
    private String detail;

    @Column(name = "created_at")
    private LocalDateTime createdAt;
}
