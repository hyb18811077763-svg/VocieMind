package com.xiaomi.eagle.ai.v2;

import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 后台执行器：把 PENDING 请求 CAS 成 RUNNING 后交给内核。
 *
 * <p>为什么要单独一层：HTTP 只收单，SSE 只订阅；执行器是唯一能把请求推入运行的地方，
 * 也是进程启动恢复（PENDING 重跑）的入口。CAS 失败说明请求已被取消/被别的执行器抢走，
 * 此时必须什么都不做，绝不能覆盖终态。
 */
@Slf4j
public class AiRequestExecutor {

    private final AiRequestStore store;
    private final AiExecutionKernel kernel;
    private final AiEventJournal journal;
    private final AiSessionGate sessionGate;
    private final Executor executor;

    public AiRequestExecutor(AiRequestStore store, AiExecutionKernel kernel, AiEventJournal journal,
                             AiSessionGate sessionGate, Executor executor) {
        this.store = store;
        this.kernel = kernel;
        this.journal = journal;
        this.sessionGate = sessionGate;
        this.executor = executor;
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
        AiRequestRecord record = store.findById(id).orElse(null);
        if (record == null) {
            return;
        }
        if (!AiRequestStatus.PENDING.name().equals(record.getStatus())) {
            return;
        }
        Instant now = Instant.now();
        if (!store.markRunning(id, now)) {
            return;
        }
        try {
            kernel.execute(id);
        } catch (RuntimeException e) {
            // 内核已尽量自行收尾；这里只兜「连收尾都失败」的极端情况。
            AiRequestRecord current = store.findById(id).orElse(null);
            if (current != null && AiRequestStatus.RUNNING.name().equals(current.getStatus())) {
                store.finish(id, AiRequestStatus.FAILED.name(), "EXECUTOR_ERROR",
                        "执行器异常：" + e.getClass().getSimpleName(), null, null, null, Instant.now());
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("code", "EXECUTOR_ERROR");
                payload.put("message", "执行器异常，本次运行已终止");
                payload.put("retriable", true);
                journal.appendTerminal(id, current.getSessionId(), "failed", payload);
            }
            log.error("ai.v2 kernel crashed id={}", id, e);
        } finally {
            sessionGate.release(record.getOwnerHash(), record.getSessionId(), record.getRequestId());
        }
    }
}
