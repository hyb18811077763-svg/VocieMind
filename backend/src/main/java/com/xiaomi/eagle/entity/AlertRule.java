package com.xiaomi.eagle.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 预警规则（监控分析 / 参数分析）。 */
@Getter
@Setter
@Entity
@Table(name = "cfg_alert_rule")
public class AlertRule {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 128)
    private String name;

    /**
     * 规则类型：
     * PSI_DROP 情感指数低于阈值
     * NEGATIVE_RATIO 差评率高于阈值（%）
     * NEGATIVE_BURST 某标签差评扎堆
     */
    @Column(name = "rule_type", nullable = false, length = 32)
    private String ruleType;

    /** 阈值（差评率为 0～100，最多 3 位小数，用 BigDecimal 比较） */
    @Column(nullable = false, precision = 10, scale = 3)
    private BigDecimal threshold;

    /** 统计窗口天数 */
    @Column(name = "window_days", nullable = false)
    private Integer windowDays = 7;

    /** 触发所需最小样本量 */
    @Column(name = "min_sample")
    private Integer minSample = 0;

    /** 作用维度：CATEGORY / BRAND / SKU / CHANNEL / TAG */
    @Column(nullable = false, length = 32)
    private String dimension;

    /** 具体目标 ID，null 表示全部 */
    @Column(name = "target_id")
    private Long targetId;

    /** 目标名称 */
    @Column(name = "target_name", length = 128)
    private String targetName;

    /** 级别：HIGH / MEDIUM / LOW */
    @Column(nullable = false, length = 16)
    private String level = "MEDIUM";

    /** 通知方式：EMAIL / SMS / WECOM / NONE */
    @Column(name = "notify_channel", nullable = false, length = 16)
    private String notifyChannel = "EMAIL";

    /** 同规则同目标冷却时间（分钟），避免重复轰炸 */
    @Column(name = "cooldown_minutes", nullable = false)
    private Integer cooldownMinutes = 60;

    @Column(nullable = false)
    private Boolean enabled = true;

    @Column(length = 512)
    private String description;

    @Column(name = "created_at")
    private LocalDateTime createdAt = LocalDateTime.now();
}
