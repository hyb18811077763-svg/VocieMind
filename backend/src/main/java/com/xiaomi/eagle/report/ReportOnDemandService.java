package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.contract.api.ReportContractDtos;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 按需日报/专项报告落库服务（供 AI ActionAgent 调用）：
 * <ul>
 *   <li>严格幂等：{@code idempotencyKey} 映射固定 {@code runId}，同键同摘要返回原版本，同键异摘要 409 冲突；</li>
 *   <li>同事务写 {@code ReportRecord + ReportJob + ReportSnapshot + ReportVersion(PUBLISHED) + ReportFile + ReportOutbox}。</li>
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

    /** 按幂等键回查已发布版本：供 AI 超时后对账，避免重复生成同一份按需报告。 */
    public Optional<ReportContractDtos.OnDemandReportResponse> findByIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        String runId = runIdFor(idempotencyKey);
        return versionRepository.findFirstByRunIdAndStatusOrderByVersionNoDesc(runId, ReportVersionLedger.PUBLISHED)
                .map(ver -> {
                    ReportRecord rec = recordRepository.findById(ver.getRecordId()).orElse(null);
                    return new ReportContractDtos.OnDemandReportResponse(
                            ver.getRecordId(),
                            ver.getId(),
                            ver.getVersionNo(),
                            rec == null ? "DAILY" : rec.getReportType(),
                            rec == null ? null : rec.getBizDate(),
                            rec == null ? null : rec.getScopeKey(),
                            ver.getMode(),
                            ver.getContentDigest(),
                            false);
                });
    }

    private static String runIdFor(String idempotencyKey) {
        return "ondemand:" + ReportDigest.sha256(idempotencyKey.trim()).substring(0, 48);
    }

    @Transactional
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

        Optional<ReportVersion> existing = versionRepository.findFirstByRunIdOrderByVersionNoDesc(runId);
        if (existing.isPresent()) {
            ReportVersion ver = existing.get();
            if (!digest.equals(ver.getContentDigest())) {
                throw new BusinessException(409, "ON_DEMAND_REPORT_CONFLICT: 同一幂等键对应报告内容不一致");
            }
            ReportRecord rec = recordRepository.findById(ver.getRecordId()).orElse(null);
            return new ReportContractDtos.OnDemandReportResponse(
                    ver.getRecordId(),
                    ver.getId(),
                    ver.getVersionNo(),
                    rec == null ? "DAILY" : rec.getReportType(),
                    rec == null ? req.bizDate() : rec.getBizDate(),
                    rec == null ? req.scopeKey() : rec.getScopeKey(),
                    ver.getMode(),
                    ver.getContentDigest(),
                    false
            );
        }

        String reportType = req.reportType() == null || req.reportType().isBlank()
                ? ReportModels.DAILY : req.reportType().trim().toUpperCase();
        LocalDate bizDate = req.bizDate() == null ? LocalDate.now(ReportJobService.ZONE) : req.bizDate();
        String scopeKey = req.scopeKey().trim();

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
        ReportJob job = new ReportJob();
        job.setReportType(reportType);
        job.setBizDate(bizDate);
        job.setScopeKey(jobScopeKey);
        job.setPeriodKey(ReportModels.periodKey(reportType, bizDate));
        job.setScopeJson(json(Map.of("sku", req.sku() == null ? "" : req.sku(),
                "datasetKey", req.datasetKey() == null ? "" : req.datasetKey(),
                "onDemand", true)));
        job.setStatus(ReportModels.PUBLISHED);
        job.setStage(ReportModels.STAGE_DONE);
        job.setLastRunId(runId);
        job.setAttempts(1);
        job.setNextAttemptAt(null);
        job = jobRepository.save(job);

        String snapshotId = req.dataSnapshotId() != null && !req.dataSnapshotId().isBlank()
                ? req.dataSnapshotId() : ("ods-" + UUID.randomUUID().toString().substring(0, 12));
        ReportSnapshot snap = snapshotRepository.findByRunId(runId).orElseGet(() -> {
            ReportSnapshot s = new ReportSnapshot();
            s.setSnapshotId(snapshotId);
            s.setJobId(0L);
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

        ReportRun run = new ReportRun();
        run.setRunId(runId);
        run.setJobId(job.getId());
        run.setAttempt(1);
        run.setStatus("SUCCEEDED");
        run.setStage(ReportModels.STAGE_DONE);
        run.setMode(ReportModels.MODE_FULL);
        run.setSnapshotId(snap.getSnapshotId());
        run.setDataSnapshotId(snap.getSnapshotId());
        run.setPromptVersion("harness-report-skill-v1");
        run.setModelVersion("agentscope-v2.1");
        run.setFinishedAt(LocalDateTime.now());
        runRepository.save(run);

        ReportVersion version = new ReportVersion();
        version.setRecordId(record.getId());
        version.setJobId(job.getId());
        version.setRunId(runId);
        version.setSnapshotId(snap.getSnapshotId());
        version.setVersionNo(versionRepository.maxVersionNo(record.getId()) + 1);
        version.setMode(ReportModels.MODE_FULL);
        version.setStatus(ReportVersionLedger.PUBLISHED);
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

        LocalDateTime now = LocalDateTime.now();
        record.setCurrentVersionId(version.getId());
        record.setPublishedAt(now);
        record.setUpdatedAt(now);
        recordRepository.save(record);

        job.setCurrentVersionId(version.getId());
        jobRepository.save(job);

        pdfFileService.enqueue(version.getId());
        outboxService.enqueuePublished(record, version, req.headline(), req.requestId());

        log.info("on-demand report published record={} version={} no={} runId={}",
                record.getId(), version.getId(), version.getVersionNo(), runId);

        return new ReportContractDtos.OnDemandReportResponse(
                record.getId(),
                version.getId(),
                version.getVersionNo(),
                reportType,
                bizDate,
                scopeKey,
                version.getMode(),
                digest,
                true
        );
    }

    private Map<String, Object> buildVersionPayload(ReportContractDtos.OnDemandReportRequest req) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("mode", ReportModels.MODE_FULL);
        root.put("onDemand", true);
        root.put("sessionId", req.sessionId());
        root.put("requestId", req.requestId());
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

    private String json(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("序列化失败", e);
        }
    }
}
