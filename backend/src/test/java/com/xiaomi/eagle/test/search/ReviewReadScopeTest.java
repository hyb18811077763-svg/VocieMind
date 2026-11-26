package com.xiaomi.eagle.test.search;

import com.xiaomi.eagle.search.es.ReviewReadScope;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 问答在 aiExecutor 里跑：请求线程的 ThreadLocal 带不过去，必须在工作线程里显式绑来源，
 * 否则 read.ai 不生效、静默回落到关系库。这里验证绑定与 finally 恢复语义。
 */
class ReviewReadScopeTest {

    @Test
    void scopeIsVisibleOnlyInsideRunOnAnotherThread() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        AtomicReference<ReviewReadScope.Source> inside = new AtomicReference<>();
        AtomicReference<ReviewReadScope.Source> after = new AtomicReference<>();
        try {
            pool.submit(() -> {
                ReviewReadScope.run(ReviewReadScope.Source.AI, () -> inside.set(ReviewReadScope.current()));
                after.set(ReviewReadScope.current());
            }).get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(ReviewReadScope.Source.AI, inside.get());
        assertNull(after.get(), "任务结束后必须清理，线程复用不能串到下一个请求");
    }

    @Test
    void nestedScopeRestoresOuterSource() {
        ReviewReadScope.Source current = ReviewReadScope.with(ReviewReadScope.Source.SEARCH, () ->
                ReviewReadScope.with(ReviewReadScope.Source.REPORT, () -> {
                    assertEquals(ReviewReadScope.Source.REPORT, ReviewReadScope.current());
                    return ReviewReadScope.current();
                }));
        assertEquals(ReviewReadScope.Source.REPORT, current);
        assertNull(ReviewReadScope.current());
    }

    @Test
    void exceptionStillClears() {
        try {
            ReviewReadScope.run(ReviewReadScope.Source.WARNING, () -> {
                throw new IllegalStateException("boom");
            });
        } catch (IllegalStateException expected) {
            // 预期异常：清理仍要发生
        }
        assertNull(ReviewReadScope.current());
    }
}
