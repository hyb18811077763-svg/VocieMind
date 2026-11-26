package com.xiaomi.eagle.collect.caifeng;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 采集链路留痕（审计）。
 *
 * <p>三类事件必须留痕、且不允许改状态：
 * <ol>
 *   <li>任务已终态后收到的迟到 / 重复结果；</li>
 *   <li>旧执行代次提交被拒绝（执行权已被接管）；</li>
 *   <li>归档键冲突：同一个键收到不同内容或不同分片定义。</li>
 * </ol>
 * 留痕只追加不做业务判断，排查时能回答「这条结果为什么没生效」。
 */
@Getter
@Setter
@Entity
@Table(name = "collect_audit_log", indexes = {
        @Index(name = "idx_collect_audit_task", columnList = "task_id"),
        @Index(name = "idx_collect_audit_kind", columnList = "kind")
})
public class CollectAuditLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "task_id")
    private Long taskId;

    @Column(name = "batch_id")
    private Long batchId;

    /** LATE_RESULT / STALE_EXECUTOR_REJECTED / ARCHIVE_KEY_CONFLICT / ARCHIVE_REJECTED / RECONCILED … */
    @Column(nullable = false, length = 48)
    private String kind;

    /** 明细；显式 TEXT，避免 ddl-auto 把长原因截成 TINYTEXT。 */
    @Column(columnDefinition = "TEXT")
    private String detail;

    /** 记录者（实例/线程/对账任务）。 */
    @Column(length = 64)
    private String actor;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();
}
