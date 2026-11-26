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

import java.time.LocalDateTime;

/**
 * 采集子任务（老板侧记录）。
 *
 * <p>{@code event_id} 唯一：一次派发只允许一条事件记录；重复派发靠数据库条件更新挡住，
 * 而不是靠内存标志位。
 */
@Getter
@Setter
@Entity
@Table(name = "collect_task",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_collect_task_no", columnNames = "task_no"),
                @UniqueConstraint(name = "uk_collect_task_event", columnNames = "event_id")
        },
        indexes = {
                @Index(name = "idx_collect_task_batch", columnList = "batch_id"),
                @Index(name = "idx_collect_task_depends", columnList = "depends_on_task_id")
        })
public class CollectTask {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "batch_id", nullable = false)
    private Long batchId;

    @Column(name = "task_no", nullable = false, length = 64)
    private String taskNo;

    /** 批次内业务键，用于把接口里的 clientKey 映射到落库任务。 */
    @Column(name = "client_key", length = 64)
    private String clientKey;

    /** PRODUCT / COMMENT */
    @Column(name = "task_type", nullable = false, length = 32)
    private String taskType;

    /** 来源标识（如 demo / test-station），只用于追溯，不是目标地址；长度放宽到 64 以容纳页面配置的来源。 */
    @Column(nullable = false, length = 64)
    private String source;

    /** 提交时的来源配置版本；0 表示未记录（旧任务或直接提交）。 */
    @Column(name = "source_version")
    private Integer sourceVersion;

    /** 外部目标（完整 URL）；归档里原样保留。 */
    @Column(nullable = false, length = 1024)
    private String target;

    /** 可选的标准商品 ID（关联候选），不参与归档主键，也不允许覆盖标准 SKU。 */
    @Column(name = "product_id")
    private Long productId;

    @Column(name = "product_title", length = 512)
    private String productTitle;

    /** 前置任务 ID；为空表示首批可派发。 */
    @Column(name = "depends_on_task_id")
    private Long dependsOnTaskId;

    @Column(name = "max_items", nullable = false)
    private Integer maxItems = 50;

    /**
     * 连续采集的范围键（平台|商品|采集类型）。手工直提的任务为空，不参与水位。
     *
     * <p>补偿要「沿用原范围与日期」，所以范围必须落在任务行上，不能只存在于那次请求里。
     */
    @Column(name = "scope_key", length = 160)
    private String scopeKey;

    /** 业务日：这条任务覆盖的哪一天（Asia/Shanghai）。手工直提的任务为空。 */
    @Column(name = "biz_date")
    private java.time.LocalDate bizDate;

    /**
     * 业务执行版本：第一次执行是 1，每次人工补偿 +1。
     *
     * <p>和 worker 的 {@code generation} 是两层概念，别混用：generation 表「同一版本内谁持有认领权」，
     * executionVersion 表「这是第几次业务执行」。补偿必须换版本，否则旧执行者的迟到产物
     * 与新一轮产物无法区分。
     */
    @Column(name = "execution_version", nullable = false)
    private Integer executionVersion = 1;

    /**
     * 任务状态：
     * PENDING（待派发）/ DISPATCHED（已投递待员工执行）/ RUNNING（员工执行中）
     * / SUCCESS / PARTIAL / FAILED（终态）/ BLOCKED（前置任务失败，不可执行）
     */
    @Column(nullable = false, length = 16)
    private String status = "PENDING";

    /** 派发次数，用数据库条件更新递增，防止重复派发。 */
    @Column(nullable = false)
    private Integer attempt = 0;

    /** 本次派发的事件 ID，唯一。 */
    @Column(name = "event_id", length = 64)
    private String eventId;

    @Column(name = "error_code", length = 64)
    private String errorCode;

    /** 失败原因；显式 TEXT，避免 ddl-auto 把长原因截成 TINYTEXT。 */
    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    /** 最近一次成功归档的结果标识。 */
    @Column(name = "result_key", length = 128)
    private String resultKey;

    /** 已归档的评论条数（Hive 原始归档）。 */
    @Column(name = "archived_comments", nullable = false)
    private Integer archivedComments = 0;

    /** 已归档的原始商品条数。 */
    @Column(name = "archived_products", nullable = false)
    private Integer archivedProducts = 0;

    @Column(name = "dispatched_at")
    private LocalDateTime dispatchedAt;

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    public boolean terminal() {
        return "SUCCESS".equals(status) || "PARTIAL".equals(status)
                || "FAILED".equals(status) || "BLOCKED".equals(status);
    }
}
