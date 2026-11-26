package com.xiaomi.eagle.report;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

/**
 * 日报定时提交：每天固定时间提交上一完整业务日。
 *
 * <p>与手动生成走同一个 {@link ReportJobService#submit}，所以「定时和手动撞车」
 * 只会落到同一个业务任务上；演示环境默认关掉（{@code scheduler-enabled=false}），
 * 避免没有上游批次时每天制造一条等待超时告警。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReportScheduler {

    private final ReportJobService jobService;
    private final ReportWorker worker;
    private final ReportProperties properties;

    @Scheduled(cron = "${eagle.report.daily-cron:0 0 7 * * *}", zone = "Asia/Shanghai")
    public void submitDaily() {
        if (!properties.isEnabled() || !properties.isSchedulerEnabled()) {
            return;
        }
        LocalDate bizDate = LocalDate.now(ReportJobService.ZONE).minusDays(1);
        try {
            ReportModels.ProgressView view = jobService.submit(ReportModels.DAILY, bizDate, null, false);
            log.info("report scheduler submitted daily {} job={}", bizDate, view.getJobId());
            worker.wake(view.getJobId());
        } catch (RuntimeException e) {
            log.warn("report scheduler submit failed {}: {}", bizDate, e.getMessage());
        }
    }
}
