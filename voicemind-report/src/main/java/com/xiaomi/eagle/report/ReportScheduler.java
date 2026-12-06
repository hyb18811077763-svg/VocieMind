package com.xiaomi.eagle.report;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;

/**
 * 报告定时提交调度器：
 * <ul>
 *   <li>日报：每日固定时间提交上一完整业务日（{@code eagle.report.scheduler-enabled}）；</li>
 *   <li>自动周报：每周固定时间按上海时区计算上一完整自然周（周一至周日，结束日为上个周日）并提交（{@code eagle.report.weekly-scheduler-enabled}）。</li>
 * </ul>
 * 与手动提交共用 {@link ReportJobService#submit} 与数据库周期唯一键，定时重入与多实例竞争只会复用同一业务任务。
 */
@Slf4j
@Component
public class ReportScheduler {

    private final ReportJobService jobService;
    private final ReportWorker worker;
    private final ReportProperties properties;
    private final Clock clock;

    @Autowired
    public ReportScheduler(ReportJobService jobService, ReportWorker worker, ReportProperties properties) {
        this(jobService, worker, properties, Clock.system(ReportJobService.ZONE));
    }

    public ReportScheduler(ReportJobService jobService, ReportWorker worker,
                           ReportProperties properties, Clock clock) {
        this.jobService = jobService;
        this.worker = worker;
        this.properties = properties;
        this.clock = clock == null ? Clock.system(ReportJobService.ZONE) : clock;
    }

    /** 按参考日期计算上一完整自然周（周一至周日）的结束日，天然兼容跨月、跨年边界。 */
    public static LocalDate previousCompleteWeekEnd(LocalDate referenceDate) {
        LocalDate base = referenceDate == null ? LocalDate.now(ReportJobService.ZONE) : referenceDate;
        return base.with(TemporalAdjusters.previous(DayOfWeek.SUNDAY));
    }

    @Scheduled(cron = "${eagle.report.daily-cron:0 0 7 * * *}", zone = "Asia/Shanghai")
    public void submitDaily() {
        if (!properties.isEnabled() || !properties.isSchedulerEnabled()) {
            return;
        }
        LocalDate bizDate = LocalDate.now(clock).minusDays(1);
        try {
            ReportModels.ProgressView view = jobService.submit(ReportModels.DAILY, bizDate, null, false);
            log.info("report scheduler submitted daily {} job={}", bizDate, view.getJobId());
            worker.wake(view.getJobId());
        } catch (RuntimeException e) {
            log.warn("report scheduler submit daily failed {}: {}", bizDate, e.getMessage());
        }
    }

    @Scheduled(cron = "${eagle.report.weekly-cron:0 30 7 ? * MON}", zone = "Asia/Shanghai")
    public ReportModels.ProgressView submitWeekly() {
        if (!properties.isEnabled() || !properties.isWeeklySchedulerEnabled()) {
            return null;
        }
        return submitWeeklyForReference(LocalDate.now(clock), false);
    }

    /**
     * 错峰/停机恢复补跑周报：依据参考日期计算上一完整自然周，幂等提交或复用周报任务。
     */
    public ReportModels.ProgressView catchUpWeekly(LocalDate referenceDate, boolean refresh) {
        if (!properties.isEnabled()) {
            throw new IllegalStateException("报告总开关未启用（eagle.report.enabled=false）");
        }
        LocalDate ref = referenceDate == null ? LocalDate.now(clock) : referenceDate;
        return submitWeeklyForReference(ref, refresh);
    }

    private ReportModels.ProgressView submitWeeklyForReference(LocalDate referenceDate, boolean refresh) {
        LocalDate weekEnd = previousCompleteWeekEnd(referenceDate);
        String scopeKey = properties.getWeeklyDatasetKey() == null || properties.getWeeklyDatasetKey().isBlank()
                ? null : properties.getWeeklyDatasetKey().trim();
        try {
            ReportModels.ProgressView view = jobService.submit(
                    ReportModels.WEEKLY, weekEnd, null, refresh, scopeKey);
            log.info("report scheduler submitted weekly {}..{} job={} period={}",
                    weekEnd.minusDays(6), weekEnd, view.getJobId(),
                    ReportModels.periodKey(ReportModels.WEEKLY, weekEnd));
            worker.wake(view.getJobId());
            return view;
        } catch (RuntimeException e) {
            log.warn("report scheduler submit weekly failed end={}: {}", weekEnd, e.getMessage());
            return null;
        }
    }
}
