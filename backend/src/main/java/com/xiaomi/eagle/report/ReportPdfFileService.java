package com.xiaomi.eagle.report;

import com.xiaomi.eagle.common.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 文件任务的状态机与对外状态视图。
 *
 * <p>状态流转（全部由仓储的条件 UPDATE 实现，服务层不维护内存状态）：
 * <pre>
 *   PENDING ──claim──▶ RUNNING ──head 通过──▶ READY
 *                         │  ├─ 上传/核验失败 ──▶ RETRY_WAIT ──claim──▶ RUNNING
 *                         │  ├─ 渲染确定性失败 ──▶ FAILED
 *                         │  └─ 版本不可发布   ──▶ FAILED
 *   FAILED / RETRY_WAIT ──人工补偿──▶ PENDING
 * </pre>
 *
 * <p>READY 是不可逆终态：旧文件不覆盖，要换内容必须发新版本。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportPdfFileService {

    public static final String NOT_CONFIGURED = "NOT_CONFIGURED";
    public static final String NOT_ENQUEUED = "NOT_ENQUEUED";

    private final ReportFileRepository fileRepository;
    private final ReportVersionRepository versionRepository;
    private final ReportObjectStorage storage;
    private final ReportOssProperties ossProperties;

    /**
     * 发布事务里种任务：与 PUBLISHED 同事务提交，避免「已发布但永远没有文件任务」。
     *
     * <p>OSS 未配置时什么都不做：在线报告照常，接口如实返回 NOT_CONFIGURED。
     */
    @Transactional
    public void enqueue(Long reportVersionId) {
        if (!storage.enabled()) {
            return;
        }
        if (fileRepository.findByVersion(reportVersionId).isPresent()) {
            return;
        }
        ReportFile file = new ReportFile();
        file.setReportVersionId(reportVersionId);
        file.setFileType(ReportFile.PDF);
        file.setState(ReportFile.PENDING);
        file.setNextAttemptAt(LocalDateTime.now());
        try {
            fileRepository.save(file);
        } catch (DataIntegrityViolationException e) {
            // 并发发布同一版本：唯一键决定只有一行，另一侧忽略
            log.debug("report file already enqueued version={}", reportVersionId);
        }
    }

    /** 对外状态：供 Vue 报告中心决定按钮文案，未就绪不抛 500。 */
    public Map<String, Object> status(Long reportVersionId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reportVersionId", reportVersionId);
        out.put("fileType", ReportFile.PDF);
        out.put("configured", storage.enabled());
        if (!storage.enabled()) {
            out.put("state", NOT_CONFIGURED);
            out.put("ready", false);
            out.put("message", "对象存储未配置，PDF 文件任务未启用；在线报告可正常查看");
            return out;
        }
        ReportFile file = fileRepository.findByVersion(reportVersionId).orElse(null);
        if (file == null) {
            out.put("state", NOT_ENQUEUED);
            out.put("ready", false);
            out.put("message", "该版本还没有 PDF 文件任务（人工补偿可重建）");
            return out;
        }
        out.put("state", file.getState());
        out.put("ready", ReportFile.READY.equals(file.getState()));
        out.put("templateVersion", file.getTemplateVersion());
        out.put("attempts", file.getAttempts());
        out.put("maxAttempts", file.getMaxAttempts());
        out.put("sizeBytes", file.getSizeBytes());
        out.put("sha256", file.getSha256());
        out.put("pageCount", file.getPageCount());
        out.put("objectKey", file.getObjectKey());
        out.put("failReason", file.getFailReason());
        out.put("errorCode", file.getErrorCode());
        out.put("nextAttemptAt", file.getNextAttemptAt());
        out.put("updatedAt", file.getUpdatedAt());
        out.put("message", messageOf(file));
        return out;
    }

    private String messageOf(ReportFile file) {
        return switch (file.getState()) {
            case ReportFile.READY -> "PDF 已生成，可预览/下载";
            case ReportFile.PENDING -> "PDF 排队中";
            case ReportFile.RUNNING -> "PDF 生成中";
            case ReportFile.RETRY_WAIT -> "PDF 生成失败，等待自动重试"
                    + (file.getFailReason() == null ? "" : "：" + file.getFailReason());
            case ReportFile.FAILED -> "PDF 生成失败"
                    + (file.getFailReason() == null ? "" : "：" + file.getFailReason());
            default -> file.getState();
        };
    }

    public ReportFile require(Long reportVersionId) {
        return fileRepository.findByVersion(reportVersionId)
                .orElseThrow(() -> new BusinessException(404, "该版本没有 PDF 文件任务：" + reportVersionId));
    }

    /**
     * 人工补偿：FAILED / RETRY_WAIT 回到 PENDING，记录操作者与原因。
     *
     * <p>READY 不允许重建：同一版本换了文件内容会让历史下载对不上，
     * 要更新内容必须发布新版本（新 reportVersionId）。
     */
    @Transactional
    public Map<String, Object> retry(Long reportVersionId, String operator, String reason) {
        ReportVersion version = versionRepository.findById(reportVersionId)
                .orElseThrow(() -> new BusinessException(404, "报告版本不存在：" + reportVersionId));
        if (!"PUBLISHED".equals(version.getStatus())) {
            throw new BusinessException(409, "只有已发布版本才能生成文件：" + reportVersionId);
        }
        if (!storage.enabled()) {
            throw new BusinessException(503, "对象存储未配置，无法生成 PDF 文件（NOT_CONFIGURED）");
        }
        ReportFile file = fileRepository.findByVersion(reportVersionId).orElse(null);
        if (file == null) {
            enqueue(reportVersionId);
            // 理由来自人工输入，可能粘着整段 curl（含口令或预签名 URL）：落日志前必须脱敏
            log.info("report file enqueued by operator={} version={} reason={}", operator, reportVersionId,
                    ReportAudit.scrub(reason));
            return status(reportVersionId);
        }
        if (ReportFile.READY.equals(file.getState())) {
            throw new BusinessException(409, "PDF 已就绪，同一版本不覆盖旧文件；如需更新请发布新版本");
        }
        int updated = fileRepository.requeue(file.getId(), operator == null ? "unknown" : operator,
                clip(reason), LocalDateTime.now());
        if (updated == 0) {
            throw new BusinessException(409, "当前状态不允许补偿：" + file.getState());
        }
        log.info("report file requeued version={} operator={} reason={}", reportVersionId, operator,
                ReportAudit.scrub(reason));
        return status(reportVersionId);
    }

    private static String clip(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 240 ? value : value.substring(0, 240) + "…";
    }

    /** 对象键：版本 + 类型 + 尝试次数 + 摘要；同一内容重试时键稳定，便于核对。 */
    public String objectKey(String prefix, Long versionId, String fileType, int attempt, String sha256) {
        return prefix + versionId + "/" + fileType + "/attempt-" + attempt + "/" + sha256 + ".pdf";
    }

    public String bucket() {
        return storage.bucket();
    }

    public ReportOssProperties ossProperties() {
        return ossProperties;
    }
}
