package com.xiaomi.eagle.report;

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
 * 日报业务任务：唯一键 {@code report_type + biz_date + scope_key}。
 *
 * <p>一个业务任务承载多轮执行（{@link ReportRun}），版本指针指向当前已发布版本。
 * 唯一键把「重复点击生成」「定时与手动撞车」收敛成一个任务，避免两个数据集互相覆盖。
 */
@Getter
@Setter
@Entity
@Table(name = "report_job",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_report_job",
                        columnNames = {"report_type", "biz_date", "scope_key"}),
                // V2 幂等键：同一周期只允许一个业务任务，与 biz_date 一起把「一天」和「一周」都收敛
                @UniqueConstraint(name = "uk_report_job_period",
                        columnNames = {"report_type", "scope_key", "period_key"})},
        indexes = @Index(name = "idx_report_job_status", columnList = "status,next_attempt_at"))
public class ReportJob {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** DAILY / WEEKLY */
    @Column(name = "report_type", nullable = false, length = 16)
    private String reportType;

    /** 业务日期（Asia/Shanghai）。 */
    @Column(name = "biz_date", nullable = false)
    private LocalDate bizDate;

    /** 周期键：DAILY=2026-11-13，WEEKLY=2026-W47；幂等三元组之一。 */
    @Column(name = "period_key", length = 32)
    private String periodKey;

    /** 数据集 + 归一化范围，例如 {@code ds:beauty-demo} 或 {@code ds:user|sku:演示护肤精华A}。 */
    @Column(name = "scope_key", nullable = false, length = 160)
    private String scopeKey;

    /** 范围原始参数（JSON），重跑时据此重建查询。 */
    @Column(name = "scope_json", length = 1000)
    private String scopeJson;

    /** PENDING / WAITING_DATA / RUNNING / PUBLISHED / FAILED */
    @Column(nullable = false, length = 24)
    private String status = "PENDING";

    /** 当前阶段：SUBMITTED / CHECKING_DATA / SNAPSHOT / ANALYZING / VALIDATING / PUBLISHING */
    @Column(nullable = false, length = 32)
    private String stage = "SUBMITTED";

    /** 执行轮次（每次领取 +1）。 */
    @Column(nullable = false)
    private int attempts;

    @Column(name = "next_attempt_at")
    private LocalDateTime nextAttemptAt;

    /** 首次进入等待数据的时间：等待超时按它计算。 */
    @Column(name = "wait_started_at")
    private LocalDateTime waitStartedAt;

    @Column(name = "error_code", length = 64)
    private String errorCode;

    @Column(name = "error_message", length = 500)
    private String errorMessage;

    /** 等待数据的复查次数：有限次，超过就判 FAILED，避免永远等下去。 */
    @Column(name = "wait_checks", nullable = false)
    private int waitChecks;

    /** 首轮领取时冻结的 AI 配置（JSON）：后续重试/接管都读这一份，不再取最新配置。 */
    // 长文本列：必须显式 LONGTEXT。@Lob 在 Hibernate 6 + MySQL 方言上被映射成 tinytext（255 字节），
    // 长 JSON 会被静默截断或直接 "Data too long"；列类型见 db/20261126-schema-align.sql，别改回。
    @Column(name = "ai_config_snapshot", columnDefinition = "LONGTEXT")
    private String aiConfigSnapshot;

    /** 冻结配置的整体版本串（模型/提示词/阈值），进发布记录便于比对。 */
    @Column(name = "ai_config_version", length = 255)
    private String aiConfigVersion;

    /** 租约持有者（实例 + 线程），旧执行者回来时用它做栅栏。 */
    @Column(name = "lease_owner", length = 96)
    private String leaseOwner;

    @Column(name = "lease_until")
    private LocalDateTime leaseUntil;

    @Column(name = "last_run_id", length = 64)
    private String lastRunId;

    @Column(name = "current_version_id")
    private Long currentVersionId;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();
}