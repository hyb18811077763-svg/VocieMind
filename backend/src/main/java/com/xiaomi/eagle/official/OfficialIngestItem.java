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
 * 批次成员（{@code official_nlp_ingest_item}）：一条结果在这个批次里的接收结论。
 *
 * <p>唯一键 {@code uk_official_item(ingest_batch_id, event_id)} 承担"补登不产生重复成员"：
 * {@code event_id} 由 officialKey + resultVersion + payloadHash 稳定推导，
 * 所以"Mongo 写成功但 MySQL 登记中断"后重投同一批，已有成员会被识别、缺失的成员才补写。
 */
@Getter
@Setter
@Entity
@Table(name = "official_nlp_ingest_item", indexes = {
        @Index(name = "uk_official_item", columnList = "ingest_batch_id, event_id", unique = true),
        @Index(name = "idx_official_item_key", columnList = "official_key")
})
public class OfficialIngestItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "ingest_batch_id", length = 96, nullable = false)
    private String ingestBatchId;

    /** 稳定事件 ID：同一结论在任何次重投下都是同一个值。 */
    @Column(name = "event_id", length = 64, nullable = false)
    private String eventId;

    @Column(name = "official_key", length = 200)
    private String officialKey;

    @Column(name = "task_id", length = 240)
    private String taskId;

    @Column(length = 40)
    private String source;

    @Column(name = "source_comment_id", length = 120)
    private String sourceCommentId;

    @Column(name = "result_version")
    private Integer resultVersion;

    @Column(name = "payload_hash", length = 64)
    private String payloadHash;

    /** OK / IDEMPOTENT / STALE / CONFLICT / INVALID。 */
    @Column(length = 16, nullable = false)
    private String outcome;

    @Column(length = 300)
    private String reason;

    /** 1=本次真的写入/覆盖了 Mongo，0=未写（幂等/陈旧/冲突/非法）。 */
    @Column(nullable = false)
    private int written = 0;

    @Column(name = "index_no", nullable = false)
    private int indexNo = 0;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
