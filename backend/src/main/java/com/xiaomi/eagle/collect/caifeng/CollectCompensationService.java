package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.common.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 失败任务人工补偿。
 *
 * <p>补偿不是「再提交一次」，而是「把原任务推进到下一个业务执行版本重新排队」：
 * 原批次、原任务、原范围与日期都不变，版本 +1，自动重试额度重置，失败历史留档。
 * 这样水位与覆盖记录仍然指向同一天，补完就能继续向前推进，而不是多出一条平行任务。
 *
 * <p>并发只有一次生效：条件更新同时匹配「原失败终态」和「调用方看到的版本」。
 * 两个人同时点补偿，只有一个能把版本从 1 推到 2；另一个拿到 409，不会把版本推到 3。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CollectCompensationService {

    private final CollectTaskRepository tasks;
    private final CollectBatchRepository batches;
    private final CollectAuditRepository audits;
    private final CollectOutboxService outboxService;
    private final CollectBatchAggregator aggregator;
    private final CollectWatermarkService watermarkService;

    /** 待补偿列表：终态失败的任务，按批次倒序。 */
    public List<CollectBatchDtos.CompensationView> pending(String status, int size) {
        String wanted = status == null || status.isBlank() ? CollectContracts.TASK_FAILED : status;
        List<CollectTask> rows = tasks.findByStatusOrderByIdDesc(wanted,
                org.springframework.data.domain.PageRequest.of(0, Math.min(Math.max(size, 1), 200)));
        return rows.stream().map(this::toView).toList();
    }

    /**
     * 提交补偿。
     *
     * <p>一个事务里做五件事：任务版本 +1 并重新排队、覆盖记录回到「已排队」、
     * 写派发事件、批次重新汇总、写审计。少任何一件都会让状态自相矛盾
     * （例如任务在跑、覆盖记录还是 GAP，规划器就会再建一条任务）。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public CollectBatchDtos.CompensateResponse compensate(Long taskId, Integer expectedVersion,
                                                          String reason, String operator) {
        if (reason == null || reason.isBlank()) {
            throw new BusinessException(400, "补偿必须填写原因");
        }
        CollectTask task = tasks.findById(taskId)
                .orElseThrow(() -> new BusinessException(404, "任务不存在: " + taskId));
        int current = task.getExecutionVersion() == null ? 1 : task.getExecutionVersion();
        if (expectedVersion == null) {
            throw new BusinessException(400, "缺少 expectedExecutionVersion：请刷新后重试");
        }
        if (expectedVersion != current) {
            throw new BusinessException(409, "版本冲突：任务当前是第 " + current
                    + " 版，你提交的是第 " + expectedVersion + " 版，请刷新后重试");
        }
        if (!task.terminal()) {
            throw new BusinessException(409, "任务尚未失败（" + task.getStatus() + "），不能补偿");
        }
        if (!CollectContracts.TASK_FAILED.equals(task.getStatus()) && !"BLOCKED".equals(task.getStatus())) {
            throw new BusinessException(409, "任务状态 " + task.getStatus() + " 不可补偿：只有失败/被阻断的任务可以重跑");
        }
        Long batchId = task.getBatchId();
        if (batches.lockById(batchId).isEmpty()) {
            throw new BusinessException(409, "任务所属批次不存在: " + batchId);
        }
        int updated = tasks.compensate(taskId, expectedVersion);
        if (updated == 0) {
            throw new BusinessException(409, "补偿未生效：任务已被其他人补偿或状态已变化");
        }
        CollectTask fresh = tasks.findById(taskId).orElseThrow();
        int newVersion = fresh.getExecutionVersion();

        // 覆盖记录回到「已排队」：否则规划器看到 GAP 会再建一条同日任务
        watermarkService.onTaskRequeued(taskId);

        String seed = "compensate:" + taskId + ":" + newVersion;
        String eventId = outboxService.enqueueStable(fresh, seed);
        tasks.markCompensatedDispatched(taskId, eventId, LocalDateTime.now());

        // 审计与状态同一事务：审计丢了就不知道是谁把版本推上去的
        CollectAuditLog auditRow = new CollectAuditLog();
        auditRow.setTaskId(taskId);
        auditRow.setBatchId(batchId);
        auditRow.setKind("COMPENSATED");
        auditRow.setDetail("人工补偿：v" + expectedVersion + " → v" + newVersion
                + "，上次失败[" + (task.getErrorCode() == null ? "-" : task.getErrorCode()) + "] "
                + (task.getErrorMessage() == null ? "" : task.getErrorMessage())
                + "；原因：" + reason);
        auditRow.setActor(operator == null || operator.isBlank() ? "admin" : operator);
        auditRow.setCreatedAt(LocalDateTime.now());
        audits.saveAndFlush(auditRow);

        aggregator.aggregateInTransaction(batchId);
        log.info("人工补偿已受理: taskId={} v{} -> v{} operator={} reason={}",
                taskId, expectedVersion, newVersion, operator, reason);
        return new CollectBatchDtos.CompensateResponse(batchId, taskId, newVersion, fresh.getStatus(),
                "补偿已受理：原批次与日期范围不变，任务重新排队（第 " + newVersion + " 版）");
    }

    private CollectBatchDtos.CompensationView toView(CollectTask t) {
        List<CollectBatchDtos.AuditEntry> history = audits.findByTaskIdOrderByIdDesc(t.getId()).stream()
                .limit(10)
                .map(a -> new CollectBatchDtos.AuditEntry(a.getKind(), a.getDetail(), a.getActor(), a.getCreatedAt()))
                .toList();
        String scope = t.getScopeKey();
        String platform = scope == null ? null : scope.substring(0, scope.indexOf('|'));
        String taskType = scope == null ? t.getTaskType() : scope.substring(scope.lastIndexOf('|') + 1);
        return new CollectBatchDtos.CompensationView(t.getId(), t.getBatchId(), t.getTaskNo(), scope,
                platform, t.getProductId(), taskType, t.getBizDate(), t.getStatus(),
                t.getExecutionVersion() == null ? 1 : t.getExecutionVersion(),
                t.getAttempt() == null ? 0 : t.getAttempt(), t.getErrorCode(), t.getErrorMessage(),
                t.getFinishedAt(), history);
    }
}
