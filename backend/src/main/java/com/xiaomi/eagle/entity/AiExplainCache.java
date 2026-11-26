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
 * AI 解读缓存（预警行 / 图表卡）。
 *
 * <p>为什么不复用 {@link AiReportCache}：它的 report_type 只有 16 个字符，
 * 把「ALERT:123」这类目标键拼进去会被静默截断，撞缓存或读错对象。
 * 这里用 (target_type, target_key, cache_date, chart_key) 做唯一键，
 * 目标键放记录 id 或官方 sku，长度可控。
 */
@Getter
@Setter
@Entity
@Table(name = "ai_explain_cache",
        uniqueConstraints = @UniqueConstraint(name = "uk_ai_explain_cache",
                columnNames = {"target_type", "target_key", "cache_date", "chart_key"}),
        indexes = @Index(name = "idx_ai_explain_updated", columnList = "updated_at"))
public class AiExplainCache {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** ALERT / SKU / CHART */
    @Column(name = "target_type", nullable = false, length = 16)
    private String targetType;

    /** 预警记录 id、官方 sku，或固定字符串 chart。 */
    @Column(name = "target_key", nullable = false, length = 128)
    private String targetKey;

    @Column(name = "cache_date", nullable = false)
    private LocalDate cacheDate;

    /** CHART 时的 trend / hot / alert；其它类型为空串，避免 NULL 让唯一键失效。 */
    @Column(name = "chart_key", nullable = false, length = 32)
    private String chartKey = "";

    /** 完整 ExplainResponse 的 JSON。 */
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
