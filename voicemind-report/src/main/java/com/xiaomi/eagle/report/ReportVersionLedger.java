package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 发布账本：PREPARING 版本的建立与 PUBLISHED 的提交，各自一个短事务。
 *
 * <p>为什么拆成两段而不是一个大事务：正文写 MongoDB/OSS 是外部 IO，不能包在数据库事务里
 * （事务开着等网络，行锁会拖死整个任务表）。所以顺序是：
 * <ol>
 *   <li>事务 A：分配版本号、写内容摘要、状态 PREPARING（页面不可见）；</li>
 *   <li>事务外：不可变快照 + 正文写入并读回校验；</li>
 *   <li>事务 B：PUBLISHED + 指针切换 + 任务/执行终态 + 种 PDF 任务，一次提交。</li>
 * </ol>
 *
 * <p>任一步失败都不会留下「已发布但没有正文」的中间态；事务 B 失败时 PREPARING 行还在，
 * 恢复时按同一版本补发布，不重新调模型。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportVersionLedger {

    public static final String PREPARING = "PREPARING";
    public static final String PUBLISHED = "PUBLISHED";

    private final ReportRecordRepository recordRepository;
    private final ReportVersionRepository versionRepository;
    private final ReportRunRepository runRepository;
    private final ReportJobRepository jobRepository;
    private final ReportPdfFileService fileService;
    private final ObjectMapper objectMapper;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ReportOutboxService outboxService;

    /**
     * 事务 A：建立（或复用）PREPARING 版本。
     *
     * <p>同一 runId 已有 PREPARING 且摘要一致时直接复用——这就是断点恢复的入口；
     * 摘要不一致说明这次跑出来的内容和上次不同，必须冲突失败，不能覆盖。
     */
    @Transactional
    public ReportVersion prepare(ReportJob job, String owner, ReportRun run, ReportSnapshot snapshot,
                                 String mode, String contentDigest, String snapshotSha256,
                                 ReportModels.ValidationResult validation,
                                 List<Map<String, Object>> steps) {
        ReportJob current = jobRepository.findById(job.getId())
                .orElseThrow(() -> new IllegalStateException("任务不存在：" + job.getId()));
        if (!owner.equals(current.getLeaseOwner())) {
            throw new ReportPublicationService.StaleExecutionException(
                    "租约已被接管，放弃发布 job=" + job.getId());
        }
        Optional<ReportVersion> staged = versionRepository
                .findFirstByRunIdAndStatusOrderByVersionNoDesc(run.getRunId(), PREPARING);
        if (staged.isPresent()) {
            ReportVersion existing = staged.get();
            if (!contentDigest.equals(existing.getContentDigest())) {
                throw new ReportContentConflictException("同一执行已暂存不同内容，拒绝覆盖 run="
                        + run.getRunId() + " version=" + existing.getId());
            }
            existing.setSnapshotSteps(json(steps));
            existing.setSnapshotSha256(snapshotSha256);
            return versionRepository.save(existing);
        }

        ReportRecord record = recordRepository
                .findByReportTypeAndBizDateAndScopeKey(current.getReportType(), current.getBizDate(),
                        current.getScopeKey())
                .orElseGet(() -> {
                    ReportRecord created = new ReportRecord();
                    created.setReportType(current.getReportType());
                    created.setBizDate(current.getBizDate());
                    created.setScopeKey(current.getScopeKey());
                    return recordRepository.save(created);
                });

        for (int attempt = 0; attempt < 2; attempt++) {
            ReportVersion version = new ReportVersion();
            version.setRecordId(record.getId());
            version.setJobId(current.getId());
            version.setRunId(run.getRunId());
            version.setSnapshotId(snapshot.getSnapshotId());
            version.setVersionNo(versionRepository.maxVersionNo(record.getId()) + 1);
            version.setMode(mode);
            version.setStatus(PREPARING);
            version.setContentDigest(contentDigest);
            version.setSnapshotSha256(snapshotSha256);
            version.setSnapshotSteps(json(steps));
            version.setValidationStatus(validation.ok() ? "PASSED" : "DEGRADED");
            version.setValidationDetail(json(validation));
            version.setStorage("PENDING");
            version.setPublishedAt(LocalDateTime.now());
            try {
                ReportVersion saved = versionRepository.saveAndFlush(version);
                log.info("report version staged job={} version={} no={} mode={} digest={}",
                        current.getId(), saved.getId(), saved.getVersionNo(), mode,
                        contentDigest.substring(0, 12));
                return saved;
            } catch (DataIntegrityViolationException e) {
                // 并发发布同一记录的下一页版本号：唯一键挡住，重算一次版本号
                log.info("report version no conflict, retrying job={} attempt={}", current.getId(), attempt);
            }
        }
        throw new IllegalStateException("版本号分配失败（并发冲突重试耗尽）job=" + current.getId());
    }

    /** 事务 B：提交发布。所有校验都在事务内完成，任一不满足则整笔回滚，指针不动。 */
    @Transactional
    public ReportVersion commit(Long versionId, String owner, ReportRun run,
                                String configVersion, String promptVersion, String modelVersion) {
        return commit(versionId, owner, run, configVersion, promptVersion, modelVersion, null);
    }

    /** 事务 B（增强版）：在本地同一事务内复核执行权、版本顺序与预期 DataSnapshot 身份后再正式发布与写 Outbox。 */
    @Transactional
    public ReportVersion commit(Long versionId, String owner, ReportRun run,
                                String configVersion, String promptVersion, String modelVersion,
                                String expectedDataSnapshotId) {
        ReportVersion version = versionRepository.findById(versionId)
                .orElseThrow(() -> new IllegalStateException("版本不存在：" + versionId));
        if (PUBLISHED.equals(version.getStatus())) {
            // 重复提交（重试/补偿）：只允许同一版本，不重复切指针
            log.info("report version {} already published, skip", versionId);
            return version;
        }
        ReportJob job = jobRepository.findById(version.getJobId())
                .orElseThrow(() -> new IllegalStateException("任务不存在：" + version.getJobId()));
        if (!owner.equals(job.getLeaseOwner())) {
            throw new ReportPublicationService.StaleExecutionException(
                    "租约已被接管，拒绝提交发布 job=" + job.getId());
        }
        if (expectedDataSnapshotId != null && !expectedDataSnapshotId.isBlank()
                && run != null && run.getDataSnapshotId() != null
                && !expectedDataSnapshotId.equals(run.getDataSnapshotId())) {
            throw new ReportPublicationService.StaleExecutionException(
                    "快照身份已变更 expected=" + expectedDataSnapshotId + " actual=" + run.getDataSnapshotId());
        }
        ReportRecord record = recordRepository.findById(version.getRecordId())
                .orElseThrow(() -> new IllegalStateException("报告记录不存在：" + version.getRecordId()));

        // 老任务不能回退指针：当前指针的版本号已经 >= 本次，说明有更新的版本先发布了
        if (record.getCurrentVersionId() != null) {
            ReportVersion current = versionRepository.findById(record.getCurrentVersionId()).orElse(null);
            if (current != null && current.getVersionNo() >= version.getVersionNo()
                    && !current.getId().equals(version.getId())) {
                throw new ReportPublicationService.StaleExecutionException("版本顺序已推进，拒绝回退发布指针 record="
                        + record.getId() + " current=v" + current.getVersionNo()
                        + " incoming=v" + version.getVersionNo());
            }
        }

        LocalDateTime now = LocalDateTime.now();
        version.setStatus(PUBLISHED);
        version.setPublishedAt(now);
        version.setSnapshotRef(version.getSnapshotRef() == null
                ? String.valueOf(version.getId()) : version.getSnapshotRef());
        versionRepository.save(version);

        record.setCurrentVersionId(version.getId());
        record.setPublishedAt(now);
        record.setUpdatedAt(now);
        recordRepository.save(record);

        int updated = jobRepository.markPublished(job.getId(), owner, ReportModels.STAGE_DONE,
                version.getId(), now);
        if (updated == 0) {
            throw new ReportPublicationService.StaleExecutionException(
                    "任务已被接管，发布回滚 job=" + job.getId());
        }

        run.setStatus("SUCCEEDED");
        run.setStage(ReportModels.STAGE_DONE);
        run.setMode(version.getMode());
        run.setSnapshotId(version.getSnapshotId());
        run.setConfigVersion(configVersion);
        run.setPromptVersion(promptVersion);
        run.setModelVersion(modelVersion);
        run.setValidationJson(version.getValidationDetail());
        run.setFinishedAt(now);
        runRepository.save(run);

        // 与 PUBLISHED 同事务种下 PDF 任务：发布成功就一定有文件任务（或明确未配置）
        fileService.enqueue(version.getId());

        // 与 PUBLISHED 同事务写 Outbox（供 RabbitMQ 可靠投递站内信）
        if (outboxService != null) {
            String headline = null;
            try {
                Map<?, ?> bodyMap = readJson(version.getPayload());
                Object h = bodyMap.get("headline");
                if (h == null && bodyMap.get("report") instanceof Map<?, ?> rm) {
                    h = rm.get("headline");
                }
                headline = h == null ? null : String.valueOf(h);
            } catch (Exception ignored) {
                headline = null;
            }
            outboxService.enqueuePublished(record, version, headline, run == null ? null : run.getRunId());
        }

        log.info("report published v2 job={} version={} no={} mode={} record={}", job.getId(),
                version.getId(), version.getVersionNo(), version.getMode(), record.getId());
        return version;
    }

    /** 正文写入失败时清理暂存行：不留「有版本没正文」的孤儿（页面本来也读不到，但会污染统计）。 */
    @Transactional
    public void abort(Long versionId, String reason) {
        versionRepository.findById(versionId).ifPresent(version -> {
            if (PREPARING.equals(version.getStatus())) {
                versionRepository.delete(version);
                log.warn("report version {} aborted: {}", versionId, reason);
            }
        });
    }

    @Transactional(readOnly = true)
    public Optional<ReportVersion> findPreparing(String runId) {
        return versionRepository.findFirstByRunIdAndStatusOrderByVersionNoDesc(runId, PREPARING);
    }

    @Transactional(readOnly = true)
    public Optional<ReportVersion> find(Long versionId) {
        return versionRepository.findById(versionId);
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("序列化失败", e);
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> readJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(raw, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }
}
