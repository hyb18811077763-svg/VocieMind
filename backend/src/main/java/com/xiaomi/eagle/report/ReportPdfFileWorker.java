package com.xiaomi.eagle.report;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PDF 文件任务执行器：按租约领取 → 读已发布版本正文 → 固定模板渲染 → 上传 → 核验 → READY。
 *
 * <p>三条不能破的规则：
 * <ol>
 *   <li><b>只读已发布版本</b>：正文来自版本 JSON（冻结快照），重试不查 ES、不调模型，
 *       所以失败重试不会让数字变一次；</li>
 *   <li><b>先有对象再 READY</b>：上传后 HEAD 核验存在且大小一致，才条件写 object_key；
 *       上传失败一律 RETRY_WAIT，绝不把空指针标成 READY；</li>
 *   <li><b>断点只补状态</b>：上次上传成功但状态没提交时，候选对象键还在库里，
 *       下次核验对象存在就直接补 READY，不重新渲染、不重复上传。</li>
 * </ol>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReportPdfFileWorker {

    private final ReportFileRepository fileRepository;
    private final ReportVersionRepository versionRepository;
    private final ReportRecordRepository recordRepository;
    private final ReportBodyStore bodyStore;
    private final ReportPdfRenderer renderer;
    private final ReportObjectStorage storage;
    private final ReportPdfFileService fileService;
    private final ReportPdfProperties pdfProperties;
    private final ReportOssProperties ossProperties;
    private final ReportFileCommitHook commitHook;
    private final ReportProperties properties;
    private final ObjectMapper objectMapper;

    /** 本地调度：只在本机进程里跑，租约保证多实例下也不会重复生成。 */
    @Scheduled(fixedDelayString = "${eagle.report.file.tick-ms:10000}")
    public void tick() {
        if (!storage.enabled()) {
            return;
        }
        List<Long> due = fileRepository.findDueIds(LocalDateTime.now(), PageRequest.of(0, 5));
        for (Long id : due) {
            try {
                process(id);
            } catch (RuntimeException e) {
                log.warn("report file task {} tick failed: {}", id, e.getMessage());
            }
        }
    }

    /** 处理一个文件任务；返回 false 表示没抢到（别的执行者拿走了）。 */
    public boolean process(Long fileId) {
        String token = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();
        int claimed = fileRepository.claim(fileId, token, now.plusSeconds(properties.getLeaseSeconds()), now);
        if (claimed == 0) {
            return false;
        }
        ReportFile file = fileRepository.findById(fileId)
                .orElseThrow(() -> new IllegalStateException("领取后文件任务消失：" + fileId));
        try {
            renderAndUpload(file, token);
        } catch (ReportPdfRenderer.ReportRenderException e) {
            // 字体缺失/正文损坏属于确定性错误：立刻 FAILED，等人工换环境或换版本
            fail(file, token, "RENDER_FAILED", e.getMessage());
        } catch (ReportStorageException e) {
            if (e.getKind() == ReportStorageException.Kind.NOT_CONFIGURED) {
                fail(file, token, "OSS_NOT_CONFIGURED", e.getMessage());
            } else {
                retryLater(file, token, e.getKind() == ReportStorageException.Kind.UPLOAD_FAILED
                        ? "OSS_UPLOAD_FAILED" : "OSS_VERIFY_FAILED", e.getMessage());
            }
        } catch (RuntimeException e) {
            log.warn("report file {} unexpected failure: {}", fileId, e.getMessage());
            retryLater(file, token, "FILE_JOB_ERROR", e.getMessage());
        }
        return true;
    }

    private void renderAndUpload(ReportFile file, String token) {
        ReportVersion version = versionRepository.findById(file.getReportVersionId()).orElse(null);
        if (version == null) {
            fail(file, token, "VERSION_MISSING", "报告版本不存在：" + file.getReportVersionId());
            return;
        }
        if (!"PUBLISHED".equals(version.getStatus())) {
            fail(file, token, "VERSION_NOT_PUBLISHED", "只有已发布版本才允许生成文件：" + version.getId());
            return;
        }

        String prefix = ossProperties.normalizedPrefix();
        // ---- 断点 1：上次已经上传成功，只是状态没提交（或提交失败）
        if (file.getCandidateObjectKey() != null && file.getSha256() != null
                && storage.exists(file.getCandidateObjectKey())) {
            long size = storage.size(file.getCandidateObjectKey());
            if (size > 0 && file.getSizeBytes() != null && size == file.getSizeBytes()) {
                log.info("report file {} resume: object already exists, commit READY only key={}",
                        file.getId(), file.getCandidateObjectKey());
                commitReady(file, token, file.getCandidateObjectKey(), size, file.getSha256(),
                        file.getPageCount() == null ? 1 : file.getPageCount());
                return;
            }
            log.warn("report file {} candidate object size mismatch key={} head={} recorded={}",
                    file.getId(), file.getCandidateObjectKey(), size, file.getSizeBytes());
        }

        String body = bodyStore.read(version);
        if (body == null || body.isBlank()) {
            fail(file, token, "BODY_UNREADABLE", "已发布版本正文不可读：" + version.getId());
            return;
        }
        Map<String, Object> payload;
        try {
            payload = objectMapper.readValue(body, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            fail(file, token, "BODY_INVALID", "报告正文 JSON 解析失败：" + e.getMessage());
            return;
        }

        ReportRecord record = version.getRecordId() == null ? null
                : recordRepository.findById(version.getRecordId()).orElse(null);
        ReportPdfRenderer.Meta meta = new ReportPdfRenderer.Meta(
                record == null ? ReportModels.DAILY : record.getReportType(),
                record == null ? null : String.valueOf(record.getBizDate()),
                "v" + version.getVersionNo(),
                version.getMode(),
                text(payload.get("dataVersion")),
                version.getSnapshotId(),
                pdfProperties.getTemplateVersion());

        ReportPdfRenderer.RenderResult result = renderer.render(payload, meta);
        String key = fileService.objectKey(prefix, version.getId(), file.getFileType(),
                Math.max(file.getAttempts(), 1), result.sha256());

        // 先记候选对象与摘要：上传成功但后续状态写失败时，下一次据此只补 READY
        fileRepository.recordCandidate(file.getId(), token, key, result.sha256(), result.bytes().length,
                result.pageCount(), result.templateVersion(), LocalDateTime.now());

        storage.put(key, result.bytes(), ReportPdfRenderer.CONTENT_TYPE);

        if (!storage.exists(key)) {
            throw new ReportStorageException(ReportStorageException.Kind.VERIFY_FAILED,
                    "上传后 HEAD 不到对象 key=" + key);
        }
        long headSize = storage.size(key);
        if (headSize > 0 && headSize != result.bytes().length) {
            throw new ReportStorageException(ReportStorageException.Kind.VERIFY_FAILED,
                    "上传后对象大小不一致 key=" + key + " head=" + headSize + " local=" + result.bytes().length);
        }
        commitReady(file, token, key, result.bytes().length, result.sha256(), result.pageCount());
    }

    private void commitReady(ReportFile file, String token, String key, long size, String sha, int pages) {
        commitHook.beforeCommit(file, token);
        int updated = fileRepository.markReady(file.getId(), token, key, size, sha, pages, LocalDateTime.now());
        if (updated == 0) {
            // 旧执行者迟到返回：新的执行者已经接手，绝不覆盖它写下的对象键
            log.warn("report file {} READY not committed: token expired (stale executor)", file.getId());
            return;
        }
        log.info("report file ready version={} key={} size={} pages={}",
                file.getReportVersionId(), key, size, pages);
    }

    private void retryLater(ReportFile file, String token, String code, String reason) {
        if (file.getAttempts() >= Math.max(file.getMaxAttempts(), 1)) {
            fail(file, token, code, reason + "（已达最大尝试次数 " + file.getMaxAttempts() + "）");
            return;
        }
        LocalDateTime next = LocalDateTime.now()
                .plusSeconds(Math.max(properties.getRetryDelaySeconds(), 10L) * Math.max(file.getAttempts(), 1));
        int updated = fileRepository.markRetryWait(file.getId(), token, code, clip(reason), next,
                LocalDateTime.now());
        log.warn("report file {} retry_wait code={} next={} updated={} reason={}",
                file.getId(), code, next, updated, reason);
    }

    private void fail(ReportFile file, String token, String code, String reason) {
        fileRepository.markFailed(file.getId(), token, code, clip(reason), LocalDateTime.now());
        log.error("report file {} failed code={} reason={}", file.getId(), code, reason);
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String clip(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 480 ? value : value.substring(0, 480) + "…";
    }
}