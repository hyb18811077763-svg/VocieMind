package com.xiaomi.eagle.search.sync;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 索引完成凭据：按「数据集 + 上海业务日」记录当天的源数据是否已全部进 ES。
 *
 * <p>为什么不能只看水位：当天只同步了一部分时，最大 {@code publishTime} 往往已经覆盖目标日期，
 * 水位看起来是「齐的」。凭据把三件事放在一起核对——关系库预期条数、当天还剩多少未消费事件、
 * ES 实际可见条数——只有三者一致才允许日报据此解释「零条 / 有数据」。
 */
@Data
@NoArgsConstructor
@Entity
@Table(name = "review_index_coverage", uniqueConstraints =
        @UniqueConstraint(name = "uk_coverage_dataset_date", columnNames = {"dataset_key", "biz_date"}),
        indexes = @Index(name = "idx_coverage_checked", columnList = "checked_at"))
public class ReviewIndexCoverage {

    /** 当天变更全部落库且 ES 可见条数与源一致。 */
    public static final String READY = "READY";
    /** 还有未消费或待重试的变更。 */
    public static final String PENDING = "PENDING";
    /** 事件已消费但 ES 条数少于源（漏写、删档、别名指错）。 */
    public static final String MISSING = "MISSING";
    /** 有失败事件超过重试上限，需要人工重放。 */
    public static final String FAILED = "FAILED";
    /** ES 不可用或查询异常：不能据此判断零条。 */
    public static final String UNKNOWN = "UNKNOWN";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "dataset_key", nullable = false, length = 64)
    private String datasetKey;

    /** 上海业务日，窗口为 [bizDate 00:00, bizDate+1 00:00)。 */
    @Column(name = "biz_date", nullable = false)
    private LocalDate bizDate;

    @Column(name = "range_start", nullable = false)
    private LocalDateTime rangeStart;

    @Column(name = "range_end", nullable = false)
    private LocalDateTime rangeEnd;

    /** 关系库同范围的有效评论数（预期值）。 */
    @Column(name = "expected_count", nullable = false)
    private Long expectedCount = 0L;

    /** ES 同数据集同范围可见条数（实际值）。 */
    @Column(name = "indexed_count", nullable = false)
    private Long indexedCount = 0L;

    @Column(name = "pending_count", nullable = false)
    private Long pendingCount = 0L;

    @Column(name = "failed_count", nullable = false)
    private Long failedCount = 0L;

    @Column(nullable = false, length = 16)
    private String status = PENDING;

    /**
     * 源数据版本：回填/同步推进时变化，日报快照据此判断「读的是不是同一份源」。
     * 形式为 {@code db:<expected>|es:<indexed>}。
     */
    @Column(name = "source_version", length = 128)
    private String sourceVersion;

    @Column(name = "index_version", length = 128)
    private String indexVersion;

    @Column(length = 400)
    private String message;

    @Column(name = "checked_at", nullable = false)
    private LocalDateTime checkedAt = LocalDateTime.now();
}
