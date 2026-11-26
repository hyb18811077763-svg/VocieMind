package com.xiaomi.eagle.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 定时抓取配置 —— 采风任务的调度参数。
 *
 * <p>对应原架构「定时抓取」能力：按平台 / 目标 / 周期配置评论与商品的抓取任务。
 * MVP 只做参数配置与手动触发，真实调度在正式项目中接入。
 */
@Getter
@Setter
@Entity
@Table(name = "ops_crawl_schedule")
public class CrawlSchedule {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 任务名称 */
    @Column(nullable = false, length = 128)
    private String name;

    /** 目标平台：京东 / 天猫 / 拼多多 / 抖音电商 */
    @Column(nullable = false, length = 32)
    private String platform;

    /** 任务类型：COMMENT 抓评论 / PRODUCT 抓商品 */
    @Column(name = "task_type", nullable = false, length = 32)
    private String taskType = "COMMENT";

    /** 目标维度：SKU / CATEGORY / BRAND */
    @Column(name = "target_type", nullable = false, length = 32)
    private String targetType = "SKU";

    /** 目标对象 ID */
    @Column(name = "target_id")
    private Long targetId;

    @ElementCollection(fetch=FetchType.EAGER)
    @CollectionTable(name="ops_schedule_categories",joinColumns=@JoinColumn(name="schedule_id"))
    @Column(name="category_id")
    private java.util.List<Long> categoryIds=new java.util.ArrayList<>();

    /** 目标对象名称（展示用） */
    @Column(name = "target_name", length = 128)
    private String targetName;

    /** 调度周期：HOURLY / DAILY / WEEKLY */
    @Column(name = "schedule_type", nullable = false, length = 16)
    private String scheduleType = "DAILY";

    /** 执行时刻（HH:mm，按项目业务时区） */
    @Column(name = "run_at", length = 8)
    private String runAt = "03:00";

    /** 星期几（scheduleType=WEEKLY 时生效，1=周一…7=周日） */
    @Column(name = "weekday")
    private Integer weekday;

    /** 单次抓取页数上限 */
    @Column(name = "max_pages", nullable = false)
    private Integer maxPages = 10;

    /** 单次抓取评论条数上限 */
    @Column(name = "max_comments", nullable = false)
    private Integer maxComments = 200;

    /** 失败重试次数 */
    @Column(name = "retry_times", nullable = false)
    private Integer retryTimes = 3;

    /** 是否使用代理池（生产抓取必须开启，避免封 IP） */
    @Column(name = "use_proxy", nullable = false)
    private Boolean useProxy = true;

    /** 采集失败时是否告警 */
    @Column(name = "alert_on_fail", nullable = false)
    private Boolean alertOnFail = true;

    @Column(nullable = false)
    private Boolean enabled = true;

    /** 上次执行时间 */
    @Column(name = "last_run_time")
    private LocalDateTime lastRunTime;

    /** 下次执行时间（配置保存时由周期推算） */
    @Column(name = "next_run_time")
    private LocalDateTime nextRunTime;

    /** 累计执行次数 */
    @Column(name = "run_count", nullable = false)
    private Integer runCount = 0;

    /** 最近一次执行结果摘要 */
    @Column(name = "last_message", length = 512)
    private String lastMessage;

    /**
     * 最近一次触发提交的批次 ID。
     *
     * <p>只记「批次已提交」这一件事；抓取与归档是否成功要读批次与任务，不能用它代替。
     */
    @Column(name = "last_batch_id")
    private Long lastBatchId;

    /**
     * 最近一次触发结果：SUBMITTED（批次已提交）/ DEDUPED（同一时间窗已提交过，未重复建批次）
     * / SKIPPED_EMPTY（到期但范围内没有商品）/ FAILED（触发失败）。
     */
    @Column(name = "last_trigger_status", length = 32)
    private String lastTriggerStatus;

    // ---------------------------------------------------------------- 只读回显
    // 由 CrawlScheduleService 填充，不入库：字段本身已有真实来源，这里只做命名对齐与聚合。

    /** 下次执行时间（= nextRunTime，按 Asia/Shanghai 的本地时间）。 */
    @Transient
    private LocalDateTime nextRunAt;

    /** 由周期推导的 cron 表达式（5 段业务语义，仅供展示与核对）。 */
    @Transient
    private String cronExpr;

    /** 频率的中文描述，例如「每天 03:00」。 */
    @Transient
    private String frequencyText;

    /** 商品范围描述，例如「手机（全部商品）」或「商品 SKU 1234」。 */
    @Transient
    private String productScope;

    /** 平台解析出的受控数据源名；没有映射时为空。 */
    @Transient
    private String platformSource;

    /** 平台没有可用数据源时的原因；可用时为空。 */
    @Transient
    private String platformSourceIssue;

    /** 最近一次触发时间（= lastRunTime）。 */
    @Transient
    private LocalDateTime lastTriggerAt;

    @Transient
    private String lastBatchNo;

    @Transient
    private String lastBatchStatus;

    /** 最近批次是手动试跑（MANUAL）还是定时触发（SCHEDULE）。 */
    @Transient
    private String lastBatchTriggerType;

    @Transient
    private LocalDateTime lastBatchCreatedAt;

    /** 最近批次的归档结果：NOT_STARTED / IN_PROGRESS / ARCHIVED / PARTIAL / FAILED。 */
    @Transient
    private String archiveStatus;

    @Transient
    private Integer archivedComments;

    @Transient
    private Integer archivedProducts;

    @Transient
    private LocalDateTime archiveFinishedAt;

    /** 手动试跑不可用的原因；可用时为空。 */
    @Transient
    private String manualRunBlockedReason;

    /** 备注：这个任务解决什么问题 */
    @Column(length = 512)
    private String remark;

    @Column(name = "created_at")
    private LocalDateTime createdAt = LocalDateTime.now();
}
