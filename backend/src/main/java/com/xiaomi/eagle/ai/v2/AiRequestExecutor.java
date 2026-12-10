package com.xiaomi.eagle.ai.v2;

import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * 后台执行器：原子领取 PENDING → 执行 → 按 worker/代次提交终态。
 *
 * <p>多副本下只允许一个实例领取成功；执行期间定时续租，租约失效后停止后续工具/模型/报告写入，
 * 终态写入再由数据库的 worker+attempts 条件兜底。旧执行者迟到只能退出，不会覆盖新结果。
 */
@Slf4j
public class AiRequestExecutor {

    private final AiRequestStore store;
    private final AiExecutionKernel kernel;
    private final AiEventJournal journal;
    private final AiSessionGate sessionGate;
    private final Executor executor;
    private final AiWorkerIdentity workerIdentity;
    private final long leaseSeconds;
    private final long renewSeconds;
    private final Supplier<Instant> clock;

    private final ScheduledExecutorService leaseRenewer = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "ai-lease-renewer");
        t.setDaemon(true);
        return t;
    });

    public AiRequestExecutor(AiRequestStore store, AiExecutionKernel kernel, AiEventJournal journal,
                             AiSessionGate sessionGate, Executor executor,
                             AiWorkerIdentity workerIdentity, long leaseSeconds, long renewSeconds) {
        this(store, kernel, journal, sessionGate, executor, workerIdentity, leaseSeconds, renewSeconds,
                Instant::now);
    }

    public AiRequestExecutor(AiRequestStore store, AiExecutionKernel kernel, AiEventJournal journal,
                             AiSessionGate sessionGate, Executor executor,
                             AiWorkerIdentity workerIdentity, long leaseSeconds, long renewSeconds,
                             Supplier<Instant> clock) {
        this.store = store;
        this.kernel = kernel;
        this.journal = journal;
        this.sessionGate = sessionGate;
        this.executor = executor;
        this.workerIdentity = workerIdentity;
        this.leaseSeconds = Math.max(10L, leaseSeconds);
        this.renewSeconds = Math.max(2L, Math.min(renewSeconds, this.leaseSeconds / 2));
        this.clock = clock == null ? Instant::now : clock;
    }

    /** 入队；调用方（AiRequestService）已完成落库与单飞占位。 */
    public void submit(String id) {
        try {
            executor.execute(() -> run(id));
        } catch (RejectedExecutionException e) {
            // 队列满：请求保持 PENDING，由重试/重启恢复接手，不在这里伪造失败。
            log.warn("ai.v2 executor rejected id={}", id);
        }
    }

    /** 同步执行（单测用），语义与异步完全一致。 */
    public void run(String id) {
        Instant now = clock.get();
        String workerId = workerIdentity.id();
        Optional<AiRequestRecord> claimed = store.claim(id, workerId, now, now.plusSeconds(leaseSeconds));
        if (claimed.isEmpty()) {
            return;
        }
        AiRequestRecord record = claimed.get();
        int generation = record.getAttempts();
        AtomicBoolean leaseLost = new AtomicBoolean(false);
        AtomicReference<Instant> lastConfirmedLease = new AtomicReference<>(record.getLeaseExpiresAt());
        log.info("ai.v2 claimed id={} requestId={} worker={} generation={} leaseUntil={}",
                id, record.getRequestId(), workerId, generation, record.getLeaseExpiresAt());

        // 续租任务：CAS 失败视为失去执行权；数据库暂时不可用只记录，等租约自然过期后由回收器处理。
        ScheduledFuture<?> renewTask = leaseRenewer.scheduleAtFixedRate(() -> {
            Instant renewNow = clock.get();
            Instant next = renewNow.plusSeconds(leaseSeconds);
            try {
                // ① 续租条件由数据库按 CURRENT_TIMESTAMP 裁决原租约是否仍有效；行锁等待不会用旧样本复活。
                boolean renewed = store.renew(id, workerId, generation, renewNow, next);
                if (!renewed) {
                    leaseLost.set(true);
                    log.warn("ai.v2 lease lost id={} worker={} generation={} now={}",
                            id, workerId, generation, renewNow);
                } else {
                    lastConfirmedLease.set(next);
                }
            } catch (RuntimeException e) {
                // ② 数据库短暂异常：以最后一次确认的截止时间为准，超过即视为失权。
                Instant confirmed = lastConfirmedLease.get();
                if (confirmed == null || !clock.get().isBefore(confirmed)) {
                    leaseLost.set(true);
                    log.warn("ai.v2 lease expired during db outage id={} worker={} confirmed={}",
                            id, workerId, confirmed);
                } else {
                    log.warn("ai.v2 lease renew transient failure id={} worker={} reason={}",
                            id, workerId, e.getMessage());
                }
            }
        }, renewSeconds, renewSeconds, TimeUnit.SECONDS);

        // 单飞锁续租：执行可能长于初始 TTL；只延长本请求占用的那一格。
        sessionGate.renew(record.getOwnerHash(), record.getSessionId(), record.getRequestId(),
                Math.max(600L, leaseSeconds * 2));
        try {
            // ③ 模型/工具/报告/终态写入前都检查：未标记失权且数据库时钟仍早于最后确认的租约截止时间。
            kernel.execute(id, workerId, generation,
                    () -> !leaseLost.get() && lastConfirmedLease.get() != null
                            && clock.get().isBefore(lastConfirmedLease.get()));
        } catch (RuntimeException e) {
            if (!leaseLost.get()) {
                boolean finished = store.finishClaimed(id, workerId, generation,
                        AiRequestStatus.FAILED.name(), "EXECUTOR_ERROR",
                        "执行器异常：" + e.getClass().getSimpleName(), null, null, null, clock.get());
                if (finished) {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("code", "EXECUTOR_ERROR");
                    payload.put("message", "执行器异常，本次运行已终止");
                    payload.put("retriable", true);
                    journal.appendTerminal(id, record.getSessionId(), "failed", payload);
                }
            }
            log.error("ai.v2 kernel crashed id={} worker={}", id, workerId, e);
        } finally {
            renewTask.cancel(false);
            sessionGate.release(record.getOwnerHash(), record.getSessionId(), record.getRequestId());
        }
    }
}
