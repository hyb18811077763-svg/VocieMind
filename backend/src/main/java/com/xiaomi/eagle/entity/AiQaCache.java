package com.xiaomi.eagle.entity;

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

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 预置问题问答缓存：唯一键 (question_id, cache_date)。
 * Q3 的 cache_date 固定为 2026-11-12；Q2 / Q4 即使扩大检索窗口也仍以请求日期为键。
 */
@Getter
@Setter
@Entity
@Table(name = "ai_qa_cache",
        uniqueConstraints = @UniqueConstraint(name = "uk_ai_qa_cache",
                columnNames = {"question_id", "cache_date"}),
        indexes = @Index(name = "idx_ai_qa_updated", columnList = "updated_at"))
public class AiQaCache {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Q1 / Q2 / Q3 / Q4 */
    @Column(name = "question_id", nullable = false, length = 8)
    private String questionId;

    @Column(name = "cache_date", nullable = false)
    private LocalDate cacheDate;

    /** 完整 QaResponse 的 JSON。 */
    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(nullable = false, columnDefinition = "LONGTEXT")
    private String payload;

    @Column(nullable = false, length = 24)
    private String status = "OK";

    @Column(name = "generated_at")
    private LocalDateTime generatedAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    /** 应用实现版本：与提示词/数据版本一起决定缓存能否复用。 */
    @Column(name = "engine_version", length = 64)
    private String engineVersion;

    @Column(name = "prompt_version", length = 64)
    private String promptVersion;

    @Column(name = "dataset_version", length = 64)
    private String datasetVersion;
}
