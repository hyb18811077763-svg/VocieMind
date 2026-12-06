package com.xiaomi.eagle.analytics;

import com.xiaomi.eagle.contract.api.AnalyticsContractDtos;
import com.xiaomi.eagle.contract.auth.ScopeAuthException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 隔离在线交互问答与离线批量周报并发配额，防止批量任务打满 ES 拖垮在线问答。
 */
@Component
public class AnalyticsBulkhead {

    private final Semaphore interactivePermits;
    private final Semaphore batchPermits;
    private final long waitMs;

    public AnalyticsBulkhead(
            @Value("${voicemind.analytics.bulkhead.interactive-permits:16}") int interactiveMax,
            @Value("${voicemind.analytics.bulkhead.batch-permits:4}") int batchMax,
            @Value("${voicemind.analytics.bulkhead.wait-ms:1500}") long waitMs) {
        this.interactivePermits = new Semaphore(Math.max(1, interactiveMax), true);
        this.batchPermits = new Semaphore(Math.max(1, batchMax), true);
        this.waitMs = Math.max(100L, waitMs);
    }

    public <T> T execute(String callerClass, Supplier<T> action) {
        boolean batch = AnalyticsContractDtos.CallerClass.BATCH.name().equalsIgnoreCase(callerClass);
        Semaphore sem = batch ? batchPermits : interactivePermits;
        boolean acquired = false;
        try {
            acquired = sem.tryAcquire(waitMs, TimeUnit.MILLISECONDS);
            if (!acquired) {
                throw new ScopeAuthException(429,
                        batch ? "ANALYTICS_BATCH_BUSY" : "ANALYTICS_INTERACTIVE_BUSY",
                        "Analytics 并发配额已满，请稍后重试");
            }
            return action.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ScopeAuthException(503, "ANALYTICS_INTERRUPTED", "查询线程被中断");
        } finally {
            if (acquired) {
                sem.release();
            }
        }
    }
}
