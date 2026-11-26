package com.xiaomi.eagle.collect.caifeng;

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
 * 日级覆盖记录：某个采集范围在某一天到底有没有被完整采过。
 *
 * <p>为什么必须有它：水位只能表达「连续采到哪一天」，但缺口哪天补、哪天在排队、哪天失败待补偿
 * 都需要逐日回答。没有日级记录，规划器只能靠任务表倒推，重叠窗口和并发提交就会重复建任务。
 *
 * <p>唯一键 {@code (scope_key, biz_date)} 是防重复的最终防线：并发规划时即便两个实例都算出了
 * 「这一天缺」，也只有一行能插进去，另一个会拿到唯一键冲突并转为「已覆盖」。
 */
@Getter
@Setter
@Entity
@Table(name = "collect_coverage",
        uniqueConstraints = @UniqueConstraint(name = "uk_collect_coverage_day",
                columnNames = {"scope_key", "biz_date"}),
        indexes = {
                @Index(name = "idx_collect_coverage_task", columnList = "task_id"),
                @Index(name = "idx_collect_coverage_batch", columnList = "batch_id")
        })
public class CollectCoverage {

    /** 已规划（排队或执行中）。 */
    public static final String PLANNED = "PLANNED";
    /** 有记录归档且核对通过。 */
    public static final String COMPLETE = "COMPLETE";
    /** 抓取完成但零记录：有归档证据，算完整覆盖。 */
    public static final String COMPLETE_EMPTY = "COMPLETE_EMPTY";
    /** 任务失败：缺口，水位停在这里，等人工补偿。 */
    public static final String GAP = "GAP";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 平台|商品|采集类型，见 {@link CollectRangePlanner#scopeKey}。 */
    @Column(name = "scope_key", nullable = false, length = 160)
    private String scopeKey;

    @Column(nullable = false, length = 32)
    private String platform;

    /** dim_product.id：MySQL 商品维表里的稳定标识。 */
    @Column(name = "product_id", nullable = false)
    private Long productId;

    @Column(name = "task_type", nullable = false, length = 16)
    private String taskType;

    /** 业务日（Asia/Shanghai），左闭右开区间里的那一天。 */
    @Column(name = "biz_date", nullable = false)
    private LocalDate bizDate;

    @Column(name = "task_id")
    private Long taskId;

    @Column(name = "batch_id")
    private Long batchId;

    @Column(nullable = false, length = 24)
    private String status = PLANNED;

    @Column(name = "planned_at", nullable = false)
    private LocalDateTime plannedAt = LocalDateTime.now();

    /** 归档核对通过的时间；GAP 状态为空。 */
    @Column(name = "verified_at")
    private LocalDateTime verifiedAt;

    /** 失败或跳过原因，给前端和排查用。 */
    @Column(columnDefinition = "TEXT")
    private String note;

    /** 是否算「完整覆盖」：COMPLETE 与零记录完成都算，GAP/PLANNED 不算。 */
    public boolean complete() {
        return COMPLETE.equals(status) || COMPLETE_EMPTY.equals(status);
    }

    public boolean pending() {
        return PLANNED.equals(status);
    }
}
