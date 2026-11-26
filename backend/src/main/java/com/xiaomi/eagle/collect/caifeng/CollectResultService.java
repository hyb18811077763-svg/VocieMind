package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.collect.contract.CollectResultMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * 老板接结果并写 Hive。
 *
 * <p>顺序：核对归属 → 归档台账（领取 → 写 Hive → 按条数与明细 ID 核对 → VERIFIED）
 * → 分片收齐 → 终态统一入口（任务终态 + 后继事件/阻断 + 批次汇总，同一事务）→ 确认消息。
 *
 * <p>只在事务成功提交之后才返回 ACK；Hive 不可用、条数对不上、超时都会重投。
 * 永久冲突（同一个归档键收到不同内容）与重试耗尽则收敛为失败并留痕，不让消息无限重投。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class CollectResultService {

    /** 消费结果：确认 / 重投。 */
    public enum Outcome { ACK, RECONSUME }

    private final CollectTaskRepository tasks;
    private final CollectArchiveRepository archives;
    private final ArchiveLedgerService ledger;
    private final CollectTerminalService terminal;
    private final CollectAuditService audit;
    private final CollectV3Properties properties;

    public Outcome handle(CollectResultMessage msg, int reconsumeTimes) {
        CollectTask task = tasks.findById(msg.taskId()).orElse(null);
        if (task == null) {
            audit.log(msg.taskId(), msg.batchId(), "LATE_RESULT",
                    "结果消息对应的任务不存在，已确认丢弃: eventId=" + msg.eventId(), "consumer");
            log.warn("结果消息对应的任务不存在，丢弃: taskId={} eventId={}", msg.taskId(), msg.eventId());
            return Outcome.ACK;
        }
        int currentVersion = task.getExecutionVersion() == null ? 1 : task.getExecutionVersion();
        int messageVersion = msg.executionVersion() == null ? 1 : msg.executionVersion();
        if (messageVersion != currentVersion) {
            // 旧版本（补偿前那一轮）的迟到结果：留痕、确认、绝不写归档也不改状态。
            // 不这样做的话，上一轮慢启动的 worker 会把「已经作废的产物」盖到新版本头上。
            audit.log(msg.taskId(), msg.batchId(), "LATE_RESULT",
                    "业务版本不符，忽略结果: eventId=" + msg.eventId() + " messageVersion="
                            + messageVersion + " currentVersion=" + currentVersion, "consumer");
            log.warn("业务版本不符，忽略结果: taskId={} messageVersion={} currentVersion={}",
                    task.getId(), messageVersion, currentVersion);
            return Outcome.ACK;
        }
        if (task.terminal()) {
            // 已终态：迟到/重复消息只留痕，绝不翻转状态
            audit.log(msg.taskId(), msg.batchId(), "LATE_RESULT",
                    "任务已终态(" + task.getStatus() + ")，忽略结果: eventId=" + msg.eventId()
                            + " status=" + msg.status(), "consumer");
            log.info("任务已终态，忽略重复结果: taskId={} status={} eventId={}",
                    task.getId(), task.getStatus(), msg.eventId());
            return Outcome.ACK;
        }
        if (CollectContracts.TASK_FAILED.equals(msg.status())) {
            return handleFailed(task, msg);
        }
        try {
            ArchiveLedgerService.ArchiveOutcome outcome = ledger.archive(msg, task);
            if (outcome.state() != ArchiveLedgerService.State.VERIFIED) {
                // 别的执行者持有这个键，或分片还没齐：保持进行中，消息可以确认
                tasks.markRunning(msg.taskId(), LocalDateTime.now());
                log.info("结果尚未归档完成，等待后续: taskId={} state={}",
                        msg.taskId(), outcome.state());
                return Outcome.ACK;
            }
            if (!ledger.allChunksVerified(msg.taskId(), msg.resultKey(), msg.chunkTotal())) {
                tasks.markRunning(msg.taskId(), LocalDateTime.now());
                long verified = archives.countByTaskIdAndResultKeyAndStatus(
                        msg.taskId(), msg.resultKey(), "VERIFIED");
                log.info("结果分片未收齐，等待其余分片: taskId={} {}/{}",
                        msg.taskId(), verified, msg.chunkTotal());
                return Outcome.ACK;
            }
            int[] counts = ledger.verifiedRowCounts(msg.taskId(), msg.resultKey());
            String status = CollectContracts.TASK_PARTIAL.equals(msg.status())
                    ? CollectContracts.TASK_PARTIAL : CollectContracts.TASK_SUCCESS;
            // 终态、后继事件与批次汇总同一个事务；提交成功后才确认消息
            terminal.finish(CollectTerminalService.Finish.success(
                    msg.taskId(), status, msg.resultKey(), counts[0], counts[1], "consumer"));
            log.info("任务归档完成: taskId={} status={} comments={} products={}",
                    msg.taskId(), status, counts[0], counts[1]);
            return Outcome.ACK;
        } catch (CollectArchiveException e) {
            return handleArchiveFailure(task, msg, e, reconsumeTimes);
        } catch (RuntimeException e) {
            return handleArchiveFailure(task, msg,
                    CollectArchiveException.retryable("HIVE_ARCHIVE_FAILED",
                            e.getClass().getSimpleName() + ": " + e.getMessage()), reconsumeTimes);
        }
    }

    // ------------------------------------------------------------------ 失败路径

    /** 员工上报失败：结构化原因直接落终态，后继任务一并阻断。 */
    private Outcome handleFailed(CollectTask task, CollectResultMessage msg) {
        String code = msg.failure() == null || msg.failure().code() == null
                ? "COLLECT_FAILED" : msg.failure().code();
        String message = msg.failure() == null ? "员工上报失败" : msg.failure().message();
        terminal.finish(CollectTerminalService.Finish.failed(task.getId(), code, message, "consumer"));
        log.warn("任务失败: taskId={} code={} message={}", task.getId(), code, message);
        return Outcome.ACK;
    }

    /**
     * 归档失败：可重试的重投，永久冲突或重试耗尽收敛为失败。
     *
     * <p>「耗尽」的判定同时看台账 attempts 和 MQ 重投次数：任一到上限就收尾，
     * 否则 RocketMQ 把消息扔进死信队列后任务会永久停在 RUNNING。
     */
    private Outcome handleArchiveFailure(CollectTask task, CollectResultMessage msg,
                                         CollectArchiveException e, int reconsumeTimes) {
        int max = Math.max(properties.getRocketmq().getMaxReconsumeTimes(), 1);
        boolean exhausted = e.permanent()
                || reconsumeTimes >= max
                || archiveExhausted(msg);
        String reason = e.code() + ": " + e.getMessage();
        if (exhausted) {
            terminal.finish(CollectTerminalService.Finish.failed(task.getId(),
                    e.permanent() ? e.code() : "HIVE_ARCHIVE_FAILED", reason, "consumer"));
            audit.log(task.getId(), task.getBatchId(), "ARCHIVE_FAILED",
                    "归档收敛为失败: code=" + e.code() + " reconsume=" + reconsumeTimes
                            + " reason=" + e.getMessage(), "consumer");
            log.error("归档失败已收敛: taskId={} code={} reason={}", task.getId(), e.code(), e.getMessage());
            return Outcome.ACK;
        }
        log.warn("归档失败，稍后重投（第 {} 次）: taskId={} reason={}",
                reconsumeTimes, msg.taskId(), reason);
        return Outcome.RECONSUME;
    }

    private boolean archiveExhausted(CollectResultMessage msg) {
        return archives.findByTaskIdAndResultKeyAndChunkIndex(msg.taskId(), msg.resultKey(), msg.chunkIndex())
                .map(a -> "FAILED".equals(a.getStatus()))
                .orElse(false);
    }
}
