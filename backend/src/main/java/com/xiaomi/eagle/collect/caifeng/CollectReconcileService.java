package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.micrawler.CollectExecution;
import com.xiaomi.eagle.collect.micrawler.CollectExecutionRepository;
import com.xiaomi.eagle.collect.micrawler.CollectResultOutbox;
import com.xiaomi.eagle.collect.micrawler.CollectResultOutboxRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 老板侧对账。
 *
 * <p>两个职责，都是「兜住另一个进程/另一条链路」：
 * <ol>
 *   <li><b>补写</b>：批次里已有终态任务但缺后继事件或批次汇总（历史数据、异常中断），
 *       按库里已保存的终态补一次，事件 ID 稳定所以重复执行无副作用；</li>
 *   <li><b>收敛</b>：超过任务总截止时间还没终结的任务——典型是员工结果永远送不回来
 *       （Broker 长期不可用、员工崩溃且不重启）——用统一终态入口判失败，
 *       批次按截止时间收尾，不会永久 RUNNING。</li>
 * </ol>
 *
 * <p>收敛只对「真的没救」的任务动手：归档台账还在租约内（正在写 Hive）时跳过，
 * 宁可多等一轮也不打断正在进行的归档。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class CollectReconcileService {

    private static final List<String> NON_TERMINAL = List.of("PENDING", "DISPATCHED", "RUNNING");
    private static final List<String> BATCH_TERMINAL = List.of("SUCCESS", "PARTIAL", "FAILED");

    private final CollectV3Properties properties;
    private final CollectBatchRepository batches;
    private final CollectTaskRepository tasks;
    private final CollectOutboxRepository bossOutbox;
    private final CollectArchiveRepository archives;
    private final CollectResultOutboxRepository resultOutbox;
    private final CollectExecutionRepository executions;
    private final CollectTerminalService terminal;
    private final CollectAuditService audit;

    @Scheduled(fixedDelayString = "${eagle.collect.v3.reconcile-interval-ms:30000}",
            initialDelayString = "${eagle.collect.v3.reconcile-interval-ms:30000}")
    public void tick() {
        if (!properties.isEnabled() || !properties.isReconcileEnabled()) {
            return;
        }
        try {
            reconcileBatches();
        } catch (Exception e) {
            log.warn("批次对账异常，下一轮继续: {}", e.getMessage());
        }
        try {
            convergeExpiredTasks();
        } catch (Exception e) {
            log.warn("超时任务收敛异常，下一轮继续: {}", e.getMessage());
        }
    }

    /** 对账尚未收尾的批次：补后继事件、补阻断、补批次汇总。返回实际补写过的批次数。 */
    public int reconcileBatches() {
        int changed = 0;
        for (CollectBatch batch : batches.findTop200ByOrderByIdDesc()) {
            if (BATCH_TERMINAL.contains(batch.getStatus())) {
                continue;
            }
            try {
                if (terminal.reconcile(batch.getId())) {
                    changed++;
                    audit.log(null, batch.getId(), "RECONCILED",
                            "批次对账补写：后继事件或批次汇总缺失，已按任务终态补齐", "reconcile");
                }
            } catch (Exception e) {
                log.warn("批次 {} 对账失败: {}", batch.getId(), e.getMessage());
            }
        }
        return changed;
    }

    /**
     * 收敛超时任务。返回本次收敛的条数（测试与运维指标用）。
     *
     * <p>失败分类必须能区分：派发失败 / 采集失败 / 结果投递失败 / 归档失败，
     * 否则运维看到 FAILED 也不知道该修哪一段。
     */
    public int convergeExpiredTasks() {
        LocalDateTime before = LocalDateTime.now()
                .minusSeconds(Math.max(properties.getTaskDeadlineSeconds(), 1));
        List<CollectTask> stalled = tasks.findByStatusInAndCreatedAtLessThanEqualOrderByIdAsc(
                NON_TERMINAL, before, PageRequest.of(0, 50));
        int converged = 0;
        for (CollectTask task : stalled) {
            if (task.terminal() || archivingInProgress(task.getId())) {
                continue;
            }
            String code = classify(task);
            String reason = "任务超过截止时间（" + properties.getTaskDeadlineSeconds()
                    + " 秒）仍未终结，按 " + code + " 收敛";
            boolean applied = terminal.finish(CollectTerminalService.Finish.failed(
                    task.getId(), code, reason, "deadline"));
            if (applied) {
                converged++;
                audit.log(task.getId(), task.getBatchId(), "DEADLINE_CONVERGED", reason, "deadline");
                log.warn("超时任务已收敛: taskId={} code={}", task.getId(), code);
            }
        }
        return converged;
    }

    // ------------------------------------------------------------------ 分类

    /** 归档正在被别的线程写（租约未过期）时不动它。 */
    private boolean archivingInProgress(Long taskId) {
        LocalDateTime now = LocalDateTime.now();
        return archives.findByTaskId(taskId).stream()
                .anyMatch(a -> "CLAIMED".equals(a.getStatus())
                        && a.getClaimExpiresAt() != null && a.getClaimExpiresAt().isAfter(now));
    }

    private String classify(CollectTask task) {
        for (CollectArchive a : archives.findByTaskId(task.getId())) {
            if ("FAILED".equals(a.getStatus())) {
                return "HIVE_ARCHIVE_FAILED";
            }
        }
        List<CollectResultOutbox> results = resultOutbox.findByTaskIdOrderByIdAsc(task.getId());
        boolean deliveryFailed = results.stream().anyMatch(r -> "FAILED".equals(r.getStatus()));
        if (deliveryFailed) {
            return "RESULT_DELIVERY_FAILED";
        }
        CollectExecution execution = executions.findFirstByTaskIdOrderByExecutionVersionDesc(task.getId())
                .orElse(null);
        if (execution != null && "FAILED".equals(execution.getStatus())) {
            return "COLLECT_FAILED";
        }
        if (bossOutbox.countByTaskIdAndStatus(task.getId(), "FAILED") > 0) {
            return "DISPATCH_FAILED";
        }
        if (execution == null) {
            // 从来没被员工领取：要么消息没送到，要么员工侧没起
            return "EMPLOYEE_NO_RESPONSE";
        }
        return "TASK_DEADLINE_EXCEEDED";
    }
}
