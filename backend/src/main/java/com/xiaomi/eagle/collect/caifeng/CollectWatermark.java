package com.xiaomi.eagle.collect.caifeng;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 连续采集水位：某个范围「连续不断采到哪一天」。
 *
 * <p>语义是「最后一个连续完整的业务日」。初始化取约定采集起点的前一天，
 * 之后只有按日连续完整覆盖才向前推——中间缺一天就停住，这正是缺口补齐后才自动前进的含义。
 * 直接用「最大成功日期」会掩盖缺口，所以不用那种写法。
 */
@Getter
@Setter
@Entity
@Table(name = "collect_watermark",
        uniqueConstraints = @UniqueConstraint(name = "uk_collect_watermark_scope", columnNames = "scope_key"))
public class CollectWatermark {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "scope_key", nullable = false, length = 160)
    private String scopeKey;

    @Column(nullable = false, length = 32)
    private String platform;

    @Column(name = "product_id", nullable = false)
    private Long productId;

    @Column(name = "task_type", nullable = false, length = 16)
    private String taskType;

    /** 最后一个连续完整的业务日；初始为「约定起点前一天」。 */
    @Column(name = "watermark_date", nullable = false)
    private LocalDate watermarkDate;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();
}
