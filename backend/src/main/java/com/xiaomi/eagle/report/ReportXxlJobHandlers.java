package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

/**
 * Report 微服务第一批 XXL-JOB 作业处理器（无任何定时日报任务，日报仅按需生成）：
 * <ul>
 *   <li>{@code voicemindWeeklyReportJob}：按上海时区触发自动周报或手工带参补跑，Handler 成功代表已幂等受理任务，正式完成以版本发布为准；</li>
 *   <li>{@code voicemindWeeklyReadinessJob}：巡检 {@code WAITING_DATA} 状态的自动周报并触发就绪复查，与本地 Worker 职责解耦。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReportXxlJobHandlers {

    private final ReportScheduler reportScheduler;
    private final ReportJobService reportJobService;
    private final ObjectMapper objectMapper;

    @XxlJob("voicemindWeeklyReportJob")
    public void voicemindWeeklyReportJob() {
        String rawParam = XxlJobHelper.getJobParam();
        LocalDate referenceDate = null;
        boolean refresh = false;
        // ① 解析可选调度参数（支持纯日期字符串 yyyy-MM-dd 或 JSON {"referenceDate":"...","refresh":false} 用于人工补跑）。
        if (rawParam != null && !rawParam.isBlank()) {
            String trimmed = rawParam.trim();
            try {
                if (trimmed.startsWith("{")) {
                    JsonNode node = objectMapper.readTree(trimmed);
                    if (node.hasNonNull("referenceDate") && !node.get("referenceDate").asText().isBlank()) {
                        referenceDate = LocalDate.parse(node.get("referenceDate").asText().trim());
                    }
                    refresh = node.path("refresh").asBoolean(false);
                } else {
                    referenceDate = LocalDate.parse(trimmed);
                }
            } catch (Exception badParam) {
                String msg = "INVALID_PARAM: " + badParam.getMessage();
                XxlJobHelper.log(msg);
                XxlJobHelper.handleFail(msg);
                return;
            }
        }
        try {
            // ② 复用同一周期业务唯一键幂等提交或唤醒自动周报任务。
            ReportModels.ProgressView view = (referenceDate != null || refresh)
                    ? reportScheduler.catchUpWeekly(referenceDate, refresh)
                    : reportScheduler.submitWeekly();
            if (view == null) {
                String skipMsg = "WEEKLY_SKIPPED: weeklySchedulerEnabled=false";
                XxlJobHelper.log(skipMsg);
                XxlJobHelper.handleSuccess(skipMsg);
                return;
            }
            String okMsg = "WEEKLY_ACCEPTED jobId=" + view.getJobId()
                    + " bizDate=" + view.getBizDate()
                    + " status=" + view.getStatus();
            XxlJobHelper.log(okMsg);
            XxlJobHelper.handleSuccess(okMsg);
        } catch (Exception ex) {
            log.warn("xxl-job voicemindWeeklyReportJob failed: {}", ex.getMessage(), ex);
            XxlJobHelper.log(ex);
            XxlJobHelper.handleFail("WEEKLY_SUBMIT_FAILED: " + ex.getMessage());
        }
    }

    @XxlJob("voicemindWeeklyReadinessJob")
    public void voicemindWeeklyReadinessJob() {
        try {
            // ① 扫描到期的 WAITING_DATA 自动周报并按条件租约执行数据就绪复查与生成推进。
            int checked = reportJobService.pollWaitingWeeklyJobs();
            String msg = "WEEKLY_READINESS_CHECKED count=" + checked;
            XxlJobHelper.log(msg);
            XxlJobHelper.handleSuccess(msg);
        } catch (Exception ex) {
            log.warn("xxl-job voicemindWeeklyReadinessJob failed: {}", ex.getMessage(), ex);
            XxlJobHelper.log(ex);
            XxlJobHelper.handleFail("WEEKLY_READINESS_FAILED: " + ex.getMessage());
        }
    }
}
