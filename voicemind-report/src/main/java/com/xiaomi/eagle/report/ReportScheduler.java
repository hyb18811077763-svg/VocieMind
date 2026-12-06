package com.xiaomi.eagle.report;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;

/**
 * 自动周报周期计算与幂等提交入口（定时日报已下线，日报仅由用户在 AI 助手按需发起）：
 * <ul>
 *   <li>定时入口已统一迁移至 XXL-JOB {@code voicemindWeeklyReportJob}，本类不再挂载任何本地 {@code @Scheduled} Cron，杜绝双触发源；</li>
 *   <li>按上海时区计算上一完整自然周（周一至周日，结束日为上个周日），与人工补跑共用同一业务唯一键。</li>
 * </ul>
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

    /** 按参考日期计算上一完整自然周（周一至周日）的结束日，兼容跨月、跨年自然周边界。 */
    public static LocalDate previousCompleteWeekEnd(LocalDate referenceDate) {
        LocalDate base = referenceDate == null ? LocalDate.now(ReportJobService.ZONE) : referenceDate;
        return base.with(TemporalAdjusters.previous(DayOfWeek.SUNDAY));
    }

    /**
     * 提交上一完整自然周自动周报（供 XXL-JOB {@code voicemindWeeklyReportJob} 调用）。
     */
    public ReportModels.ProgressView submitWeekly() {
        if (!properties.isEnabled() || !properties.isWeeklySchedulerEnabled()) {
            return null;
        }
        return submitWeeklyForReference(LocalDate.now(clock), false);
    }

    /**
     * 错峰/停机恢复或 XXL-JOB 带参补跑周报：依据参考日期计算上一完整自然周，幂等提交或复用同一周报任务。
     */
    public ReportModels.ProgressView catchUpWeekly(LocalDate referenceDate, boolean refresh) {
        if (!properties.isEnabled()) {
            throw new IllegalStateException("报告总开关未启用（eagle.report.enabled=false）");
        }
        LocalDate ref = referenceDate == null ? LocalDate.now(clock) : referenceDate;
        return submitWeeklyForReference(ref, refresh);
    }

    private ReportModels.ProgressView submitWeeklyForReference(LocalDate referenceDate, boolean refresh) {
        // ① 计算上一完整自然周结束日并解析目标数据集范围。
        LocalDate weekEnd = previousCompleteWeekEnd(referenceDate);
        String scopeKey = properties.getWeeklyDatasetKey() == null || properties.getWeeklyDatasetKey().isBlank()
                ? null : properties.getWeeklyDatasetKey().trim();
        try {
            // ② 复用 ReportJobService.submit 的周期唯一键落库任务并立即异步唤醒 Worker 执行。
            ReportModels.ProgressView view = jobService.submit(
                    ReportModels.WEEKLY, weekEnd, null, refresh, scopeKey);
            log.info("report weekly submitted range={}..{} job={} period={}",
                    weekEnd.minusDays(6), weekEnd, view.getJobId(),
                    ReportModels.periodKey(ReportModels.WEEKLY, weekEnd));
            worker.wake(view.getJobId());
            return view;
        } catch (RuntimeException e) {
            log.warn("report weekly submit failed end={}: {}", weekEnd, e.getMessage());
            throw e;
        }
    }
}
