package com.xiaomi.eagle.collect.micrawler;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 员工执行记录。
 *
 * <p>以 {@code taskId} 唯一：同一条任务被重复投递时先看这里，已完成直接确认，
 * 长时间无心跳的 RUNNING 才允许接管，避免两个消费者同时抓同一任务。
 */
@Getter
@Setter
@Entity
@Table(name = "collect_execution",
        uniqueConstraints = @UniqueConstraint(name = "uk_collect_execution_task_version",
                columnNames = {"task_id", "execution_version"}))
public class CollectExecution {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * 业务执行版本：一次补偿就是一轮新执行，执行记录也必须每轮一条。
     *
     * <p>只按 taskId 唯一会让补偿后的消息撞上「上一轮已完成」的记录，直接被当成重复投递丢掉。
     */
    @Column(name = "execution_version", nullable = false)
    private Integer executionVersion = 1;

    @Column(name = "task_id", nullable = false)
    private Long taskId;

    @Column(name = "batch_id", nullable = false)
    private Long batchId;

    /** 本次执行的事件 ID，重复投递只更新同一个执行记录。 */
    @Column(name = "event_id", nullable = false, length = 64)
    private String eventId;

    /** RUNNING / COMPLETED / FAILED */
    @Column(nullable = false, length = 16)
    private String status = "RUNNING";

    @Column(nullable = false)
    private Integer attempts = 1;

    /** 结果标识：一次执行一个，结果分片共用。 */
    @Column(name = "result_key", length = 128)
    private String resultKey;

    @Column(length = 512)
    private String message;

    @Column(name = "started_at", nullable = false)
    private LocalDateTime startedAt = LocalDateTime.now();

    @Column(name = "heartbeat_at", nullable = false)
    private LocalDateTime heartbeatAt = LocalDateTime.now();

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    /**
     * 执行代次：每次接管 +1。
     *
     * <p>结果提交用 {@code (taskId, generation)} 做条件更新，旧执行者迟到时更新不到行，
     * 结果不会被它写进去覆盖接管者的结论。
     */
    @Column(nullable = false)
    private Integer generation = 1;

    /** 租约到期时间：到期前别人不抢，到期后允许接管。 */
    @Column(name = "lease_until")
    private LocalDateTime leaseUntil;
}
