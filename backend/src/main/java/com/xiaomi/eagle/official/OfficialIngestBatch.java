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
 * 官方 NLP 接收台账（{@code official_nlp_ingest_batch}）。
 *
 * <p>唯一键 {@code uk_official_ingest(ingest_batch_id)} 是 open-api 的幂等锚点：
 * 上游因为超时重投整批时，这里先命中，避免对 Mongo 做无意义的重复 CAS。
 *
 * <p>{@code request_hash} 用来区分"重投同一批"（幂等放行）与"同一个批次号换了内容"
 * （必须 409，否则上游会以为旧结论已被覆盖，实际上被静默丢弃）。
 */
@Getter
@Setter
@Entity
@Table(name = "official_nlp_ingest_batch", indexes = {
        @Index(name = "uk_official_ingest", columnList = "ingest_batch_id", unique = true),
        @Index(name = "idx_official_ingest_ds", columnList = "dataset_key, received_at")
})
public class OfficialIngestBatch {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "ingest_batch_id", length = 96, nullable = false)
    private String ingestBatchId;

    @Column(name = "dataset_key", length = 64, nullable = false)
    private String datasetKey;

    @Column(length = 40)
    private String source;

    @Column(name = "gov_version")
    private Integer govVersion;

    @Column(name = "result_version")
    private Integer resultVersion;

    @Column(nullable = false)
    private int total = 0;

    @Column(nullable = false)
    private int accepted = 0;

    @Column(nullable = false)
    private int updated = 0;

    @Column(nullable = false)
    private int duplicated = 0;

    @Column(nullable = false)
    private int stale = 0;

    @Column(nullable = false)
    private int conflicted = 0;

    @Column(nullable = false)
    private int rejected = 0;

    /** RECEIVED / DONE / PARTIAL；PARTIAL 表示可重投同一批次号补登。 */
    @Column(length = 16, nullable = false)
    private String state = "RECEIVED";

    @Column(name = "request_hash", length = 64)
    private String requestHash;

    /** 补偿重投次数：每次 resume 递增，超过 ingest-retry-warn 应告警。 */
    @Column(nullable = false)
    private int resumes = 0;

    @Column(length = 500)
    private String message;

    @Column(name = "received_at", nullable = false)
    private LocalDateTime receivedAt;

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;
}
