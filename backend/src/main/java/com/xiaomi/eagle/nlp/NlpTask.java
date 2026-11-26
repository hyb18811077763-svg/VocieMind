package com.xiaomi.eagle.nlp;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/** NLP 任务：一条治理合格记录 → 百度初判 → 复核 → 发布。 */
@Data
@Entity
@Table(name = "nlp_task")
public class NlpTask {

    public static final String PENDING = "PENDING";
    public static final String WAITING_BAIDU = "WAITING_BAIDU";
    public static final String WAITING_MODEL = "WAITING_MODEL";
    public static final String REVIEWING = "REVIEWING";
    public static final String PASSED = "PASSED";
    public static final String NEED_HUMAN = "NEED_HUMAN";
    public static final String PUBLISHED = "PUBLISHED";
    public static final String PUBLISH_PENDING = "PUBLISH_PENDING";
    public static final String FAILED = "FAILED";
    /** 治理新版本进来后，旧版本未完成任务不再推进，避免旧结论覆盖新结论。 */
    public static final String SUPERSEDED = "SUPERSEDED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "task_key", nullable = false, length = 160)
    private String taskKey;
    @Column(name = "gov_version", nullable = false)
    private Integer govVersion;
    @Column(name = "archive_key", length = 200)
    private String archiveKey;
    @Column(name = "batch_id")
    private Long batchId;
    @Column(name = "collect_task_id")
    private Long collectTaskId;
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
    private Integer score;
    /** PROD / TEST：测试任务走同一套校验与保存，但不进正式数据集。 */
    @Column(name = "source_kind", nullable = false, length = 20)
    private String sourceKind = "PROD";
    @Column(nullable = false, length = 24)
    private String status = PENDING;
    @Column(name = "gate_reason", length = 200)
    private String gateReason;
    /** 情感结论（CONFIRMED_NEGATIVE / CONFIRMED_NEUTRAL / SENTIMENT_UNCERTAIN / TECHNICAL_FAILURE ...）。 */
    @Column(name = "gate_sentiment", length = 24)
    private String gateSentiment;
    /** 标签结论（TAGGED / NO_TAG_CONFIRMED / TAG_UNCERTAIN / TECHNICAL_FAILURE）。 */
    @Column(name = "gate_tag", length = 24)
    private String gateTag;
    /** 本次判定实际使用的置信度阈值，与原因分开留痕，便于事后对账。 */
    @Column(name = "gate_threshold")
    private Double gateThreshold;

    @Column(name = "baidu_sentiment", length = 16)
    private String baiduSentiment;
    @Column(name = "baidu_confidence")
    private Double baiduConfidence;
    @Column(name = "baidu_opinions", columnDefinition = "LONGTEXT")
    private String baiduOpinions;
    @Column(name = "baidu_at")
    private LocalDateTime baiduAt;
    @Column(name = "baidu_skip_reason", length = 200)
    private String baiduSkipReason;

    @Column(length = 500)
    private String tags;
    @Column(name = "result_version", nullable = false)
    private Integer resultVersion = 1;

    @Column(name = "review_doc_id")
    private Long reviewDocId;
    @Column(name = "review_status", length = 24)
    private String reviewStatus;
    @Column(name = "review_at")
    private LocalDateTime reviewAt;

    @Column(name = "publish_status", length = 24)
    private String publishStatus;
    @Column(name = "published_version")
    private Integer publishedVersion;
    @Column(name = "mongo_doc_id", length = 80)
    private String mongoDocId;
    @Column(name = "es_doc_id", length = 80)
    private String esDocId;

    @Column(nullable = false)
    private Integer attempts = 0;
    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "created_at")
    private LocalDateTime createdAt = LocalDateTime.now();
    @Column(name = "updated_at")
    private LocalDateTime updatedAt = LocalDateTime.now();
}
