package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotView;
import com.xiaomi.eagle.contract.api.ProductContractDtos.ScopeTokenResponse;
import com.xiaomi.eagle.contract.api.ReportContractDtos;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 按需日报/专项报告落库服务（供 AI ActionAgent 调用）：
 * <ul>
 *   <li>严格幂等：{@code idempotencyKey} 映射固定 {@code runId}，同键同摘要返回原版本，同键异摘要 409 冲突；</li>
 *   <li>当引用 Analytics {@code ds-*} 快照时：先以 {@code PREPARING} 分配稳定 {@code versionId}（对外不可见），
 *       事务外向 Analytics 确认保留租约后，再单事务提交 {@code PUBLISHED} + 指针 + PDF + Outbox。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportOnDemandService {

    private final ReportRecordRepository recordRepository;
    private final ReportJobRepository jobRepository;
    private final ReportRunRepository runRepository;
    private final ReportSnapshotRepository snapshotRepository;
    private final ReportVersionRepository versionRepository;
    private final ReportPdfFileService pdfFileService;
    private final ReportOutboxService outboxService;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private AnalyticsRemoteClient analyticsClient;
    @Autowired(required = false)
    private ProductAuthRemoteClient productAuthClient;
    @Autowired(required = false)
    private ReportProperties reportProperties;
    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    public Optional<ReportContractDtos.OnDemandReportResponse> findByIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        String runId = runIdFor(idempotencyKey);
        return versionRepository.findFirstByRunIdAndStatusOrderByVersionNoDesc(runId, ReportVersionLedger.PUBLISHED)
                .map(ver -> toResponse(ver, null, false));
    }

    public ReportContractDtos.OnDemandReportResponse save(ReportContractDtos.OnDemandReportRequest req) {
        if (req == null || req.idempotencyKey() == null || req.idempotencyKey().isBlank()) {
            throw new BusinessException(400, "缺少按需报告幂等键 idempotencyKey");
        }
        if (req.scopeKey() == null || req.scopeKey().isBlank()) {
            throw new BusinessException(400, "缺少按需报告范围 scopeKey");
        }
        String runId = runIdFor(req.idempotencyKey());
        Map<String, Object> payload = buildVersionPayload(req);
        String bodyJson = json(payload);
        String digest = ReportDigest.sha256(bodyJson);

        // 1) 已正式发布：直接幂等返回或报内容冲突
        Optional<ReportVersion> publishedOpt = versionRepository
                .findFirstByRunIdAndStatusOrderByVersionNoDesc(runId, ReportVersionLedger.PUBLISHED);
        if (publishedOpt.isPresent()) {
            ReportVersion ver = publishedOpt.get();
            if (!digest.equals(ver.getContentDigest())) {
                throw new BusinessException(409, "ON_DEMAND_REPORT_CONFLICT: 同一幂等键对应报告内容不一致");
            }
            return toResponse(ver, req, false);
        }

        // 2) 新正式报告前置硬约束：强要求引用且可核验 Analytics DataSnapshot（ds-*）
        boolean snapshotRequired = req.requireAnalyticsSnapshot() == null
                || Boolean.TRUE.equals(req.requireAnalyticsSnapshot());
        String snapId = req.dataSnapshotId();
        String leaseScopeToken = null;
        if (snapshotRequired) {
            if (snapId == null || !snapId.startsWith("ds-")) {
                throw new BusinessException(400, "SNAPSHOT_REQUIRED: 新正式报告必须引用可追溯 Analytics DataSnapshot");
            }
            if (req.dataSnapshotDigest() == null || req.dataSnapshotDigest().isBlank()) {
                throw new BusinessException(400, "SNAPSHOT_DIGEST_REQUIRED: 缺少 Analytics DataSnapshot 内容摘要");
            }
            if (analyticsClient == null || productAuthClient == null) {
                throw new SnapshotLeaseUnavailableException(snapId, "precheck",
                        "缺少 AnalyticsRemoteClient 或 ProductAuthRemoteClient，无法校验与保留数据快照");
            }
            List<String> skus = req.sku() == null || req.sku().isBlank() ? List.of() : List.of(req.sku().trim());
            List<String> platforms = req.platforms() == null ? List.of() : req.platforms();
            String datasetKey = req.datasetKey() != null && !req.datasetKey().isBlank()
                    ? req.datasetKey() : req.scopeKey();
            ScopeTokenResponse tokenResp = productAuthClient.issueScopeToken(
                    "report-worker", datasetKey, skus, skus.isEmpty(), platforms);
            if (tokenResp == null || tokenResp.scopeToken() == null || tokenResp.scopeToken().isBlank()) {
                throw new SnapshotLeaseUnavailableException(snapId, "precheck",
                        "获取按需报告 ScopeRefToken 失败，拒绝发布");
            }
            leaseScopeToken = tokenResp.scopeToken();
            verifyRemoteAnalyticsSnapshot(leaseScopeToken, snapId, req, datasetKey, skus, platforms);
        }

        // 3) 事务 A：分配稳定 versionId（status = PREPARING，页面与站内信不可见）
        StagedOnDemand staged = inTx(() -> prepareOrReuseStaged(req, runId, bodyJson, digest));

        // 4) 若引用 Analytics DataSnapshot (ds-*)，发布前在事务外确认保留租约
        boolean needsAnalyticsLease = snapshotRequired && snapId != null && snapId.startsWith("ds-");
        if (needsAnalyticsLease) {
            long retentionDays = reportProperties == null ? 30L : reportProperties.getSnapshotRetentionDays();
            long safetyDays = reportProperties == null ? 7L : reportProperties.getSnapshotSafetyMarginDays();
            analyticsClient.acquireLeaseConfirmed(leaseScopeToken, snapId,
                    String.valueOf(staged.versionId()), retentionDays, safetyDays);
        }

        // 5) 事务 B：正式提交 PUBLISHED + 指针 + PDF + Outbox
        try {
            return inTx(() -> commitStaged(staged, req, digest));
        } catch (RuntimeException ex) {
            if (needsAnalyticsLease && leaseScopeToken != null) {
                ReportVersion latest = versionRepository.findById(staged.versionId()).orElse(null);
                if (latest == null || !ReportVersionLedger.PUBLISHED.equals(latest.getStatus())) {
                    try {
                        analyticsClient.releaseLease(leaseScopeToken, snapId, String.valueOf(staged.versionId()));
                    } catch (RuntimeException releaseEx) {
                        log.warn("按需报告提交回滚释放租约失败 version={} snap={}: {}",
                                staged.versionId(), snapId, releaseEx.getMessage());
                    }
                }
            }
            throw ex;
        }
    }

    private record StagedOnDemand(Long versionId, Long recordId, Long jobId, String runId,
                                  String reportType, LocalDate bizDate, String scopeKey) {
    }

    protected StagedOnDemand prepareOrReuseStaged(ReportContractDtos.OnDemandReportRequest req,
                                                  String runId, String bodyJson, String digest) {
        String reportType = req.reportType() == null || req.reportType().isBlank()
                ? ReportModels.DAILY : req.reportType().trim().toUpperCase();
        LocalDate bizDate = req.bizDate() == null ? LocalDate.now(ReportJobService.ZONE) : req.bizDate();
        String scopeKey = req.scopeKey().trim();

        Optional<ReportVersion> stagedOpt = versionRepository
                .findFirstByRunIdAndStatusOrderByVersionNoDesc(runId, ReportVersionLedger.PREPARING);
        if (stagedOpt.isPresent()) {
            ReportVersion existing = stagedOpt.get();
            if (!digest.equals(existing.getContentDigest())) {
                throw new BusinessException(409, "ON_DEMAND_REPORT_CONFLICT: 暂存版本与本次按需报告内容不一致");
            }
            ReportRecord rec = recordRepository.findById(existing.getRecordId())
                    .orElseThrow(() -> new IllegalStateException("报告记录不存在: " + existing.getRecordId()));
            return new StagedOnDemand(existing.getId(), rec.getId(), existing.getJobId(), runId,
                    rec.getReportType(), rec.getBizDate(), rec.getScopeKey());
        }

        ReportRecord record = recordRepository.findByReportTypeAndBizDateAndScopeKey(reportType, bizDate, scopeKey)
                .orElseGet(() -> {
                    ReportRecord created = new ReportRecord();
                    created.setReportType(reportType);
                    created.setBizDate(bizDate);
                    created.setScopeKey(scopeKey);
                    try {
                        return recordRepository.saveAndFlush(created);
                    } catch (DataIntegrityViolationException race) {
                        return recordRepository.findByReportTypeAndBizDateAndScopeKey(reportType, bizDate, scopeKey)
                                .orElseThrow(() -> race);
                    }
                });

        String jobScopeKey = scopeKey + "|ondemand:" + runId.substring(9, 21);
        ReportJob job = jobRepository.findByReportTypeAndBizDateAndScopeKey(reportType, bizDate, jobScopeKey)
                .orElseGet(() -> {
                    ReportJob created = new ReportJob();
                    created.setReportType(reportType);
                    created.setBizDate(bizDate);
                    created.setScopeKey(jobScopeKey);
                    created.setPeriodKey(ReportModels.periodKey(reportType, bizDate));
                    created.setScopeJson(json(Map.of("sku", req.sku() == null ? "" : req.sku(),
                            "datasetKey", req.datasetKey() == null ? "" : req.datasetKey(),
                            "onDemand", true)));
                    created.setStatus(ReportModels.RUNNING);
                    created.setStage(ReportModels.STAGE_PUBLISHING);
                    created.setLastRunId(runId);
                    created.setAttempts(1);
                    created.setNextAttemptAt(null);
                    return jobRepository.save(created);
                });

        String snapshotId = req.dataSnapshotId() != null && !req.dataSnapshotId().isBlank()
                ? req.dataSnapshotId() : ("ods-" + UUID.randomUUID().toString().substring(0, 12));
        ReportSnapshot snap = snapshotRepository.findByRunId(runId).orElseGet(() -> {
            ReportSnapshot s = new ReportSnapshot();
            s.setSnapshotId(snapshotId);
            s.setJobId(job.getId());
            s.setRunId(runId);
            s.setBizDate(bizDate);
            s.setScopeKey(scopeKey);
            s.setMetricVersion("l6-metric-contract-v1");
            s.setPayload(json(Map.of("metrics", req.metrics() == null ? Map.of() : req.metrics())));
            s.setCreatedAt(LocalDateTime.now());
            return snapshotRepository.save(s);
        });
        snap.setJobId(job.getId());
        snapshotRepository.save(snap);

        runRepository.findByRunId(runId).orElseGet(() -> {
            ReportRun run = new ReportRun();
            run.setRunId(runId);
            run.setJobId(job.getId());
            run.setAttempt(1);
            run.setStatus("RUNNING");
            run.setStage(ReportModels.STAGE_PUBLISHING);
            run.setMode(ReportModels.MODE_FULL);
            run.setSnapshotId(snap.getSnapshotId());
            run.setDataSnapshotId(snap.getSnapshotId());
            run.setPromptVersion("harness-report-skill-v1");
            run.setModelVersion("agentscope-v2.1");
            return runRepository.save(run);
        });

        ReportVersion version = new ReportVersion();
        version.setRecordId(record.getId());
        version.setJobId(job.getId());
        version.setRunId(runId);
        version.setSnapshotId(snap.getSnapshotId());
        version.setVersionNo(versionRepository.maxVersionNo(record.getId()) + 1);
        version.setMode(ReportModels.MODE_FULL);
        version.setStatus(ReportVersionLedger.PREPARING);
        version.setContentDigest(digest);
        version.setSnapshotSha256(req.dataSnapshotDigest() == null
                ? ReportDigest.sha256(snap.getPayload()) : req.dataSnapshotDigest());
        version.setSnapshotRef(snap.getSnapshotId());
        version.setSnapshotSteps(json(List.of(
                Map.of("step", "ON_DEMAND_G2_VERIFIED"),
                Map.of("step", "REPORT_SKILL_COMPOSED"),
                Map.of("step", "G4_ACCEPTED"))));
        version.setPayload(bodyJson);
        version.setStorage("RDB");
        version.setValidationStatus("PASSED");
        version.setValidationDetail(json(Map.of("ok", true,
                "checks", req.verificationChecks() == null ? List.of() : req.verificationChecks())));
        version.setPublishedAt(LocalDateTime.now());
        version = versionRepository.saveAndFlush(version);

        return new StagedOnDemand(version.getId(), record.getId(), job.getId(), runId,
                reportType, bizDate, scopeKey);
    }

    protected ReportContractDtos.OnDemandReportResponse commitStaged(
            StagedOnDemand staged, ReportContractDtos.OnDemandReportRequest req, String digest) {
        ReportVersion version = versionRepository.findById(staged.versionId())
                .orElseThrow(() -> new IllegalStateException("暂存版本不存在: " + staged.versionId()));
        if (ReportVersionLedger.PUBLISHED.equals(version.getStatus())) {
            if (!digest.equals(version.getContentDigest())) {
                throw new BusinessException(409, "ON_DEMAND_REPORT_CONFLICT: 同一幂等键对应报告内容不一致");
            }
            return toResponse(version, req, false);
        }
        ReportRecord record = recordRepository.findById(staged.recordId())
                .orElseThrow(() -> new IllegalStateException("报告记录不存在: " + staged.recordId()));
        ReportJob job = jobRepository.findById(staged.jobId())
                .orElseThrow(() -> new IllegalStateException("报告任务不存在: " + staged.jobId()));

        LocalDateTime now = LocalDateTime.now();
        version.setStatus(ReportVersionLedger.PUBLISHED);
        version.setPublishedAt(now);
        version = versionRepository.saveAndFlush(version);

        record.setCurrentVersionId(version.getId());
        record.setPublishedAt(now);
        record.setUpdatedAt(now);
        recordRepository.save(record);

        job.setStatus(ReportModels.PUBLISHED);
        job.setStage(ReportModels.STAGE_DONE);
        job.setCurrentVersionId(version.getId());
        job.setUpdatedAt(now);
        jobRepository.save(job);

        runRepository.findByRunId(staged.runId()).ifPresent(run -> {
            run.setStatus("SUCCEEDED");
            run.setStage(ReportModels.STAGE_DONE);
            run.setFinishedAt(now);
            runRepository.save(run);
        });

        pdfFileService.enqueue(version.getId());
        outboxService.enqueuePublished(record, version, req.headline(), req.requestId());

        log.info("on-demand report published record={} version={} no={} runId={}",
                record.getId(), version.getId(), version.getVersionNo(), staged.runId());

        return new ReportContractDtos.OnDemandReportResponse(
                record.getId(),
                version.getId(),
                version.getVersionNo(),
                staged.reportType(),
                staged.bizDate(),
                staged.scopeKey(),
                version.getMode(),
                digest,
                true
        );
    }

    private ReportContractDtos.OnDemandReportResponse toResponse(
            ReportVersion ver, ReportContractDtos.OnDemandReportRequest req, boolean created) {
        ReportRecord rec = recordRepository.findById(ver.getRecordId()).orElse(null);
        return new ReportContractDtos.OnDemandReportResponse(
                ver.getRecordId(),
                ver.getId(),
                ver.getVersionNo(),
                rec == null ? "DAILY" : rec.getReportType(),
                rec != null ? rec.getBizDate() : (req == null ? null : req.bizDate()),
                rec != null ? rec.getScopeKey() : (req == null ? null : req.scopeKey()),
                ver.getMode(),
                ver.getContentDigest(),
                created
        );
    }

    private <T> T inTx(java.util.function.Supplier<T> work) {
        if (transactionManager == null) {
            return work.get();
        }
        TransactionTemplate tpl = new TransactionTemplate(transactionManager);
        return tpl.execute(status -> work.get());
    }

    private static String runIdFor(String idempotencyKey) {
        return "ondemand:" + ReportDigest.sha256(idempotencyKey.trim()).substring(0, 48);
    }

    private Map<String, Object> buildVersionPayload(ReportContractDtos.OnDemandReportRequest req) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("mode", ReportModels.MODE_FULL);
        root.put("onDemand", true);
        root.put("sessionId", req.sessionId());
        root.put("requestId", req.requestId());
        if (req.analysisSnapshotId() != null) {
            root.put("analysisSnapshotId", req.analysisSnapshotId());
        }
        if (req.dataSnapshotId() != null) {
            root.put("dataSnapshotId", req.dataSnapshotId());
        }
        if (req.dataSnapshotDigest() != null) {
            root.put("dataSnapshotDigest", req.dataSnapshotDigest());
        }
        if (req.dataVersion() != null) {
            root.put("dataVersion", req.dataVersion());
        }
        if (req.resultVersion() != null) {
            root.put("resultVersion", req.resultVersion());
        }
        if (req.metricContractVersion() != null) {
            root.put("metricContractVersion", req.metricContractVersion());
        }
        root.put("headline", req.headline());
        root.put("factsSentence", req.factsSentence());
        root.put("conclusion", req.conclusion());
        root.put("metrics", req.metrics() == null ? Map.of() : req.metrics());
        root.put("trend", req.trend() == null ? List.of() : req.trend());
        root.put("analysis", Map.of(
                "summary", req.conclusion() == null ? "" : req.conclusion(),
                "risks", req.coreIssues() == null ? List.of() : req.coreIssues(),
                "suggestions", req.suggestions() == null ? List.of() : req.suggestions()));
        root.put("evidence", req.evidence() == null ? List.of() : req.evidence());
        root.put("report", Map.of(
                "headline", req.headline() == null ? "" : req.headline(),
                "metrics", req.metrics() == null ? Map.of() : req.metrics(),
                "trend", req.trend() == null ? List.of() : req.trend(),
                "coreIssues", req.coreIssues() == null ? List.of() : req.coreIssues(),
                "suggestions", req.suggestions() == null ? List.of() : req.suggestions()));
        return root;
    }

    private void verifyRemoteAnalyticsSnapshot(String scopeToken,
                                               String snapId,
                                               ReportContractDtos.OnDemandReportRequest req,
                                               String datasetKey,
                                               List<String> skus,
                                               List<String> platforms) {
        DataSnapshotView verified;
        try {
            verified = analyticsClient.getSnapshot(scopeToken, snapId);
        } catch (RuntimeException ex) {
            throw new SnapshotLeaseUnavailableException(snapId, "precheck",
                    "读取并核验 Analytics DataSnapshot 失败: " + ex.getMessage(), ex);
        }
        if (verified == null || !snapId.equals(verified.snapshotId())) {
            throw new BusinessException(409, "SNAPSHOT_NOT_FOUND_OR_MISMATCH: Analytics 返回无效数据快照");
        }
        if (!Objects.equals(verified.datasetKey(), datasetKey)) {
            throw new BusinessException(409, "SNAPSHOT_SCOPE_MISMATCH: 快照数据集与报告范围不一致");
        }
        if (!skus.isEmpty() && !Objects.equals(normalizeStrings(verified.skus()), normalizeStrings(skus))) {
            throw new BusinessException(409, "SNAPSHOT_SCOPE_MISMATCH: 快照商品范围与报告请求不一致");
        }
        if (!platforms.isEmpty() && !Objects.equals(normalizeStrings(verified.platforms()), normalizeStrings(platforms))) {
            throw new BusinessException(409, "SNAPSHOT_SCOPE_MISMATCH: 快照平台筛选与报告请求不一致");
        }
        if (req.fromDate() != null && !Objects.equals(verified.fromInclusive(), req.fromDate())) {
            throw new BusinessException(409, "SNAPSHOT_WINDOW_MISMATCH: 快照起始日期与报告不一致");
        }
        if (req.toDate() != null && !Objects.equals(verified.toExclusive(), req.toDate().plusDays(1))) {
            throw new BusinessException(409, "SNAPSHOT_WINDOW_MISMATCH: 快照结束日期与报告不一致");
        }
        if (req.dataVersion() != null && !req.dataVersion().isBlank()
                && !Objects.equals(verified.dataVersion(), req.dataVersion())) {
            throw new BusinessException(409, "SNAPSHOT_DATA_VERSION_MISMATCH: 快照数据版本与报告请求不一致");
        }
        if (req.metricContractVersion() != null && !req.metricContractVersion().isBlank()
                && !Objects.equals(verified.metricContractVersion(), req.metricContractVersion())) {
            throw new BusinessException(409, "SNAPSHOT_METRIC_VERSION_MISMATCH: 快照指标口径版本不一致");
        }
        if (!Objects.equals(verified.contentDigest(), req.dataSnapshotDigest())) {
            throw new BusinessException(409, "SNAPSHOT_DIGEST_MISMATCH: 快照内容摘要与报告载荷不一致");
        }
    }

    private static List<String> normalizeStrings(List<String> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        List<String> clean = items.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(String::trim)
                .distinct()
                .sorted()
                .toList();
        return clean;
    }

    private String json(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("序列化失败", e);
        }
    }
}
