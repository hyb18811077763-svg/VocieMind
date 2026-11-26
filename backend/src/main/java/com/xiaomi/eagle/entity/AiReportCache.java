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
 * AI 报告缓存：唯一键 (report_type, cache_date)。
 * 同一「类型 + 日期」只保留一行，重新生成时覆盖，不做历史版本。
 */
@Getter
@Setter
@Entity
@Table(name = "ai_report_cache",
        uniqueConstraints = @UniqueConstraint(name = "uk_ai_report_cache",
                columnNames = {"report_type", "cache_date"}),
        indexes = @Index(name = "idx_ai_report_updated", columnList = "updated_at"))
public class AiReportCache {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** DAILY / WEEKLY */
    @Column(name = "report_type", nullable = false, length = 16)
    private String reportType;

    /** 用户请求里选中的日期；周报也存选中日，不擅自改成周一。 */
    @Column(name = "cache_date", nullable = false)
    private LocalDate cacheDate;

    /** 完整 ReportResponse 的 JSON。 */
    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(nullable = false, columnDefinition = "LONGTEXT")
    private String payload;

    /** 生成时模型状态：OK / MODEL_UNAVAILABLE。 */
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
