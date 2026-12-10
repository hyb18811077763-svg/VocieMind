package com.xiaomi.eagle.report;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.common.BusinessException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 日报 V2 入口：提交任务、轮询进度、查版本。
 *
 * <p>前端保持研判中心原有的「生成按钮 + 日期选择」，只是把同步生成换成
 * 「提交拿到 jobId，再轮询到这个任务进入终态」。
 */
@Tag(name = "11-智能日报V2", description = "日报后台任务、进度与版本历史")
@RestController
@RequestMapping("/api/ai")
@RequiredArgsConstructor
public class ReportController {

    private final ReportJobService jobService;
    private final ReportWorker worker;
    private final ReportProperties properties;
    private final ReportRecordRepository recordRepository;
    private final ReportJobRepository jobRepository;
    private final ReportAccessGuard accessGuard;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ReportScheduler scheduler;

    public record SubmitRequest(String type,
                                @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                String sku,
                                Boolean refresh,
                                /** 外部范围：ds:<名称>:<user|demo|official>，可带 |sku: */
                                String scopeKey,
                                /** scopeKey 的别名（前端历史字段） */
                                String datasetKey,
                                /** type 的别名：文档与前端用的是 reportType */
                                String reportType,
                                /** date 的别名：前端传的是 period（业务日期） */
                                @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate period) {

        /** 兼容两种写法：不认别名会把周报静默当成日报。 */
        public String resolvedType() {
            if (type != null && !type.isBlank()) {
                return type;
            }
            return reportType == null || reportType.isBlank() ? ReportModels.DAILY : reportType;
        }

        public LocalDate resolvedDate() {
            return date != null ? date : period;
        }

        /** scopeKey 优先，其次 datasetKey 别名。 */
        public String resolvedScope() {
            if (scopeKey != null && !scopeKey.isBlank()) {
                return scopeKey;
            }
            return datasetKey == null || datasetKey.isBlank() ? null : datasetKey;
        }
    }

    @Operation(summary = "提交日报任务（同业务键复用，refresh=true 在同一任务下开新一轮）")
    @PostMapping("/report-jobs")
    public ApiResponse<ReportModels.ProgressView> submit(@RequestBody(required = false) SubmitRequest request) {
        SubmitRequest body = request == null
                ? new SubmitRequest(null, null, null, null, null, null, null, null)
                : request;
        requireScheduledReportType(body.resolvedType());
        ReportModels.ProgressView view = jobService.submit(body.resolvedType(), body.resolvedDate(), body.sku(),
                Boolean.TRUE.equals(body.refresh()), body.resolvedScope());
        worker.wake(view.getJobId());
        return ApiResponse.ok(view);
    }

    @Operation(summary = "就绪预检：日报/周报在提交前先看范围是否齐（前端据此展示周报入口）")
    @GetMapping("/report-jobs/readiness")
    public ApiResponse<Map<String, Object>> readiness(
            @RequestParam(defaultValue = "DAILY") String type,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) String sku,
            @RequestParam(required = false) String scopeKey) {
        return ApiResponse.ok(jobService.probeReadiness(type, date, sku, scopeKey));
    }

    @Operation(summary = "任务进度：状态、阶段、快照、校验结论")
    @GetMapping("/report-jobs/{id}")
    public ApiResponse<ReportModels.ProgressView> progress(@PathVariable Long id) {
        return ApiResponse.ok(jobService.progress(id));
    }

    @Operation(summary = "某天的任务列表（含等待数据/失败原因）")
    @GetMapping("/report-jobs")
    public ApiResponse<List<Map<String, Object>>> jobs(
            @RequestParam(defaultValue = "DAILY") String type,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        LocalDate day = date == null ? LocalDate.now(ReportJobService.ZONE).minusDays(1) : date;
        List<Map<String, Object>> rows = jobRepository.findByReportTypeAndBizDateOrderByIdAsc(type, day).stream()
                .map(job -> Map.<String, Object>of(
                        "jobId", job.getId(),
                        "scopeKey", job.getScopeKey(),
                        "status", job.getStatus(),
                        "stage", job.getStage(),
                        "errorCode", job.getErrorCode() == null ? "" : job.getErrorCode(),
                        "errorMessage", job.getErrorMessage() == null ? "" : job.getErrorMessage()))
                .toList();
        return ApiResponse.ok(rows);
    }

    @Operation(summary = "重新生成：同一业务任务下再跑一轮")
    @PostMapping("/report-jobs/{id}/retry")
    public ApiResponse<ReportModels.ProgressView> retry(@PathVariable Long id) {
        ReportJob job = jobRepository.findById(id)
                .orElseThrow(() -> new BusinessException("日报任务不存在：" + id));
        requireScheduledReportType(job.getReportType());
        ReportModels.ProgressView view = jobService.submit(job.getReportType(), job.getBizDate(),
                skuOf(job), true);
        worker.wake(view.getJobId());
        return ApiResponse.ok(view);
    }

    private static void requireScheduledReportType(String type) {
        // ① 日报由 AI 助手验收后发布，旧任务接口只接受周报写入。
        if (ReportModels.DAILY.equalsIgnoreCase(type.trim())) {
            throw new BusinessException(410, "请通过 AI 助手生成或重新生成日报");
        }
    }

    @Operation(summary = "已发布记录：给定日期返回当前版本，缺省返回最近历史")
    @GetMapping("/report-records")
    public ApiResponse<Object> records(
            @RequestParam(defaultValue = "DAILY") String type,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestHeader HttpHeaders headers) {
        // 列表先认身份，再按授权数据集过滤：不认识的报告不返回，而不是整表下发
        ReportAccessGuard.Caller caller = accessGuard.requireRead(headers, "查看报告列表");
        if (date == null) {
            return ApiResponse.ok(jobService.latestVersions(type).stream()
                    .filter(view -> accessGuard.canReadScope(caller,
                            accessGuard.scopeKeyOfRecord(view.getRecordId())))
                    .toList());
        }
        return ApiResponse.ok(recordRepository
                .findByReportTypeAndBizDateOrderByPublishedAtDesc(type, date).stream()
                .filter(record -> record.getCurrentVersionId() != null)
                .filter(record -> accessGuard.canReadScope(caller, record.getScopeKey()))
                .findFirst()
                .map(record -> jobService.versionDetail(record.getCurrentVersionId()))
                .orElse(null));
    }

    @Operation(summary = "按报告记录打开：返回该记录当前发布版本（历史以 recordId 为键）")
    @GetMapping("/report-records/{id}")
    public ApiResponse<Object> record(
            @PathVariable Long id,
            @RequestHeader HttpHeaders headers) {
        accessGuard.requireRecordRead(headers, id, "查看报告正文");
        ReportRecord record = recordRepository.findById(id)
                .orElseThrow(() -> new BusinessException("报告记录不存在：" + id));
        if (record.getCurrentVersionId() == null) {
            return ApiResponse.ok(null);
        }
        return ApiResponse.ok(jobService.versionDetail(record.getCurrentVersionId()));
    }

    @Operation(summary = "某份日报的版本列表（历史切换）")
    @GetMapping("/report-records/{id}/versions")
    public ApiResponse<List<ReportModels.VersionView>> versions(
            @PathVariable Long id,
            @RequestHeader HttpHeaders headers) {
        accessGuard.requireRecordRead(headers, id, "查看报告版本历史");
        return ApiResponse.ok(jobService.versions(id));
    }

    @Operation(summary = "版本详情：完整报告 + 校验结论 + 快照元数据")
    @GetMapping("/report-versions/{id}")
    public ApiResponse<ReportModels.VersionDetail> version(
            @PathVariable Long id,
            @RequestHeader HttpHeaders headers) {
        // 旧入口同样按对象级范围收口：不能因为「换了条路径」就把正文放回匿名可读
        accessGuard.requireVersionRead(headers, id, "查看报告正文");
        return ApiResponse.ok(jobService.versionDetail(id));
    }

    @Operation(summary = "自动周报补跑：调度停机或上游迟到后幂等补交上一完整自然周周报")
    @PostMapping("/report-jobs/weekly/catch-up")
    public ApiResponse<ReportModels.ProgressView> catchUpWeekly(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate referenceDate,
            @RequestParam(defaultValue = "false") boolean refresh,
            @RequestHeader HttpHeaders headers) {
        // ① 补跑会创建或刷新任务，具备报告读权限的用户不能触发。
        if (!accessGuard.requireRead(headers, "触发自动周报补跑").admin()) {
            throw new BusinessException(403, "自动周报补跑仅允许管理员执行");
        }
        if (scheduler == null) {
            throw new BusinessException("周报调度器未启用");
        }
        return ApiResponse.ok(scheduler.catchUpWeekly(referenceDate, refresh));
    }

    @Operation(summary = "开关与调度状态，供前端决定是否显示 V2 入口")
    @GetMapping("/report-jobs/config")
    public ApiResponse<Map<String, Object>> config() {
        return ApiResponse.ok(Map.of(
                "enabled", properties.isEnabled(),
                "weeklySchedulerEnabled", properties.isWeeklySchedulerEnabled(),
                "xxlJobEnabled", properties.isXxlJobEnabled(),
                "weeklyCron", properties.getWeeklyCron(),
                "metricVersion", properties.getMetricVersion(),
                "minSample", properties.getMinSample()));
    }

    private String skuOf(ReportJob job) {
        String scopeJson = job.getScopeJson();
        if (scopeJson == null || scopeJson.isBlank()) {
            return null;
        }
        int index = scopeJson.indexOf("|sku:");
        if (index >= 0) {
            return job.getScopeKey().substring(index + 5);
        }
        return null;
    }
}
