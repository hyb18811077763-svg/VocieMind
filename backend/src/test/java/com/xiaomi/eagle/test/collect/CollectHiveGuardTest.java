package com.xiaomi.eagle.test.collect;

import com.xiaomi.eagle.collect.caifeng.HiveCallGuard;
import com.xiaomi.eagle.collect.caifeng.HiveTimeoutException;
import com.xiaomi.eagle.collect.config.CollectV3Properties;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 任务三验收（可靠性轮）：Hive 调用的等待上限是真的。
 *
 * <p>hive-jdbc 的 Thrift socket 不认 query timeout，HiveServer2 半死时消费线程会一直挂住。
 * 这里用「永远不返回的调用」验证：调用方在配置上限内拿到异常、卡住的连接被关闭，
 * 消费线程可以继续处理别的任务。
 */
class CollectHiveGuardTest {

    private HiveCallGuard guardOf(int timeoutSeconds) {
        CollectV3Properties properties = new CollectV3Properties();
        properties.getHive().setCallTimeoutSeconds(timeoutSeconds);
        return new HiveCallGuard(properties);
    }

    @Test
    void hangingHiveCallTimesOutWithinConfiguredLimit() {
        HiveCallGuard guard = guardOf(1);
        CountDownLatch forever = new CountDownLatch(1);
        long begin = System.currentTimeMillis();

        assertThrows(HiveTimeoutException.class, () -> guard.call("写评论", abort -> {
            try {
                forever.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return 1;
        }));

        long elapsed = System.currentTimeMillis() - begin;
        assertTrue(elapsed < 3_000, "必须在 1 秒上限附近返回，实际 " + elapsed + " 毫秒");
        forever.countDown();
        guard.shutdown();
    }

    @Test
    void stuckConnectionIsClosedOnTimeout() throws Exception {
        HiveCallGuard guard = guardOf(1);
        CountDownLatch forever = new CountDownLatch(1);
        AtomicBoolean closed = new AtomicBoolean(false);

        assertThrows(HiveTimeoutException.class, () -> guard.call("写商品", abort -> {
            abort.register(() -> closed.set(true));
            try {
                forever.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return 0;
        }));

        // 关闭动作在守护线程里做，允许一点延迟
        for (int i = 0; i < 40 && !closed.get(); i++) {
            Thread.sleep(50);
        }
        assertTrue(closed.get(), "超时后必须关闭卡住的连接，否则 HiveServer2 侧会话一直挂着");
        forever.countDown();
        guard.shutdown();
    }

    @Test
    void normalCallReturnsValue() {
        HiveCallGuard guard = guardOf(5);
        int value = guard.call("统计", abort -> 7);
        assertEquals(7, value);
        guard.shutdown();
    }

    @Test
    void interruptedCallerDoesNotSwallowInterrupt() throws Exception {
        HiveCallGuard guard = guardOf(30);
        CountDownLatch started = new CountDownLatch(1);
        Thread caller = new Thread(() -> {
            try {
                guard.call("慢查询", abort -> {
                    started.countDown();
                    try {
                        Thread.sleep(5_000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return 0;
                });
            } catch (RuntimeException ignore) {
                // 预期：中断被包装后抛出
            }
        });
        caller.start();
        assertTrue(started.await(5, TimeUnit.SECONDS));
        caller.interrupt();
        caller.join(5_000);
        assertTrue(!caller.isAlive(), "中断应让调用线程尽快返回");
        guard.shutdown();
    }
}
