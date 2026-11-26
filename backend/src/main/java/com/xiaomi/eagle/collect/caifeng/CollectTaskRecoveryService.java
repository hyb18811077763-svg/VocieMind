package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.micrawler.CollectExecution;
import com.xiaomi.eagle.collect.micrawler.CollectExecutionRepository;
import com.xiaomi.eagle.collect.micrawler.CollectResultOutboxRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 老板侧任务恢复服务：员工崩了、消息丢了，任务还能继续。
 *
 * <p>为什么必须有它：员工只有在「结果落库」时才推进任何状态，一旦进程被杀，
 * 执行记录会永远停在 {@code RUNNING}，消息也已经确认消费掉了——没有别的入口会把这条任务
 * 再送到员工手里，只能等截止时间被对账判失败。这违反了「服务中断后任务可继续」。
 *
 * <p>两个入口，都只认「确实没人干活」的信号：
 * <ol>
 *   <li>执行记录 RUNNING 且租约过期（员工领取后退出）；</li>
 *   <li>任务 DISPATCHED 但迟迟没有执行记录（员工侧根本没起来，或消息在路上丢了）。</li>
 * </ol>
 *
 * <p>重新派发用稳定事件 ID（seed 含任务 ID 与执行代次），配合 Outbox 唯一约束，
 * 同一代次只会产生一条派发事件；真被接管后代次 +1，下一次可恢复才换新事件。
 * 已经产生结果（结果在投递链路上）或归档正在写的任务一律不碰，避免重复采集。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class CollectTaskRecoveryService {

    private static final List<String> IN_FLIGHT = List.of("DISPATCHED", "RUNNING");

    private final CollectV3Properties properties;
    private final CollectTaskRepository tasks;
    private final CollectExecutionRepository executions;
    private final CollectResultOutboxRepository resultOutbox;
    private final CollectArchiveRepository archives;
    private final CollectOutboxRepository bossOutbox;
    private final CollectOutboxService outboxService;
    private final CollectAuditService audit;

    @Scheduled(fixedDelayString = "${eagle.collect.v3.reconcile-interval-ms:30000}",
            initialDelayString = "${eagle.collect.v3.reconcile-interval-ms:30000}")
    public void tick() {
        if (!properties.isEnabled() || !properties.isRecoveryEnabled()) {
            return;
        }
        try {
            // 两类信号都要接：员工领了之后崩溃（租约过期），以及派出去根本没人领（消息丢了/没起来）。
            // 上限是「本轮合计」，不是每类各一份：积压时也要给扫描线程留出喘息。
            int budget = Math.max(properties.getRecoveryMaxPerRound(), 1);
            int redispatched = redispatchStaleExecutions(budget);
            redispatched += redispatchUnclaimedTasks(Math.max(budget - redispatched, 0));
            if (redispatched > 0) {
                log.warn("本轮任务恢复完成: 重新派发 {} 条", redispatched);
            }
        } catch (Exception e) {
            log.warn("任务恢复扫描异常，下一轮继续: {}", e.getMessage());
        }
    }

    /** 员工领取后退出：租约过期仍停在 RUNNING 的执行记录。返回本次重新派发条数。 */
    public int redispatchStaleExecutions() {
        return redispatchStaleExecutions(Math.max(properties.getRecoveryMaxPerRound(), 1));
    }

    /** 带本轮预算的版本：预算为 0 直接返回，不再查库。 */
    public int redispatchStaleExecutions(int budget) {
        if (budget <= 0) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now();
        List<CollectExecution> stale = executions.findByStatusAndLeaseUntilBeforeOrderByIdAsc(
                "RUNNING", now, PageRequest.of(0, budget));
        int redispatched = 0;
        for (CollectExecution execution : stale) {
            CollectTask task = tasks.findById(execution.getTaskId()).orElse(null);
            if (task == null || task.terminal() || hasResult(task.getId()) || archivingInProgress(task.getId())) {
                continue;
            }
            if (redispatch(task, "redispatch:" + task.getId() + ":" + execution.getGeneration(),
                    "员工执行租约过期（generation=" + execution.getGeneration() + "，attempts="
                            + execution.getAttempts() + "），重新派发任务")) {
                redispatched++;
            }
        }
        return redispatched;
    }

    /** 任务派出去了但没人领取：员工侧没起来，或消息在路上丢了。返回本次重新派发条数。 */
    public int redispatchUnclaimedTasks() {
        return redispatchUnclaimedTasks(Math.max(properties.getRecoveryMaxPerRound(), 1));
    }

    /** 带本轮预算的版本：预算为 0 直接返回，不再查库。 */
    public int redispatchUnclaimedTasks(int budget) {
        if (budget <= 0) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now();
        // 给员工留够一次领取的时间：超过两个租约还没执行记录才算「没人领」
        LocalDateTime staleBefore = now.minusSeconds(Math.max(properties.getEmployee().getLeaseSeconds(), 30) * 2L);
        List<CollectTask> stale = tasks.findByStatusInAndDispatchedAtLessThanEqualOrderByIdAsc(
                IN_FLIGHT, staleBefore, PageRequest.of(0, budget));
        int redispatched = 0;
        for (CollectTask task : stale) {
            if (task.terminal() || hasResult(task.getId()) || archivingInProgress(task.getId())) {
                continue;
            }
            if (executions.findFirstByTaskIdOrderByExecutionVersionDesc(task.getId()).isPresent()) {
                // 有执行记录就归 redispatchStaleExecutions 管，这里按代次派发会打断正在跑的员工
                continue;
            }
            if (redispatch(task, "redispatch:" + task.getId() + ":0",
                    "任务已派发但超过 " + (Math.max(properties.getEmployee().getLeaseSeconds(), 30) * 2)
                            + " 秒无执行记录，重新派发任务")) {
                redispatched++;
            }
        }
        return redispatched;
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 重新派发一条任务。
     *
     * <p>顺序是「先改任务表（带 eventId）再写 Outbox」：改表用条件更新挡住已终态，
     * 万一随后写 Outbox 失败，任务已经是 DISPATCHED、执行记录仍是过期 RUNNING，
     * 下一轮扫描会把同一条事件补上，不会丢。
     */
    private boolean redispatch(CollectTask task, String seed, String reason) {
        String eventId = outboxService.stableEventId(seed);
        if (bossOutbox.findByEventId(eventId).isPresent()) {
            // 这一代次已经补发过了：消息在队列里，别重复造事件、也别刷 attempt
            return false;
        }
        int updated = tasks.markRedispatched(task.getId(), eventId, LocalDateTime.now());
        if (updated == 0) {
            return false;
        }
        outboxService.enqueueStable(task, seed);
        audit.log(task.getId(), task.getBatchId(), "TASK_REDISPATCHED", reason, "recovery");
        log.warn("任务已重新派发: taskId={} eventId={} reason={}", task.getId(), eventId, reason);
        return true;
    }

    /** 员工已经把结果落库（无论送达与否）：结果链路自己会走完，别再采集一次。 */
    private boolean hasResult(Long taskId) {
        return !resultOutbox.findByTaskIdOrderByIdAsc(taskId).isEmpty();
    }

    private boolean archivingInProgress(Long taskId) {
        LocalDateTime now = LocalDateTime.now();
        return archives.findByTaskId(taskId).stream()
                .anyMatch(a -> "CLAIMED".equals(a.getStatus())
                        && a.getClaimExpiresAt() != null && a.getClaimExpiresAt().isAfter(now));
    }
}
