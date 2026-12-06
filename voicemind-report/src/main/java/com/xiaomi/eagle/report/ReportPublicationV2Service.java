package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 报告发布 V2：两阶段发布 + 不可变快照 + 断点恢复。
 *
 * <p>分级规则（不满足就不发布，绝不用不完整数据凑一份报告）：
 * <ul>
 *   <li>没有可信快照 → 等数据（有限次）或 FAILED；</li>
 *   <li>有快照、AI 解读未通过校验 → BASIC（只发统计数字）；</li>
 *   <li>全部校验通过 → FULL。</li>
 * </ul>
 *
 * <p>断点恢复的关键：正文写入成功后，MySQL 事务 B 可能没提交。此时版本行仍是 PREPARING、
 * 正文已在存储里。恢复时按摘要核验后<strong>沿用原版本</strong>补提交，
 * 既不重调模型，也不会因为重跑一遍而写出第二份内容。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportPublicationV2Service {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ReportVersionLedger ledger;
    private final ReportBodyStore bodyStore;
    private final ReportSnapshotDocStore snapshotDocStore;
    private final ReportVersionRepository versionRepository;
    private final ObjectMapper objectMapper;
    /** 文件任务只登记，不渲染：发布成功必须留下 PDF 义务，否则报告有了、文件永远没有。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ReportPdfFileService pdfFileService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ReportProperties reportProperties;

    /**
     * 完整发布（无远端 Analytics 快照场景兼容入口）。
     */
    public ReportVersion publish(ReportJob job, String owner, ReportRun run, ReportSnapshot snapshot,
                                 String mode, Map<String, Object> payload,
                                 ReportModels.ValidationResult validation,
                                 String configVersion, String promptVersion, String modelVersion) {
        return publish(job, owner, run, snapshot, mode, payload, validation,
                configVersion, promptVersion, modelVersion, null, null, null);
    }

    /**
     * 完整发布（严格顺序）：
     * 暂存 PREPARING（得稳定 versionId）→ 事务外确认 Analytics 快照保留租约（含安全余量）
     * → Ledger 单本地事务提交 PUBLISHED + 指针 + Outbox → 注册 PDF 任务。
     *
     * @throws SnapshotLeaseUnavailableException 租约未获确认；此时不提交也不销毁暂存行，保留任务关联待重试
     */
    public ReportVersion publish(ReportJob job, String owner, ReportRun run, ReportSnapshot snapshot,
                                 String mode, Map<String, Object> payload,
                                 ReportModels.ValidationResult validation,
                                 String configVersion, String promptVersion, String modelVersion,
                                 String analyticsSnapshotId, String leaseScopeToken,
                                 AnalyticsRemoteClient analyticsClient) {
        ReportVersion staged = stage(job, owner, run, snapshot, mode, payload, validation);
        boolean hasAnalyticsSnap = analyticsSnapshotId != null && !analyticsSnapshotId.isBlank()
                && analyticsSnapshotId.startsWith("ds-") && analyticsClient != null;
        if (hasAnalyticsSnap) {
            if (leaseScopeToken == null || leaseScopeToken.isBlank()) {
                throw new SnapshotLeaseUnavailableException(analyticsSnapshotId, String.valueOf(staged.getId()),
                        "缺少签发给 Analytics 的 ScopeRefToken，无法在发布前确认快照保留租约");
            }
            long retentionDays = reportProperties == null ? 30L : reportProperties.getSnapshotRetentionDays();
            long safetyDays = reportProperties == null ? 7L : reportProperties.getSnapshotSafetyMarginDays();
            analyticsClient.acquireLeaseConfirmed(leaseScopeToken, analyticsSnapshotId,
                    String.valueOf(staged.getId()), retentionDays, safetyDays);
        }

        ReportVersion published;
        try {
            published = ledger.commit(staged.getId(), owner, run,
                    configVersion, promptVersion, modelVersion, analyticsSnapshotId);
        } catch (RuntimeException commitEx) {
            if (hasAnalyticsSnap && leaseScopeToken != null && !leaseScopeToken.isBlank()) {
                ReportVersion latest = ledger.find(staged.getId()).orElse(null);
                if (latest == null || !ReportVersionLedger.PUBLISHED.equals(latest.getStatus())) {
                    // 仅当确认版本终止且不会继续发布（执行权已丢失或冲突）时才释放本次申请的租约
                    if (commitEx instanceof ReportPublicationService.StaleExecutionException
                            || commitEx instanceof ReportContentConflictException) {
                        try {
                            analyticsClient.releaseLease(leaseScopeToken, analyticsSnapshotId,
                                    String.valueOf(staged.getId()));
                        } catch (RuntimeException releaseEx) {
                            log.warn("commit 回滚后释放租约告警 version={} snap={}: {}",
                                    staged.getId(), analyticsSnapshotId, releaseEx.getMessage());
                        }
                    }
                }
            }
            throw commitEx;
        }
        if (pdfFileService != null) {
            // 幂等登记（唯一键 reportVersionId+fileType）：崩溃后重放只会复用同一行，不会重复生成
            pdfFileService.enqueue(published.getId());
        }
        return published;
    }

    /**
     * 暂存：事务 A 建 PREPARING 版本，事务外写不可变快照与正文并读回校验。
     *
     * <p>返回的版本可能来自上一次崩溃前的暂存行（同 runId 同摘要），此时正文与快照
     * 都已核验过，不会重写。
     */
    public ReportVersion stage(ReportJob job, String owner, ReportRun run, ReportSnapshot snapshot,
                               String mode, Map<String, Object> payload,
                               ReportModels.ValidationResult validation) {
        String body = json(payload);
        String digest = ReportDigest.sha256(body);
        String snapshotJson = snapshot.getPayload();
        String snapshotSha = ReportDigest.sha256(snapshotJson);
        List<Map<String, Object>> steps = new ArrayList<>();
        step(steps, "READINESS_CHECKED");
        step(steps, "SNAPSHOT_FROZEN", snapshot.getSnapshotId());
        step(steps, "ANALYSIS_DONE", mode);

        ReportVersion version = ledger.prepare(job, owner, run, snapshot, mode, digest, snapshotSha,
                validation, steps);
        if (!digest.equals(version.getContentDigest())) {
            throw new ReportContentConflictException("暂存版本摘要与本次内容不一致 version="
                    + version.getId() + " staged=" + version.getContentDigest() + " incoming=" + digest);
        }
        step(steps, "VERSION_PREPARED", "v" + version.getVersionNo());

        try {
            boolean skipLocalSnap = reportProperties != null && reportProperties.isSkipRedundantLocalSnapshotDoc();
            if (!skipLocalSnap) {
                // 1) 不可变快照：同 reportVersionId 条件写，写后读回并校验摘要
                writeSnapshotDoc(version, snapshotJson, snapshotSha);
                step(steps, "SNAPSHOT_DOC_WRITTEN", snapshotDocStore.kind());
            } else {
                version.setSnapshotRef(run.getDataSnapshotId() != null ? run.getDataSnapshotId() : String.valueOf(version.getId()));
                version.setSnapshotSha256(snapshotSha);
                step(steps, "SNAPSHOT_REF_LINKED", version.getSnapshotRef());
            }

            // 2) 正文：已写且摘要一致就跳过（断点恢复不重复写），不同内容直接冲突
            writeBody(version, body, digest);
            step(steps, "BODY_WRITTEN", bodyStore.kind());
            step(steps, "PUBLISH_PENDING");
            version.setSnapshotSteps(json(steps));
            version.setStorage(bodyStore.kind());
            return versionRepository.save(version);
        } catch (ReportContentConflictException e) {
            throw e;
        } catch (RuntimeException e) {
            // 正文/快照没写成：清掉暂存行，任务按可重试失败处理，不留下半成品
            ledger.abort(version.getId(), e.getMessage());
            throw e;
        }
    }

    private void writeSnapshotDoc(ReportVersion version, String snapshotJson, String snapshotSha) {
        String docId = String.valueOf(version.getId());
        String effective = snapshotDocStore.putIfAbsent(docId, snapshotSha, snapshotJson);
        if (!snapshotSha.equals(effective)) {
            throw new ReportContentConflictException("快照摘要不一致 docId=" + docId);
        }
        String stored = snapshotDocStore.read(docId);
        if (stored == null || !snapshotSha.equals(ReportDigest.sha256(stored))) {
            throw new IllegalStateException("快照文档写入后读回校验失败 docId=" + docId);
        }
        version.setSnapshotRef(docId);
        version.setSnapshotSha256(snapshotSha);
    }

    private void writeBody(ReportVersion version, String body, String digest) {
        String existing = bodyStore.read(version);
        if (existing != null && !existing.isBlank()) {
            String existingDigest = ReportDigest.sha256(existing);
            if (!existingDigest.equals(digest)) {
                throw new ReportContentConflictException("同一版本已存在不同正文 version=" + version.getId()
                        + " existing=" + existingDigest + " incoming=" + digest);
            }
            log.info("report version {} body already written, skip (resume)", version.getId());
            return;
        }
        bodyStore.write(version, body);
        String stored = bodyStore.read(version);
        if (stored == null || !digest.equals(ReportDigest.sha256(stored))) {
            throw new IllegalStateException("正文写入后摘要校验失败 version=" + version.getId());
        }
    }

    /**
     * 断点恢复入口：本次执行已有 PREPARING 版本且正文可读时，直接补提交。
     *
     * <p>调用方要在<strong>调模型之前</strong>先问一次：命中就说明上次已经取过数、写过正文，
     * 这次只需要把 MySQL 状态补齐，不重调 DeepSeek、不重取 ES。
     */
    public Optional<ReportVersion> resumePrepared(ReportJob job, String owner, ReportRun run) {
        return resumePrepared(job, owner, run, null, null);
    }

    public Optional<ReportVersion> resumePrepared(ReportJob job, String owner, ReportRun run,
                                                  String leaseScopeToken, AnalyticsRemoteClient analyticsClient) {
        Optional<ReportVersion> staged = ledger.findPreparing(run.getRunId());
        if (staged.isEmpty()) {
            return Optional.empty();
        }
        ReportVersion version = staged.get();
        String body = bodyStore.read(version);
        if (body == null || body.isBlank()) {
            log.info("report version {} staged but body missing, fall back to full pipeline", version.getId());
            return Optional.empty();
        }
        String digest = ReportDigest.sha256(body);
        if (!digest.equals(version.getContentDigest())) {
            throw new ReportContentConflictException("暂存版本正文摘要与记录不一致 version="
                    + version.getId() + " recorded=" + version.getContentDigest() + " actual=" + digest);
        }
        boolean skipLocalSnap = reportProperties != null && reportProperties.isSkipRedundantLocalSnapshotDoc();
        if (!skipLocalSnap && version.getSnapshotSha256() != null) {
            String snapshot = snapshotDocStore.read(String.valueOf(version.getId()));
            if (snapshot != null && !version.getSnapshotSha256().equals(ReportDigest.sha256(snapshot))) {
                throw new ReportContentConflictException("暂存版本快照内容已被篡改 version=" + version.getId());
            }
        }
        String analyticsSnapId = run.getDataSnapshotId();
        boolean hasAnalyticsSnap = analyticsSnapId != null && analyticsSnapId.startsWith("ds-") && analyticsClient != null;
        if (hasAnalyticsSnap) {
            if (leaseScopeToken == null || leaseScopeToken.isBlank()) {
                throw new SnapshotLeaseUnavailableException(analyticsSnapId, String.valueOf(version.getId()),
                        "恢复发布时缺少 Analytics ScopeRefToken");
            }
            long retentionDays = reportProperties == null ? 30L : reportProperties.getSnapshotRetentionDays();
            long safetyDays = reportProperties == null ? 7L : reportProperties.getSnapshotSafetyMarginDays();
            analyticsClient.acquireLeaseConfirmed(leaseScopeToken, analyticsSnapId,
                    String.valueOf(version.getId()), retentionDays, safetyDays);
        }
        log.info("report version {} resumed for commit without re-analysis", version.getId());
        return Optional.of(ledger.commit(version.getId(), owner, run,
                run.getConfigVersion(), run.getPromptVersion(), run.getModelVersion(), analyticsSnapId));
    }

    /** 只提交已暂存版本（补偿/测试用），不做任何写入。 */
    public ReportVersion commitStaged(Long versionId, String owner, ReportRun run) {
        ReportVersion version = ledger.find(versionId)
                .orElseThrow(() -> new IllegalStateException("版本不存在：" + versionId));
        return ledger.commit(versionId, owner, run, run.getConfigVersion(), run.getPromptVersion(),
                run.getModelVersion());
    }

    /** 丢弃暂存版本（人工/测试清理）。 */
    public void abort(Long versionId, String reason) {
        ledger.abort(versionId, reason);
    }

    private void step(List<Map<String, Object>> steps, String name) {
        step(steps, name, null);
    }

    private void step(List<Map<String, Object>> steps, String name, String detail) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("step", name);
        row.put("at", LocalDateTime.now().format(STAMP));
        if (detail != null) {
            row.put("detail", detail);
        }
        steps.add(row);
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("序列化失败", e);
        }
    }
}
