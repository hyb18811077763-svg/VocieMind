package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.common.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 日报任务服务：提交、进度、领取与执行。
 *
 * <p>三条硬规则：
 * <ol>
 *   <li><b>一个业务任务</b>：{@code reportType + bizDate + scopeKey} 唯一，重复提交只会复用；</li>
 *   <li><b>一次领取一个执行者</b>：条件 UPDATE 抢占 + 租约，重启后过期任务可被重新领取；</li>
 *   <li><b>终态只写一次</b>：发布与失败都校验租约归属，旧执行者迟到返回写不进来。</li>
 * </ol>
 *
 * <p>模型调用期间不持有数据库事务：取数、快照、解读、校验各自短事务，
 * 只有「版本入库 + 指针切换」放在一个事务里。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportJobService {

    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final ReportJobRepository jobRepository;
    private final ReportRunRepository runRepository;
    private final ReportSnapshotRepository snapshotRepository;
    private final ReportRecordRepository recordRepository;
    private final ReportVersionRepository versionRepository;
    private final ReportReadinessPort readinessService;
    private final ReportMetricService metricService;
    private final ReportSnapshotService snapshotService;
    private final ReportAnalysisService analysisService;
    private final ReportValidationService validationService;
    private final ReportPayloadService payloadService;
    private final ReportPublicationService publicationService;
    private final ReportPublicationV2Service publicationV2;
    private final ReportNotificationService notificationService;
    private final ReportConfigService configService;
    private final ReportBodyStore bodyStore;
    private final ReportProperties properties;
    private final ReportNarrativeService narrativeService;
    private final ObjectMapper objectMapper;
    private final AnalyticsRemoteClient analyticsClient;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ProductAuthRemoteClient productAuthClient;

    private final String instanceId = UUID.randomUUID().toString().substring(0, 8);
    private final java.util.concurrent.ScheduledExecutorService leaseHeartbeats =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "report-lease-heartbeat");
                t.setDaemon(true);
                return t;
            });

    // ---------------------------------------------------------------- 提交

    /** 兼容旧调用（定时提交/重试）：不带外部范围，沿用当前数据集配置。 */
    public ReportModels.ProgressView submit(String reportType, LocalDate bizDate, String sku, boolean refresh) {
        return submit(reportType, bizDate, sku, refresh, null);
    }

    /**
     * 提交（或复用）一个业务任务。手动生成与定时提交走同一个方法。
     *
     * @param refresh  true 表示「重新生成」：在同一任务下开新一轮，版本号继续递增
     * @param scopeKey 外部指定范围（{@code ds:<名称>:<user|demo|official>} 或再加 {@code |sku:}）；
     *                 空表示沿用当前数据集配置
     */
    public ReportModels.ProgressView submit(String reportType, LocalDate bizDate, String sku, boolean refresh,
                                            String scopeKey) {
        if (!properties.isEnabled()) {
            throw new BusinessException("日报 V2 未开启（eagle.report.enabled=false）");
        }
        String type = normalizeType(reportType);
        LocalDate date = bizDate == null ? LocalDate.now(ZONE).minusDays(1) : bizDate;
        if (date.isAfter(LocalDate.now(ZONE))) {
            throw new BusinessException("业务日期不能晚于今天：" + date);
        }
        String industry = "电商";
        boolean simulated = true;
        // 传了 scopeKey 就原样采用（含 official/demo 域），并校验白名单；没传才回到默认数据集
        ReportModels.ReportScope scope = ReportScopes.resolve(type, date, scopeKey, sku, industry, simulated,
                properties.getAllowedScopeKeys());

        ReportJob job = findOrCreate(scope);
        if (refresh && !ReportModels.RUNNING.equals(job.getStatus())) {
            job.setStatus(ReportModels.PENDING);
            job.setStage(ReportModels.STAGE_SUBMITTED);
            job.setErrorCode(null);
            job.setErrorMessage(null);
            job.setWaitStartedAt(null);
            job.setNextAttemptAt(LocalDateTime.now());
            job.setUpdatedAt(LocalDateTime.now());
            job = jobRepository.save(job);
        }
        return progress(job.getId());
    }

    /**
     * 只读就绪预检：前端据此决定「周报入口是否出现」、演示前是否需要先补同步。
     *
     * <p>与任务执行走同一个 {@link ReportReadinessPort}，避免「页面说就绪、提交却在等待」。
     */
    public Map<String, Object> probeReadiness(String reportType, LocalDate bizDate, String sku) {
        return probeReadiness(reportType, bizDate, sku, null);
    }

    /** 就绪预检：带 scopeKey 时按指定数据集探（官方数据集走 OfficialReadinessService）。 */
    public Map<String, Object> probeReadiness(String reportType, LocalDate bizDate, String sku,
                                              String scopeKey) {
        String type = normalizeType(reportType);
        LocalDate date = bizDate == null ? LocalDate.now(ZONE).minusDays(1) : bizDate;
        String industry = "电商";
        boolean simulated = true;
        ReportModels.ReportScope scope = ReportScopes.resolve(type, date, scopeKey, sku, industry, simulated,
                properties.getAllowedScopeKeys());
        ReportModels.Readiness readiness = readinessService.check(scope);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("reportType", type);
        out.put("bizDate", date.toString());
        out.put("scopeKey", scope.scopeKey());
        out.put("datasetKey", scope.datasetKey());
        out.put("ready", readiness.ready());
        out.put("blocking", readiness.blocking());
        out.put("note", readiness.note());
        out.put("zeroComments", readiness.zeroComments());
        out.put("dataVersion", readiness.dataVersion());
        if (readiness.credential() != null) {
            ReportModels.Readiness.Credential c = readiness.credential();
            out.put("windowStart", String.valueOf(c.windowStart()));
            out.put("windowEndExclusive", String.valueOf(c.windowEndExclusive()));
            out.put("dataCount", c.dataCount());
            out.put("coveredWindows", c.coveredWindows());
        }
        return out;
    }

    private ReportJob findOrCreate(ReportModels.ReportScope scope) {
        Optional<ReportJob> existing = jobRepository.findByReportTypeAndBizDateAndScopeKey(
                scope.reportType(), scope.bizDate(), scope.scopeKey());
        if (existing.isPresent()) {
            return existing.get();
        }
        String periodKey = ReportModels.periodKey(scope.reportType(), scope.bizDate());
        // 周期幂等：先按 (type, scope, period) 认领已有任务，再决定是否新建
        Optional<ReportJob> samePeriod = jobRepository.findFirstByReportTypeAndScopeKeyAndPeriodKeyOrderByIdDesc(scope.reportType(), scope.scopeKey(),
                periodKey);
        if (samePeriod.isPresent()) {
            return samePeriod.get();
        }
        ReportJob job = new ReportJob();
        job.setReportType(scope.reportType());
        job.setBizDate(scope.bizDate());
        job.setScopeKey(scope.scopeKey());
        job.setPeriodKey(periodKey);
        job.setScopeJson(json(Map.of("sku", scope.sku() == null ? "" : scope.sku(),
                "datasetKey", scope.datasetKey())));
        job.setStatus(ReportModels.PENDING);
        job.setStage(ReportModels.STAGE_SUBMITTED);
        job.setNextAttemptAt(LocalDateTime.now());
        try {
            return jobRepository.save(job);
        } catch (DataIntegrityViolationException e) {
            // 并发提交撞唯一键：另一个请求已经建好，直接复用。
            return jobRepository.findFirstByReportTypeAndScopeKeyAndPeriodKeyOrderByIdDesc(scope.reportType(), scope.scopeKey(), periodKey)
                    .or(() -> jobRepository.findByReportTypeAndBizDateAndScopeKey(scope.reportType(),
                            scope.bizDate(), scope.scopeKey()))
                    .orElseThrow(() -> e);
        }
    }

    // ---------------------------------------------------------------- 查询

    public ReportModels.ProgressView progress(Long jobId) {
        ReportJob job = jobRepository.findById(jobId)
                .orElseThrow(() -> new BusinessException("日报任务不存在：" + jobId));
        ReportModels.ProgressView.ProgressViewBuilder view = ReportModels.ProgressView.builder()
                .jobId(job.getId())
                .reportType(job.getReportType())
                .bizDate(job.getBizDate())
                .scopeKey(job.getScopeKey())
                .status(job.getStatus())
                .stage(job.getStage())
                .attempts(job.getAttempts())
                .errorCode(job.getErrorCode())
                .errorMessage(job.getErrorMessage())
                .blocking(ReportModels.WAITING_DATA.equals(job.getStatus()) ? job.getErrorCode() : null)
                .note(job.getErrorMessage())
                .watermark(null)
                .nextAttemptAt(job.getNextAttemptAt())
                .updatedAt(job.getUpdatedAt())
                .versionId(job.getCurrentVersionId())
                .terminal(ReportModels.PUBLISHED.equals(job.getStatus())
                        || ReportModels.FAILED.equals(job.getStatus()));

        runRepository.findByJobIdOrderByAttemptDesc(job.getId()).stream().findFirst().ifPresent(run -> {
            view.runId(run.getRunId())
                    .mode(run.getMode())
                    .modelAttempts(run.getModelAttempts())
                    .configVersion(run.getConfigVersion())
                    .promptVersion(run.getPromptVersion())
                    .modelVersion(run.getModelVersion());
            snapshotRepository.findByRunId(run.getRunId()).ifPresent(snapshot -> {
                view.snapshotId(snapshot.getSnapshotId()).dataVersion(snapshot.getDataVersion());
            });
        });

        if (job.getCurrentVersionId() != null) {
            versionRepository.findById(job.getCurrentVersionId()).ifPresent(version -> {
                view.versionNo(version.getVersionNo())
                        .validationStatus(version.getValidationStatus())
                        .publishedAt(version.getPublishedAt())
                        .mode(version.getMode());
                if (ReportModels.RUNNING.equals(job.getStatus())) {
                    view.mode(version.getMode());
                }
                if (ReportModels.MODE_BASIC.equals(version.getMode())) {
                    view.degradedReason(errorsOf(version.getValidationDetail()));
                }
            });
        }
        return view.build();
    }

    /** 版本上的校验明细里抄出被拒原因，供前端显示「为什么只有基础版」。 */
    private String errorsOf(String validationJson) {
        if (validationJson == null || validationJson.isBlank()) {
            return null;
        }
        try {
            Map<?, ?> detail = objectMapper.readValue(validationJson, Map.class);
            Object errors = detail.get("errors");
            if (errors instanceof List<?> list && !list.isEmpty()) {
                return list.stream().map(String::valueOf).reduce((a, b) -> a + "；" + b).orElse(null);
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    public ReportRecord recordOf(String reportType, LocalDate bizDate, String scopeKey) {
        return recordRepository.findByReportTypeAndBizDateAndScopeKey(reportType, bizDate, scopeKey)
                .orElseThrow(() -> new BusinessException("尚未发布该日日报：" + reportType + " " + bizDate));
    }

    public List<ReportModels.VersionView> versions(Long recordId) {
        ReportRecord record = recordRepository.findById(recordId).orElse(null);
        List<ReportModels.VersionView> views = new ArrayList<>();
        for (ReportVersion version : versionRepository.findByRecordIdAndStatusOrderByVersionNoDesc(recordId,
                "PUBLISHED")) {
            Map<String, Object> payload = readPayload(version);
            Map<String, Object> report = map(payload.get("report"));
            Map<String, Object> analysis = map(payload.get("analysis"));
            views.add(ReportModels.VersionView.builder()
                    .recordId(recordId)
                    .reportType(record == null ? null : record.getReportType())
                    .scopeSku(scopeSkuOf(record))
                    .bizDate(record == null ? null : record.getBizDate())
                    .versionId(version.getId())
                    .versionNo(version.getVersionNo())
                    .mode(version.getMode())
                    .validationStatus(version.getValidationStatus())
                    .snapshotId(version.getSnapshotId())
                    .runId(version.getRunId())
                    .publishedAt(version.getPublishedAt())
                    .headline(report.get("headline") == null ? null : String.valueOf(report.get("headline")))
                    .metrics(map(report.get("metrics")))
                    .riskCount(analysis.get("risks") instanceof List<?> list ? list.size() : 0)
                    .build());
        }
        return views;
    }

    /** 记录里的业务范围：scopeJson 形如 {@code ...|sku:演示护肤精华A}；全盘返回 null。 */
    private String scopeSkuOf(ReportRecord record) {
        String key = record == null ? null : record.getScopeKey();
        if (key == null) {
            return null;
        }
        int idx = key.indexOf("|sku:");
        return idx >= 0 ? key.substring(idx + 5) : null;
    }

    public ReportModels.VersionDetail versionDetail(Long versionId) {
        ReportVersion version = versionRepository.findById(versionId)
                .orElseThrow(() -> new BusinessException("日报版本不存在：" + versionId));
        Map<String, Object> payload = readPayload(version);
        ReportRun run = version.getRunId() == null ? null
                : runRepository.findByRunId(version.getRunId()).orElse(null);
        ReportRecord record = version.getRecordId() == null ? null
                : recordRepository.findById(version.getRecordId()).orElse(null);
        return ReportModels.VersionDetail.builder()
                .versionId(version.getId())
                .recordId(version.getRecordId())
                .reportType(record == null ? null : record.getReportType())
                .scopeSku(scopeSkuOf(record))
                .versionNo(version.getVersionNo())
                .mode(version.getMode())
                .validationStatus(version.getValidationStatus())
                .validation(readJson(version.getValidationDetail()))
                .snapshotId(version.getSnapshotId())
                .runId(version.getRunId())
                .configVersion(run == null ? null : run.getConfigVersion())
                .promptVersion(run == null ? null : run.getPromptVersion())
                .modelVersion(run == null ? null : run.getModelVersion())
                .modelAttempts(run == null ? null : run.getModelAttempts())
                .dataSnapshotId(run == null ? version.getSnapshotId() : run.getDataSnapshotId())
                .scopeDetail(scopeDetail(version))
                .report(payload)
                .publishedAt(version.getPublishedAt())
                .build();
    }

    /** 从快照 payload 里取范围明细；旧快照没有这一段时返回 null，前端按缺省处理。 */
    private Map<String, Object> scopeDetail(ReportVersion version) {
        if (version.getSnapshotId() == null) {
            return null;
        }
        try {
            ReportSnapshot snapshot = snapshotRepository.findByRunId(version.getRunId())
                    .or(() -> snapshotRepository.findBySnapshotId(version.getSnapshotId()))
                    .orElse(null);
            if (snapshot == null) {
                return null;
            }
            Map<String, Object> payload = objectMapper.readValue(snapshot.getPayload(),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                    });
            Object detail = payload.get("scopeDetail");
            return detail instanceof Map ? (Map<String, Object>) detail : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 历史列表：某类型最近发布的记录。 */
    public List<ReportModels.VersionView> latestVersions(String reportType) {
        List<ReportRecord> records = recordRepository.findByReportTypeOrderByBizDateDescPublishedAtDesc(
                normalizeType(reportType));
        List<ReportModels.VersionView> views = new ArrayList<>();
        for (ReportRecord record : records) {
            if (record.getCurrentVersionId() == null) {
                continue;
            }
            versionRepository.findById(record.getCurrentVersionId()).ifPresent(version -> {
                if (!"PUBLISHED".equals(version.getStatus())) {
                    // 指针指向暂存版本说明发布未提交，页面上不应出现这一版
                    return;
                }
                Map<String, Object> report = map(readPayload(version).get("report"));
                views.add(ReportModels.VersionView.builder()
                        .recordId(record.getId())
                        .reportType(record.getReportType())
                        .scopeSku(scopeSkuOf(record))
                        .bizDate(record.getBizDate())
                        .versionId(version.getId())
                        .versionNo(version.getVersionNo())
                        .mode(version.getMode())
                        .validationStatus(version.getValidationStatus())
                        .snapshotId(version.getSnapshotId())
                        .runId(version.getRunId())
                        .publishedAt(version.getPublishedAt())
                        .headline(report.get("headline") == null ? null : String.valueOf(report.get("headline")))
                        .metrics(map(report.get("metrics")))
                        .build());
            });
        }
        return views;
    }

    // ---------------------------------------------------------------- 执行

    /**
     * 扫描到期任务并逐个执行：
     * 当启用 XXL-JOB 执行器时，WAITING_DATA 状态的自动周报交由 {@link #pollWaitingWeeklyJobs()} 专属巡检，
     * 本地 Worker 只负责 PENDING 普通执行与超时 RUNNING 租约恢复，彻底杜绝双入口并发巡检同一等待周报。
     */
    public int runDue() {
        LocalDateTime now = LocalDateTime.now();
        List<Long> ids = properties.isXxlJobEnabled()
                ? jobRepository.findDueIdsExcludingWeeklyWaiting(now, PageRequest.of(0, 10))
                : jobRepository.findDueIds(now, PageRequest.of(0, 10));
        int ran = 0;
        for (Long id : ids) {
            try {
                if (runOne(id)) {
                    ran++;
                }
            } catch (RuntimeException e) {
                log.warn("report job {} failed unexpectedly: {}", id, e.getMessage());
            }
        }
        return ran;
    }

    /**
     * 专供 XXL-JOB {@code voicemindWeeklyReadinessJob} 驱动 WAITING_DATA 周报的数据就绪复查：
     * 复用既有就绪规则、条件 UPDATE 领取租约与最迟等待截止时间（超限转 FAILED）。
     */
    public int pollWaitingWeeklyJobs() {
        List<Long> waitingIds = jobRepository.findDueWeeklyWaitingIds(LocalDateTime.now(), PageRequest.of(0, 20));
        int processed = 0;
        for (Long id : waitingIds) {
            try {
                runOne(id);
                processed++;
            } catch (RuntimeException e) {
                log.warn("weekly readiness poll job {} failed: {}", id, e.getMessage());
            }
        }
        return processed;
    }

    /**
     * 领取并执行一个任务。返回 false 表示没领到（被别的执行者拿走了）。
     */
    public boolean runOne(Long jobId) {
        String owner = instanceId + "/" + Thread.currentThread().getName();
        LocalDateTime now = LocalDateTime.now();
        // ① 就绪预检放在领取之前：RUNNING 只能代表「真的在跑」。
        // 之前是先 claim→RUNNING 再查就绪，前端会看到一条一直 RUNNING 的任务卡在 IMPORT_BATCH，
        // 分不清是「在跑」还是「在等数据」。
        ReportJob pending = jobRepository.findById(jobId).orElse(null);
        if (pending == null) {
            return false;
        }
        ReportModels.Readiness precheck;
        try {
            precheck = readinessService.check(scopeOf(pending));
        } catch (RuntimeException e) {
            // 数据集还没导入、上游探测直接抛异常：按「未就绪」处理，走等待/超时逻辑，
            // 不能让一次探测异常把任务打成一个没人接的 500。
            precheck = ReportModels.Readiness.waiting("DATA_NOT_READY",
                    e.getMessage() == null ? "就绪检查失败" : e.getMessage());
        }
        if (!precheck.ready()) {
            waitingBeforeClaim(pending, precheck);
            return false;
        }
        // ② 使用数据库条件更新领取任务租约。
        int claimed = jobRepository.claim(jobId, owner, now.plusSeconds(properties.getLeaseSeconds()), now);
        if (claimed == 0) {
            return false;
        }
        ReportJob job = jobRepository.findById(jobId)
                .orElseThrow(() -> new IllegalStateException("领取后任务消失：" + jobId));
        ReportRun run = startRun(job, owner);
        java.util.concurrent.atomic.AtomicBoolean leaseLost = new java.util.concurrent.atomic.AtomicBoolean(false);
        long renewSeconds = Math.max(5L, properties.getLeaseSeconds() / 3L);
        java.util.concurrent.ScheduledFuture<?> hb = leaseHeartbeats.scheduleAtFixedRate(() -> {
            try {
                LocalDateTime t = LocalDateTime.now();
                int updated = jobRepository.renewLease(jobId, owner,
                        t.plusSeconds(properties.getLeaseSeconds()), t);
                if (updated == 0) {
                    leaseLost.set(true);
                }
            } catch (RuntimeException ex) {
                log.warn("report lease heartbeat failed job={}: {}", jobId, ex.getMessage());
            }
        }, renewSeconds, renewSeconds, java.util.concurrent.TimeUnit.SECONDS);
        try {
            pipeline(job, run, owner);
            if (leaseLost.get()) {
                log.warn("report job {} lease lost during execution", jobId);
            }
        } catch (SnapshotLeaseUnavailableException e) {
            log.warn("report job {} lease unconfirmed, pausing for retry (staged version preserved): {}",
                    jobId, e.getMessage());
            pauseWaitingLease(job, run, owner, e.getMessage());
        } catch (ReportPublicationService.StaleExecutionException e) {
            log.warn("report job {} stale execution dropped: {}", jobId, e.getMessage());
            run.setStatus("CANCELLED");
            run.setErrorCode("STALE_EXECUTION");
            run.setErrorMessage(e.getMessage());
            run.setFinishedAt(LocalDateTime.now());
            runRepository.save(run);
        } catch (RuntimeException e) {
            log.warn("report job {} run failed: {}", jobId, e.getMessage());
            fail(job, run, owner, "JOB_ERROR", e.getMessage(), true);
        } finally {
            hb.cancel(false);
        }
        return true;
    }

    /**
     * 领取前的「未就绪」落库：任务停在 WAITING_DATA（或复查耗尽后 FAILED），绝不做成 RUNNING。
     *
     * <p>复查次数/等待时长与领取后的 {@link #waiting} 完全同一套边界，否则
     * 「有限次复查后判失败」这条防线会因为有两条等待路径而漏掉。
     */
    private void waitingBeforeClaim(ReportJob job, ReportModels.Readiness readiness) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime waitStarted = job.getWaitStartedAt() == null ? now : job.getWaitStartedAt();
        long waitedSeconds = java.time.Duration.between(waitStarted, now).getSeconds();
        int checks = job.getWaitChecks() + 1;
        boolean timeout = waitedSeconds > properties.getMaxWaitSeconds();
        job.setWaitStartedAt(waitStarted);
        job.setWaitChecks(checks);
        job.setUpdatedAt(now);
        if (timeout || checks > Math.max(properties.getMaxWaitChecks(), 1)) {
            job.setStatus(ReportModels.FAILED);
            job.setStage("FAILED");
            job.setErrorCode(timeout ? "DATA_TIMEOUT" : "DATA_WAIT_EXHAUSTED");
            job.setErrorMessage(clip(timeout
                    ? "等待上游数据超时：" + readiness.note()
                    : "范围持续未就绪（已复查 " + job.getWaitChecks() + " 次）：" + readiness.note()));
            job.setNextAttemptAt(null);
            jobRepository.save(job);
            log.info("report job {} failed before claim ({} checks): {}", job.getId(), checks, job.getErrorMessage());
            return;
        }
        job.setStatus(ReportModels.WAITING_DATA);
        job.setStage(ReportModels.STAGE_CHECKING);
        job.setErrorCode(readiness.blocking());
        job.setErrorMessage(clip(readiness.note()));
        job.setNextAttemptAt(now.plusSeconds(Math.max(properties.getCheckIntervalSeconds(), 5)));
        jobRepository.save(job);
        log.info("report job {} waiting data before claim (check {}): {}", job.getId(), checks, readiness.note());
    }

    private void pipeline(ReportJob job, ReportRun run, String owner) {
        // 断点恢复优先：上次正文已写但 MySQL 没提交时，直接补发布，不重取数、不重调模型
        if (resumeStaged(job, run, owner)) {
            return;
        }
        ReportModels.ReportScope scope = scopeOf(job);
        ReportModels.Readiness readiness = readinessService.check(scope);
        if (!readiness.ready()) {
            waiting(job, run, owner, readiness);
            return;
        }

        // ① 冻结取数结果、范围凭据和本轮配置。
        run.setStage(ReportModels.STAGE_SNAPSHOT);
        stage(job.getId(), ReportModels.STAGE_SNAPSHOT);
        Map<String, Object> metrics;
        try {
            metrics = metricService.collect(scope, readiness);
        } catch (ReportMetricService.DataChangedException e) {
            log.info("report job {} data changed while collecting: {}", job.getId(), e.getMessage());
            waiting(job, run, owner, ReportModels.Readiness.waiting("DATA_VERSION_MISMATCH",
                    e.getMessage()));
            return;
        }
        String analyticsSnapshotId = nullSafeText(metrics.get("dataSnapshotId"));
        String leaseScopeToken = nullSafeText(metrics.remove("scopeTokenForLease"));
        ReportSnapshot snapshot = snapshotService.createOrGet(job, run.getRunId(), metrics, readiness);
        Map<String, Object> payload = snapshotService.read(snapshot);
        run.setSnapshotId(snapshot.getSnapshotId());
        run.setDataSnapshotId(!analyticsSnapshotId.isBlank() ? analyticsSnapshotId : snapshot.getSnapshotId());
        // 冻结本轮配置：提示词、模型、阈值从这一刻固定，重试与接管都读这一份
        ReportConfig config = configService.freezeFor(run);
        runRepository.save(run);
        // 任务级冻结：同一周期任务只认第一次的 AI 配置，接管者不能再换模型/提示词
        jobRepository.freezeAiConfig(job.getId(), owner, json(config), config.configVersion(),
                LocalDateTime.now());

        // ② 在有限重试预算内生成解读，交给 Java 验收。
        run.setStage(ReportModels.STAGE_ANALYZING);
        stage(job.getId(), ReportModels.STAGE_ANALYZING);
        ReportModels.ReportAnalysis accepted = null;
        ReportModels.ValidationResult acceptedValidation = null;
        ReportModels.ValidationResult lastValidation = null;
        ReportModels.ReportAnalysis lastRejected = null;
        String lastError = null;
        ReportAnalysisAttempt lastAttempt = null;

        int attempts = config.attempts();
        List<String> feedback = List.of();
        List<ReportNarrativeService.Correction> corrections = new ArrayList<>();
        // 口径不可用（UNKNOWN / FAILED）时不出解读：把「查不到」当 0 交给模型，
        // 只会得到一段语气笃定、数字错误的结论。数字不可用就降级成基础版，原因进 validation。
        String metricsUnavailable = payload.get("metricsAvailable") == Boolean.FALSE
                ? nullSafeText(payload.get("metricsUnavailableReason")) : null;
        if (metricsUnavailable != null) {
            lastError = "METRICS_UNAVAILABLE:" + metricsUnavailable;
            log.warn("report job {} metrics unavailable, skip analysis: {}", job.getId(), metricsUnavailable);
        } else {
            for (int i = 1; i <= attempts; i++) {
                run.setModelAttempts(i);
                runRepository.save(run);
                ReportAnalysisAttempt attempt = analyze(payload, run.getRunId(), feedback, config);
                lastAttempt = attempt;
                if (attempt.attempt().analysis() == null) {
                    lastError = attempt.attempt().error();
                    continue;
                }
                // 叙述层纠偏：模型写错的数字改成权威指标值，改了什么记进 payload
                ReportNarrativeService.Facts factsView = narrativeService.factsOf(payload);
                ReportNarrativeService.Corrected corrected = narrativeService.correct(
                        attempt.attempt().analysis(), factsView);
                run.setStage(ReportModels.STAGE_VALIDATING);
                ReportModels.ValidationResult validation = validationService.validate(corrected.analysis(),
                        payload, config);
                lastValidation = validation;
                if (validation.ok()) {
                    accepted = corrected.analysis();
                    acceptedValidation = validation;
                    corrections.addAll(corrected.corrections());
                    break;
                }
                lastError = String.join(",", validation.errors());
                lastRejected = corrected.analysis();
                feedback = validation.errors();
                log.info("report job {} analysis rejected on attempt {}: {}", job.getId(), i, lastError);
            }
        }

        String mode = accepted != null ? ReportModels.MODE_FULL : ReportModels.MODE_BASIC;
        ReportModels.ValidationResult validation = acceptedValidation != null ? acceptedValidation
                : lastValidation != null ? lastValidation
                : ReportModels.ValidationResult.failed(List.of("ANALYSIS_FAILED:" + lastError),
                        Map.of("structure", false));

        // 旧口径只是兜底：口径不是 L6 就不能以「完整版」发布，读者得知道这份数字换了源
        if (payload.get("degraded") == Boolean.TRUE) {
            if (accepted != null) {
                lastRejected = accepted;
                accepted = null;
                acceptedValidation = null;
            }
            mode = ReportModels.MODE_BASIC;
            List<String> errors = new ArrayList<>();
            errors.add("METRIC_SOURCE_DEGRADED:" + nullSafeText(payload.get("degradedReason")));
            errors.addAll(validation.errors());
            Map<String, Object> checks = new LinkedHashMap<>(validation.checks());
            checks.put("metricSource", false);
            validation = ReportModels.ValidationResult.failed(errors, checks);
        }

        Map<String, Object> versionPayload = payloadService.build(payload, accepted, mode);
        versionPayload.put("validation", Map.of("ok", validation.ok(), "errors", validation.errors(),
                "checks", validation.checks()));
        versionPayload.put("narrative", Map.of(
                "headline", nullSafeText(payload.get("headline")),
                "factsSentence", nullSafeText(payload.get("factsSentence")),
                "conclusion", nullSafeText(payload.get("conclusion")),
                "corrected", !corrections.isEmpty(),
                "corrections", corrections.stream().map(ReportNarrativeService.Correction::view).toList()));
        if (accepted == null && lastRejected != null) {
            // 降级后仍留一份被拒绝的草稿：线上「为什么只有基础版」只能从这里看出来
            versionPayload.put("rejectedDraft", Map.of(
                    "summary", nullSafeText(lastRejected.summary()),
                    "trend", nullSafeText(lastRejected.trend()),
                    "risks", lastRejected.risks(),
                    "evidenceIds", lastRejected.evidenceIds(),
                    "suggestions", lastRejected.suggestions()));
        }
        stage(job.getId(), ReportModels.STAGE_PUBLISHING);

        // ③ 复验范围修订：分析可能跑了几分钟，期间数据版本变了这轮就作废，绝不用旧数发新报告
        ReportModels.Readiness recheck = readinessService.check(scope);
        if (!recheck.ready()) {
            waiting(job, run, owner, recheck);
            return;
        }
        /*
         * 复验「快照里冻结的那份凭据」：范围（dataset + sku + from/to）与 revision 都必须和现在一致。
         * 为什么不能只比 revision：revision 是各范围计数拼出来的，换一个范围（别的 SKU / 别的日期）
         * 理论上可能撞出同样的字符串；凭据里带着范围身份，跨范围复用一定会被抓到。
         */
        String frozenScopeKey = credentialOf(payload, "scopeKey");
        String liveScopeKey = recheck.scope() == null ? null : recheck.scope().key();
        if (frozenScopeKey != null && liveScopeKey != null && !frozenScopeKey.equals(liveScopeKey)) {
            log.warn("report job {} scope changed {} -> {}", job.getId(), frozenScopeKey, liveScopeKey);
            waiting(job, run, owner, ReportModels.Readiness.waiting("SCOPE_CHANGED",
                    "发布前复验发现范围变化（" + frozenScopeKey + " → " + liveScopeKey
                            + "），不能用别的范围的凭据发布"));
            return;
        }
        if (readiness.dataVersion() != null && recheck.dataVersion() != null
                && !readiness.dataVersion().equals(recheck.dataVersion())) {
            log.info("report job {} revision changed {} -> {}", job.getId(), readiness.dataVersion(),
                    recheck.dataVersion());
            waiting(job, run, owner, ReportModels.Readiness.waiting("SCOPE_REVISION_CHANGED",
                    "分析期间数据版本由 " + readiness.dataVersion() + " 变为 " + recheck.dataVersion()
                            + "，本轮结果作废，按新版本重查"));
            return;
        }
        String frozenRevision = credentialOf(payload, "revision");
        if (frozenRevision != null && recheck.dataVersion() != null
                && !frozenRevision.equals(recheck.dataVersion())) {
            log.info("report job {} frozen credential revision {} != live {}", job.getId(), frozenRevision,
                    recheck.dataVersion());
            waiting(job, run, owner, ReportModels.Readiness.waiting("SCOPE_REVISION_CHANGED",
                    "快照冻结的就绪凭据 revision=" + frozenRevision + "，当前为 " + recheck.dataVersion()
                            + "，两者不一致，不能发布"));
            return;
        }

        // ④ 发布服务提交正式版本与通知 Outbox，成功后再处理旧版本租约。
        Long previousVersionId = job.getCurrentVersionId();
        ReportAnalysisAttempt info = lastAttempt;
        ReportVersion version = publicationV2.publish(job, owner, run, snapshot, mode, versionPayload,
                validation,
                info == null ? config.configVersion() : info.attempt().configVersion(),
                info == null ? config.promptVersion() : info.attempt().promptVersion(),
                info == null ? config.modelName() : info.attempt().modelVersion(),
                analyticsSnapshotId, leaseScopeToken, analyticsClient);
        if (!analyticsSnapshotId.isBlank() && !leaseScopeToken.isBlank()
                && previousVersionId != null && !previousVersionId.equals(version.getId())) {
            try {
                analyticsClient.releaseLease(leaseScopeToken, analyticsSnapshotId,
                        String.valueOf(previousVersionId));
            } catch (RuntimeException leaseEx) {
                log.warn("previous DataSnapshot lease release warning oldVersion={}: {}",
                        previousVersionId, leaseEx.getMessage());
            }
        }
        notifyPublished(job, version, mode);
        log.info("report job {} done mode={} version={}", job.getId(), mode, version.getId());
    }

    /** 断点恢复：暂存版本可补提交时直接完成，返回 true 表示本轮已结束。 */
    private boolean resumeStaged(ReportJob job, ReportRun run, String owner) {
        String snapId = run.getDataSnapshotId();
        String scopeToken = null;
        if (snapId != null && snapId.startsWith("ds-") && productAuthClient != null) {
            ReportModels.ReportScope scope = scopeOf(job);
            List<String> skus = scope.sku() != null && !scope.sku().isBlank() ? List.of(scope.sku()) : List.of();
            scopeToken = productAuthClient.issueScopeToken("report-worker", scope.datasetKey(), skus, skus.isEmpty())
                    .scopeToken();
        }
        Long previousVersionId = job.getCurrentVersionId();
        Optional<ReportVersion> resumed = publicationV2.resumePrepared(job, owner, run, scopeToken, analyticsClient);
        if (resumed.isEmpty()) {
            return false;
        }
        ReportVersion version = resumed.get();
        if (snapId != null && snapId.startsWith("ds-") && scopeToken != null && analyticsClient != null
                && previousVersionId != null && !previousVersionId.equals(version.getId())) {
            try {
                analyticsClient.releaseLease(scopeToken, snapId, String.valueOf(previousVersionId));
            } catch (RuntimeException ignored) {
            }
        }
        run.setStage(ReportModels.STAGE_PUBLISHING);
        runRepository.save(run);
        notifyPublished(job, version, version.getMode());
        log.info("report job {} resumed staged publication version={} mode={}", job.getId(), version.getId(),
                version.getMode());
        return true;
    }

    private void pauseWaitingLease(ReportJob job, ReportRun run, String owner, String reason) {
        LocalDateTime now = LocalDateTime.now();
        run.setStatus("WAITING");
        run.setStage(ReportModels.STAGE_PUBLISHING);
        run.setErrorCode("SNAPSHOT_LEASE_UNCONFIRMED");
        run.setErrorMessage(clip(reason));
        run.setFinishedAt(now);
        runRepository.save(run);
        jobRepository.finish(job.getId(), owner, ReportModels.WAITING_DATA, ReportModels.STAGE_PUBLISHING,
                "SNAPSHOT_LEASE_UNCONFIRMED", clip(reason),
                now.plusSeconds(Math.max(properties.getRetryDelaySeconds(), 10)),
                job.getWaitStartedAt(), now);
    }

    private void notifyPublished(ReportJob job, ReportVersion version, String mode) {
        String label = ReportModels.WEEKLY.equalsIgnoreCase(job.getReportType()) ? "周报" : "日报";
        String message = ReportModels.MODE_FULL.equals(mode)
                ? label + "已发布：" + job.getBizDate() + "（完整版）"
                : label + "已发布：" + job.getBizDate() + "（基础版：解读未通过校验，仅发布统计数字）";
        notificationService.deliver(notificationService.record(
                "REPORT_PUBLISHED:" + version.getId(), job.getId(), "PUBLISHED", message));
    }

    private String nullSafeText(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private record ReportAnalysisAttempt(ReportAnalysisService.Attempt attempt, RuntimeException error) {
    }

    private ReportAnalysisAttempt analyze(Map<String, Object> payload, String runId, List<String> feedback,
                                          ReportConfig config) {
        try {
            return new ReportAnalysisAttempt(analysisService.analyze(payload, runId, feedback, config), null);
        } catch (RuntimeException e) {
            return new ReportAnalysisAttempt(new ReportAnalysisService.Attempt(null,
                    "ANALYSIS_ERROR:" + e.getMessage(), null, null, ReportAnalysisService.PROMPT_VERSION), e);
        }
    }

    private void waiting(ReportJob job, ReportRun run, String owner, ReportModels.Readiness readiness) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime waitStarted = job.getWaitStartedAt() == null ? now : job.getWaitStartedAt();
        long waitedSeconds = java.time.Duration.between(waitStarted, now).getSeconds();
        if (waitedSeconds > properties.getMaxWaitSeconds()) {
            fail(job, run, owner, "DATA_TIMEOUT",
                    "等待上游数据超时：" + readiness.note(), false);
            return;
        }
        // 有限次复查：数据一直没到就判失败，而不是让任务在 WAITING_DATA 上挂一整天
        int checks = job.getWaitChecks() + 1;
        if (checks > Math.max(properties.getMaxWaitChecks(), 1)) {
            fail(job, run, owner, "DATA_WAIT_EXHAUSTED",
                    "范围持续未就绪（已复查 " + job.getWaitChecks() + " 次）：" + readiness.note(), false);
            return;
        }
        run.setStatus("WAITING");
        run.setStage(ReportModels.STAGE_CHECKING);
        run.setErrorCode(readiness.blocking());
        run.setErrorMessage(readiness.note());
        run.setFinishedAt(now);
        runRepository.save(run);
        jobRepository.bumpWaitCheck(job.getId(), owner, now);
        jobRepository.finish(job.getId(), owner, ReportModels.WAITING_DATA, ReportModels.STAGE_CHECKING,
                readiness.blocking(), clip(readiness.note()),
                now.plusSeconds(Math.max(properties.getCheckIntervalSeconds(), 5)), waitStarted, now);
        log.info("report job {} waiting data (check {}): {}", job.getId(), checks, readiness.note());
    }

    /** 任务表 error_message 是 500 字符，异常串可能更长：截断而不是让写入失败。 */
    private static String clip(String message) {
        if (message == null || message.length() <= 480) {
            return message;
        }
        return message.substring(0, 480) + "…";
    }

    private void fail(ReportJob job, ReportRun run, String owner, String code, String message,
                      boolean retryable) {
        LocalDateTime now = LocalDateTime.now();
        int attempts = job.getAttempts();
        boolean terminal = !retryable || attempts >= Math.max(properties.getMaxAttempts(), 1);
        String status = terminal ? ReportModels.FAILED : ReportModels.PENDING;
        LocalDateTime next = terminal ? null : now.plusSeconds(properties.getRetryDelaySeconds());
        jobRepository.finish(job.getId(), owner, status,
                terminal ? "FAILED" : ReportModels.STAGE_SUBMITTED, code, clip(message), next,
                job.getWaitStartedAt(), now);

        run.setStatus("FAILED");
        run.setStage("FAILED");
        run.setErrorCode(code);
        run.setErrorMessage(message);
        run.setFinishedAt(now);
        runRepository.save(run);

        if (terminal) {
            String type = "DATA_TIMEOUT".equals(code) ? "DATA_TIMEOUT" : "FAILED";
            String label = ReportModels.WEEKLY.equalsIgnoreCase(job.getReportType()) ? "周报" : "日报";
            notificationService.deliver(notificationService.record(
                    "REPORT_" + type + ":" + job.getId() + ":" + attempts, job.getId(), type,
                    label + "生成失败：" + job.getBizDate() + " " + code + " " + message));
        }
        log.warn("report job {} attempt {} failed code={} terminal={}", job.getId(), attempts, code, terminal);
    }

    private ReportRun startRun(ReportJob job, String owner) {
        // 租约过期或因待租约确认暂停的执行：优先接管 RUNNING 或带 PREPARING 暂存版本的最近执行，沿用原版本与冻结配置
        java.util.Optional<ReportRun> resumable = runRepository
                .findFirstByJobIdAndStatusOrderByIdDesc(job.getId(), "RUNNING")
                .or(() -> runRepository.findByJobIdOrderByAttemptDesc(job.getId()).stream()
                        .filter(r -> "WAITING".equals(r.getStatus())
                                && versionRepository.findFirstByRunIdAndStatusOrderByVersionNoDesc(
                                        r.getRunId(), ReportVersionLedger.PREPARING).isPresent())
                        .findFirst());
        if (resumable.isPresent()) {
            ReportRun existing = resumable.get();
            existing.setStatus("RUNNING");
            existing.setLeaseOwner(owner);
            existing.setAttempt(job.getAttempts());
            existing.setFinishedAt(null);
            runRepository.save(existing);
            job.setLastRunId(existing.getRunId());
            jobRepository.updateLastRunId(job.getId(), owner, existing.getRunId(), LocalDateTime.now());
            log.info("report job {} resume run {}", job.getId(), existing.getRunId());
            return existing;
        }
        ReportRun run = new ReportRun();
        run.setJobId(job.getId());
        run.setRunId(UUID.randomUUID().toString());
        run.setAttempt(job.getAttempts());
        run.setLeaseOwner(owner);
        run.setStage(ReportModels.STAGE_CHECKING);
        runRepository.save(run);
        job.setLastRunId(run.getRunId());
        jobRepository.updateLastRunId(job.getId(), owner, run.getRunId(), LocalDateTime.now());
        return run;
    }

    private void stage(Long jobId, String stage) {
        jobRepository.findById(jobId).ifPresent(job -> {
            job.setStage(stage);
            job.setUpdatedAt(LocalDateTime.now());
            jobRepository.save(job);
        });
    }

    private ReportModels.ReportScope scopeOf(ReportJob job) {
        String sku = null;
        String datasetKey = job.getScopeKey();
        if (job.getScopeJson() != null) {
            Map<String, Object> json = readJson(job.getScopeJson());
            Object rawSku = json.get("sku");
            sku = rawSku == null || String.valueOf(rawSku).isBlank() ? null : String.valueOf(rawSku);
            Object rawDataset = json.get("datasetKey");
            if (rawDataset != null) {
                datasetKey = String.valueOf(rawDataset);
            }
        }
        return new ReportModels.ReportScope(job.getReportType(), job.getBizDate(), datasetKey, sku,
                job.getScopeKey());
    }

    private String normalizeType(String reportType) {
        if (reportType == null || reportType.isBlank()) {
            return ReportModels.DAILY;
        }
        String upper = reportType.trim().toUpperCase();
        if (!ReportModels.DAILY.equals(upper) && !ReportModels.WEEKLY.equals(upper)) {
            throw new BusinessException("不支持的日报类型：" + reportType);
        }
        return upper;
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("序列化失败", e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readPayload(ReportVersion version) {
        String body = bodyStore.read(version);
        if (body == null || body.isBlank()) {
            throw new IllegalStateException("日报版本正文不可读：" + version.getId()
                    + "（storage=" + version.getStorage() + "）");
        }
        try {
            return objectMapper.readValue(body, Map.class);
        } catch (Exception e) {
            throw new IllegalStateException("日报版本反序列化失败：" + version.getId(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(raw, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : new LinkedHashMap<>();
    }

    /**
     * 读快照里冻结的凭据字段（{@code credential.scopeKey} / {@code credential.revision}）。
     *
     * <p>没有凭据（非官方路径/旧快照）返回 null，调用方按「无法复验就不拦」处理——
     * 这里只负责把「凭据在哪」这件事收在一处，别让每个校验点自己拆 payload。
     */
    private static String credentialOf(Map<String, Object> payload, String key) {
        Object credential = payload == null ? null : payload.get("credential");
        if (!(credential instanceof Map<?, ?> map)) {
            return null;
        }
        Object value = map.get(key);
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value);
    }
}