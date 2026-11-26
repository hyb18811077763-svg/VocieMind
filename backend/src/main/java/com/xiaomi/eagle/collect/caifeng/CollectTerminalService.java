package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.contract.CollectContracts;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 任务终态统一入口。
 *
 * <p>「改任务终态」「写后继任务 Outbox 或阻断记录」「按最新任务状态汇总批次」三件事
 * 必须同一个提交边界：否则会出现「任务成功但后继永远不发」「任务失败但批次永远 RUNNING」。
 * 因此这里提供唯一的事务方法 {@link #finish}，消费者、对账、截止收敛都走它。
 *
 * <p>同一批次的终态写入先 {@code SELECT ... FOR UPDATE} 锁批次行做串行化：
 * 最后两个任务并发完成时，只有一个线程做汇总，看到的是两者都已落库的状态。
 *
 * <p>实际消息发送不在这里：这里只把事件写进 Outbox，发送由轮询器在事务提交后进行，
 * 保证「没提交的任务绝不会先被员工看到」。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class CollectTerminalService {

    private final CollectBatchRepository batches;
    private final CollectTaskRepository tasks;
    private final CollectOutboxService outboxService;
    private final CollectBatchAggregator aggregator;
    private final CollectAuditService audit;
    private final CollectWatermarkService watermarkService;

    /** 一次终态提交请求；成功与失败共用同一个入口，差别只在 status 与错误字段。 */
    public record Finish(Long taskId,
                         String status,
                         String resultKey,
                         int comments,
                         int products,
                         String errorCode,
                         String errorMessage,
                         String actor) {

        public static Finish success(Long taskId, String status, String resultKey,
                                     int comments, int products, String actor) {
            return new Finish(taskId, status, resultKey, comments, products, null, null, actor);
        }

        public static Finish failed(Long taskId, String errorCode, String errorMessage, String actor) {
            return new Finish(taskId, CollectContracts.TASK_FAILED, null, 0, 0,
                    errorCode, errorMessage, actor);
        }

        public boolean success() {
            return CollectContracts.TASK_SUCCESS.equals(status) || CollectContracts.TASK_PARTIAL.equals(status);
        }
    }

    /**
     * 提交一次任务终态。
     *
     * @return true 表示本次调用真的改动了状态；false 表示任务已终态（幂等重放）
     */
    @Transactional
    public boolean finish(Finish req) {
        CollectTask task = tasks.findById(req.taskId()).orElse(null);
        if (task == null) {
            log.warn("终态提交对应的任务不存在: taskId={}", req.taskId());
            return false;
        }
        Long batchId = task.getBatchId();
        // 锁批次：同一批次的终态写入串行，避免两个线程各自汇总出中间状态
        if (batches.lockById(batchId).isEmpty()) {
            log.warn("终态提交对应的批次不存在: batchId={}", batchId);
            return false;
        }
        int applied = tasks.markFinished(req.taskId(), req.status(), req.resultKey(),
                req.comments(), req.products(), req.errorCode(), truncate(req.errorMessage()),
                LocalDateTime.now());
        if (applied == 0) {
            // 已经被别的消息置为终态：不重复派发、不重复阻断，但顺手补一次汇总（可重复执行）
            aggregator.aggregateInTransaction(batchId);
            return false;
        }
        if (req.success()) {
            dispatchDependents(req.taskId(), batchId, req.actor());
        } else {
            String reason = req.errorMessage() == null ? "前置任务失败" : req.errorMessage();
            blockDependents(req.taskId(), batchId, "前置任务 " + req.taskId() + " 未成功：" + reason, req.actor());
        }
        // 与任务终态同一事务：覆盖记录与水位不会和任务状态脱节
        watermarkService.onTaskFinished(task, req.success(), req.comments(), req.errorMessage());
        // 与任务终态同一事务：批次收尾不会滞留在 RUNNING
        aggregator.aggregateInTransaction(batchId);
        log.info("任务终态已提交: taskId={} batchId={} status={} code={}",
                req.taskId(), batchId, req.status(), req.errorCode());
        return true;
    }

    /**
     * 对账补写：以库里已保存的任务终态为准，补齐「缺的后继事件 / 缺的阻断 / 缺的批次汇总」。
     *
     * <p>用于旧数据（升级前结束的任务）和「事务提交了但后继事件丢了」的极端情况；
     * 事件 ID 稳定 + 唯一约束，所以重复执行不会重复下发。
     *
     * @return 本次是否补写了内容
     */
    @Transactional
    public boolean reconcile(Long batchId) {
        if (batches.lockById(batchId).isEmpty()) {
            return false;
        }
        boolean changed = false;
        List<CollectTask> all = tasks.findByBatchIdOrderByIdAsc(batchId);
        for (CollectTask t : all) {
            if (!t.terminal()) {
                continue;
            }
            if (CollectContracts.TASK_SUCCESS.equals(t.getStatus())
                    || CollectContracts.TASK_PARTIAL.equals(t.getStatus())) {
                changed |= dispatchDependents(t.getId(), batchId, "reconcile") > 0;
            } else {
                changed |= blockDependents(t.getId(), batchId,
                        "前置任务 " + t.getId() + " 已终态失败（对账补写）", "reconcile") > 0;
            }
        }
        aggregator.aggregateInTransaction(batchId);
        if (changed) {
            log.info("批次对账补写完成: batchId={}", batchId);
        }
        return changed;
    }

    // ------------------------------------------------------------------ 后继任务

    /**
     * 前置成功：把还没派发的后继任务写进 Outbox。
     *
     * <p>事件 ID 由「后继任务 ID」确定性生成，因此重投或对账重复执行都只会得到同一条事件，
     * 唯一键挡住第二次插入。
     */
    private int dispatchDependents(Long taskId, Long batchId, String actor) {
        List<CollectTask> dependents = tasks.findByDependsOnTaskIdAndStatus(taskId, "PENDING");
        int dispatched = 0;
        for (CollectTask dependent : dependents) {
            String eventId = outboxService.enqueueStable(dependent, "dispatch:" + dependent.getId());
            int updated = tasks.markDispatched(dependent.getId(), eventId, LocalDateTime.now());
            if (updated == 0) {
                log.info("后继任务已被派发，跳过: taskId={}", dependent.getId());
                continue;
            }
            dispatched++;
            audit.log(dependent.getId(), batchId, "DEPENDENT_DISPATCHED",
                    "前置任务 " + taskId + " 成功后派发，eventId=" + eventId, actor);
            log.info("后继任务已派发: taskId={} predecessor={}", dependent.getId(), taskId);
        }
        return dispatched;
    }

    /**
     * 前置失败：后继任务不可执行，并沿依赖链继续向下传递原因。
     *
     * <p>只改 PENDING 的任务：已经派发出去的任务由员工/对账按各自路径收敛，不能在这里抹掉。
     */
    private int blockDependents(Long taskId, Long batchId, String reason, String actor) {
        Deque<Long> queue = new ArrayDeque<>();
        Set<Long> seen = new HashSet<>();
        queue.add(taskId);
        int blocked = 0;
        while (!queue.isEmpty()) {
            Long predecessor = queue.poll();
            if (!seen.add(predecessor)) {
                continue;
            }
            for (CollectTask dependent : tasks.findByDependsOnTaskIdAndStatus(predecessor, "PENDING")) {
                int updated = tasks.markBlocked(dependent.getId(), "PREDECESSOR_FAILED", reason,
                        LocalDateTime.now());
                if (updated == 0) {
                    continue;
                }
                blocked++;
                audit.log(dependent.getId(), batchId, "DEPENDENT_BLOCKED",
                        "前置任务 " + predecessor + " 失败：" + reason, actor);
                // 后继也不可执行：继续把原因往下一级传，避免多级依赖留下永久 PENDING
                queue.add(dependent.getId());
            }
        }
        return blocked;
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() > 1000 ? s.substring(0, 1000) : s;
    }
}
