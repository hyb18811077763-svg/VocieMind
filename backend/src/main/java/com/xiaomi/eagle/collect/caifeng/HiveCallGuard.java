package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Hive 调用的等待上限。
 *
 * <p>为什么必须有：{@code hive-jdbc} 的 Thrift socket 不设读超时，HiveServer2 半死
 * （容器被 pause、网络黑洞）时消费线程会一直挂在 socket 读上，{@code setQueryTimeout}
 * 管不到。这里把每次 Hive 操作放到独立线程执行，调用线程最多等
 * {@code eagle.collect.v3.hive.call-timeout-seconds} 秒，超时就中断并抛出
 * {@link HiveTimeoutException}，消费线程得以继续处理别的任务。
 *
 * <p>超时后还会在后台尝试关闭登记过的语句与连接：卡住的连接不关，HiveServer2 侧会一直
 * 挂着这个会话；关闭动作本身可能阻塞，所以放在守护线程里做，不挡调用方。
 *
 * <p>注意：被中断的那次写入可能仍然迟到落盘。因此 Hive 写入必须是确定性的
 * （按 {@code archive_key} 整分区覆盖），迟到的那份只覆盖同一份内容。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class HiveCallGuard {

    private final CollectV3Properties properties;

    private final ExecutorService worker = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "hive-call");
        t.setDaemon(true);
        return t;
    });

    /** 一次调用的可关闭资源登记表；超时由看门狗线程统一关闭。 */
    public static final class Abort {
        private final List<AutoCloseable> resources = new ArrayList<>();

        public synchronized void register(AutoCloseable closeable) {
            resources.add(closeable);
        }

        public synchronized void abort() {
            for (AutoCloseable c : resources) {
                try {
                    c.close();
                } catch (Exception ignore) {
                    // 关闭失败只能放弃：调用方已经拿到超时结论
                }
            }
            resources.clear();
        }
    }

    /** 带超时执行；body 拿到的 {@link Abort} 用于登记语句与连接。 */
    public <T> T call(String op, java.util.function.Function<Abort, T> body) {
        long timeoutMs = Math.max(properties.getHive().getCallTimeoutSeconds(), 1) * 1000L;
        Abort abort = new Abort();
        Callable<T> task = () -> body.apply(abort);
        Future<T> future = worker.submit(task);
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            Thread watchdog = new Thread(abort::abort, "hive-call-abort");
            watchdog.setDaemon(true);
            watchdog.start();
            log.error("Hive 操作超时，已中断并尝试关闭连接: op={} timeoutMs={}", op, timeoutMs);
            throw new HiveTimeoutException("Hive " + op + " 超过 " + timeoutMs + " 毫秒未返回");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new IllegalStateException("Hive " + op + " 被中断", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Hive " + op + " 失败: " + cause.getMessage(), cause);
        }
    }

    @PreDestroy
    public void shutdown() {
        worker.shutdownNow();
    }
}
