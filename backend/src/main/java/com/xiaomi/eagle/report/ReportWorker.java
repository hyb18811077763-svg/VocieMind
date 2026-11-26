package com.xiaomi.eagle.report;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 日报工作线程：轮询到期任务，手动提交时立刻唤醒。
 *
 * <p>提交接口只负责「入库 + 唤醒」，不等生成——模型调用要几十秒，HTTP 线程不能占着。
 * 真正的执行在 {@link #POOL} 里，租约与栅栏由 {@link ReportJobService} 保证，
 * 所以进程重启、并发点击、旧执行者迟到都不会出现重复发布。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReportWorker {

    private static final ExecutorService POOL = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "report-worker");
        thread.setDaemon(true);
        return thread;
    });

    private final ReportJobService jobService;
    private final ReportNotificationService notificationService;
    private final ReportProperties properties;

    @Scheduled(fixedDelayString = "${eagle.report.tick-ms:15000}")
    public void tick() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            int ran = jobService.runDue();
            if (ran > 0) {
                log.debug("report worker ran {} jobs", ran);
            }
            notificationService.flush();
        } catch (RuntimeException e) {
            log.warn("report tick failed: {}", e.getMessage());
        }
    }

    /** 手动提交后立刻开跑，不等下一次 tick。 */
    public void wake(Long jobId) {
        POOL.submit(() -> {
            try {
                jobService.runOne(jobId);
            } catch (RuntimeException e) {
                log.warn("report wake failed job={} err={}", jobId, e.getMessage());
            }
        });
    }

    @PreDestroy
    void shutdown() {
        POOL.shutdown();
        try {
            POOL.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
