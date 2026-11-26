package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.conversation.AiRunCoordinator;
import com.xiaomi.eagle.ai.conversation.AiActiveRunRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 全局门控回归：并发上限、等待上限、队列超时兜底、取消不降级。
 *
 * <p>这些断言对应修复书 D4：同步入口与 SSE 必须共用同一套名额，
 * 否则「最多 4 个并发模型」只是写在文档里的数字。
 */
class AiGlobalBudgetTest {

    private AiRunContext ctx(long modelBudgetMs) {
        return new AiRunContext("req-" + System.nanoTime(), "owner", "session",
                System.currentTimeMillis(), modelBudgetMs, 25000L, 3, 4, null);
    }

    @Test
    void atMostTwoConcurrentAiJobsRun() throws Exception {
        AiRunCoordinator coordinator = new AiRunCoordinator(2, 16, 500L, 20000L, 25000L, 3, 4);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Thread t = new Thread(() -> coordinator.execute(ctx(20000L), c -> {
                int now = active.incrementAndGet();
                peak.accumulateAndGet(now, Math::max);
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                active.decrementAndGet();
                return "ai";
            }, c -> "rule"));
            t.start();
            threads.add(t);
        }
        Thread.sleep(300);
        release.countDown();
        for (Thread t : threads) {
            t.join(5000);
        }
        // 4 个任务同时提交，但真正进入 AI 分支的峰值不得超过信号量许可数。
        assertEquals(2, peak.get());
    }

    @Test
    void queueOverflowFallsBackToRuleImmediately() throws Exception {
        AiRunCoordinator coordinator = new AiRunCoordinator(1, 0, 1000L, 20000L, 25000L, 3, 4);
        CountDownLatch hold = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        Thread holder = new Thread(() -> coordinator.execute(ctx(20000L), c -> {
            started.countDown();
            try {
                hold.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "ai";
        }, c -> "rule"));
        holder.start();
        assertTrue(started.await(2, TimeUnit.SECONDS));

        long start = System.currentTimeMillis();
        String result = coordinator.execute(ctx(20000L), c -> "ai", c -> "rule");
        long elapsed = System.currentTimeMillis() - start;
        hold.countDown();
        holder.join(5000);

        assertEquals("rule", result);
        assertTrue(elapsed < 500, "队列满时必须立刻兜底，实际耗时 " + elapsed + "ms");
    }

    @Test
    void aiFailureDegradesOnceAndRuleBranchRunsOnce() {
        AiRunCoordinator coordinator = new AiRunCoordinator(2, 4, 200L, 20000L, 25000L, 3, 4);
        AtomicInteger aiCalls = new AtomicInteger();
        AtomicInteger ruleCalls = new AtomicInteger();
        String result = coordinator.execute(ctx(20000L), c -> {
            aiCalls.incrementAndGet();
            throw new IllegalStateException("model down");
        }, c -> {
            ruleCalls.incrementAndGet();
            return "rule";
        });
        assertEquals("rule", result);
        assertEquals(1, aiCalls.get());
        assertEquals(1, ruleCalls.get(), "降级只能发生一次，规则分支不得再次调用模型");
    }

    @Test
    void cancelledRequestNeverRunsAiOrRule() {
        AiRunCoordinator coordinator = new AiRunCoordinator(2, 4, 200L, 20000L, 25000L, 3, 4);
        AiRunContext context = ctx(20000L);
        assertTrue(context.cancel("USER_CANCELLED"));
        AtomicInteger calls = new AtomicInteger();
        assertThrows(AiRunCoordinator.CancelledException.class,
                () -> coordinator.execute(context, c -> {
                    calls.incrementAndGet();
                    return "ai";
                }, c -> {
                    calls.incrementAndGet();
                    return "rule";
                }));
        assertEquals(0, calls.get(), "取消后不得再触发模型或规则兜底");
    }

    @Test
    void cancelledDuringAiWorkDoesNotFallBackToRule() throws Exception {
        AiRunCoordinator coordinator = new AiRunCoordinator(2, 4, 200L, 20000L, 25000L, 3, 4);
        AiRunContext context = ctx(20000L);
        AtomicInteger ruleCalls = new AtomicInteger();
        Thread canceller = new Thread(() -> {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            context.cancel("USER_CANCELLED");
        });
        canceller.start();
        assertThrows(AiRunCoordinator.CancelledException.class, () -> coordinator.execute(context, c -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "ai";
        }, c -> {
            ruleCalls.incrementAndGet();
            return "rule";
        }));
        canceller.join(2000);
        assertEquals(0, ruleCalls.get());
        assertEquals(2, coordinator.availablePermits(), "异常结束后许可必须全部归还");
    }

    @Test
    void modelCallBudgetStopsTheFifthRequest() {
        AiRunContext context = ctx(20000L);
        for (int i = 1; i <= 4; i++) {
            assertTrue(context.tryStartModelCall(), "第 " + i + " 次模型请求应放行");
        }
        assertFalse(context.tryStartModelCall(), "第 5 次模型请求必须在发出前被拦");
        assertEquals(4, context.modelCalls());
    }

    @Test
    void toolCallBudgetStopsTheFourthCall() {
        AiRunContext context = ctx(20000L);
        assertTrue(context.tryStartToolCall());
        assertTrue(context.tryStartToolCall());
        assertTrue(context.tryStartToolCall());
        assertFalse(context.tryStartToolCall(), "第 4 次工具调用必须被拒绝");
        assertEquals(3, context.toolCalls());
    }

    @Test
    void registryCancelsSameSessionAndIdempotentlyRemoves() {
        AiActiveRunRegistry registry = new AiActiveRunRegistry();
        AiRunContext a = ctx(20000L);
        AiRunContext b = ctx(20000L);
        assertTrue(registry.register("owner", "req-a", "s1", a));
        assertTrue(registry.register("owner", "req-b", "s1", b));
        assertFalse(registry.register("owner", "req-a", "s1", a), "同一 requestId 不得重复登记");

        registry.cancelSession("owner", "s1", "SESSION_DELETED");
        assertTrue(a.cancelled());
        assertTrue(b.cancelled());

        registry.remove("owner", "req-a");
        assertFalse(registry.active("owner", "req-a"));
        assertEquals(1, registry.size());
        registry.clear();
    }

    @Test
    void deadlineIsNotExtendedByOneSecond() {
        AiRunContext context = new AiRunContext("req-deadline", "owner", null,
                System.currentTimeMillis(), 50L, 100L, 3, 4, null);
        try {
            Thread.sleep(120);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertEquals(0L, context.modelRemainingMillis(), "预算耗尽后必须返回 0，而不是赠送 1 秒");
        assertTrue(context.expired());
    }
}
