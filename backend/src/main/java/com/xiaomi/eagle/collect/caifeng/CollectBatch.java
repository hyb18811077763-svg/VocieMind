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

import java.time.LocalDateTime;

/**
 * 采集批次（老板侧）。
 *
 * <p>一个批次包含多个子任务；触发方式区分手动与定时。定时用 {@code triggerKey} 做幂等：
 * 同一个时间窗重复触发只会产生一个批次。
 */
@Getter
@Setter
@Entity
@Table(name = "collect_batch", uniqueConstraints = {
        @UniqueConstraint(name = "uk_collect_batch_no", columnNames = "batch_no"),
        @UniqueConstraint(name = "uk_collect_batch_trigger", columnNames = "trigger_key")
})
public class CollectBatch {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "batch_no", nullable = false, length = 64)
    private String batchNo;

    /** MANUAL / SCHEDULE */
    @Column(name = "trigger_type", nullable = false, length = 16)
    private String triggerType;

    /** 定时触发的稳定键（计划ID + 时间窗起点）；手动触发为 null。 */
    @Column(name = "trigger_key", length = 128)
    private String triggerKey;

    /** PENDING / RUNNING / SUCCESS / PARTIAL / FAILED */
    @Column(nullable = false, length = 16)
    private String status = "PENDING";

    @Column(name = "total_tasks", nullable = false)
    private Integer totalTasks = 0;

    @Column(name = "success_tasks", nullable = false)
    private Integer successTasks = 0;

    @Column(name = "failed_tasks", nullable = false)
    private Integer failedTasks = 0;

    @Column(length = 512)
    private String remark;

    /** 批次级说明（例如部分成功的范围）。 */
    @Column(name = "message", length = 1024)
    private String message;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    /**
     * 批次总截止时间。
     *
     * <p>超时后由老板侧对账把未终结的任务收敛为失败，避免「员工结果永远送不回来」时
     * 批次永久停在 RUNNING。默认按提交时间 + {@code eagle.collect.v3.task-deadline-seconds} 计算。
     */
    @Column(name = "deadline_at")
    private LocalDateTime deadlineAt;
}
