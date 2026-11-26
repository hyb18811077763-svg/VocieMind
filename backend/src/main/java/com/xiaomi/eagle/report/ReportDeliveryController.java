package com.xiaomi.eagle.report;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.common.BusinessException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 报告中心（Vue）对外接口：正文 + 版本 + 文件状态、PDF 跳转、人工补偿。
 *
 * <p>几个刻意的约定：
 * <ul>
 *   <li>身份只从请求头来：{@code X-Admin-Token}（管理员），或网关注入的
 *       {@code X-Authenticated-User}（{@code trust-gateway-header=true} 时），或白名单内的
 *       {@code X-User}。<b>不接受 query 参数传身份</b>——
 *       以前 {@code /pdf?user=任意名字} 就能读到任何报告，等于没有鉴权；</li>
 *   <li>每个端点都过同一个 {@link ReportAccessGuard} 方法：先认身份，再按该版本/记录
 *       所属「数据集 + SKU 集合」做对象级授权，越权与不存在一律 403（不泄露存在性）；</li>
 *   <li>文件补偿是写操作：除身份外还要 {@code eagle.report.access.maintainers} 里的维护者角色，
 *       并落一条审计（操作者 / 目标版本 / 理由 / 时间，凭证与签名 URL 脱敏）；</li>
 *   <li>文件接口不做应用层转发：鉴权通过后签发 5 分钟预签名 URL，302 让浏览器直接取 OSS，
 *       inline 用于预览、attachment 用于下载，用途写死在签名里；</li>
 *   <li>未 READY 不报 500：返回 202 + 当前状态（PENDING/RUNNING/RETRY_WAIT/FAILED），
 *       前端据 state 显示「生成中/重试中/失败可补偿」，而不是弹一个无意义的错误；</li>
 *   <li>未配置 OSS：200 + NOT_CONFIGURED，在线正文照常可用。</li>
 * </ul>
 */
@Tag(name = "12-报告中心V2", description = "已发布报告正文、PDF 预览下载与文件补偿")
@Slf4j
@RestController
@RequestMapping("/api/reports")
@RequiredArgsConstructor
public class ReportDeliveryController {

    private final ReportJobService jobService;
    private final ReportVersionRepository versionRepository;
    private final ReportPdfFileService fileService;
    private final ReportObjectStorage storage;
    private final ReportAccessGuard accessGuard;

    public record RetryRequest(String reason) {
    }

    /** 详情里带一个可直接放进 iframe 的短期地址（兼容老页面；新页面走字节接口 + Blob）。 */
    private String presignedInline(Long reportVersionId, Map<String, Object> status) {
        if (status == null || !ReportFile.READY.equals(status.get("state"))) {
            return null;
        }
        try {
            ReportFile file = fileService.require(reportVersionId);
            if (file.getObjectKey() == null || file.getObjectKey().isBlank()) {
                return null;
            }
            return storage.presign(file.getObjectKey(), ReportPdfRenderer.CONTENT_TYPE,
                    "inline; filename=\"voicemind-report-" + reportVersionId + ".pdf\"",
                    fileService.ossProperties().getPresignSeconds());
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Operation(summary = "报告版本详情：正文 + 版本元信息 + PDF 文件状态")
    @GetMapping("/versions/{reportVersionId}")
    public ApiResponse<Map<String, Object>> version(
            @PathVariable Long reportVersionId,
            @RequestHeader HttpHeaders headers) {
        accessGuard.requireVersionRead(headers, reportVersionId, "查看报告正文");
        ReportModels.VersionDetail detail = jobService.versionDetail(reportVersionId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("versionId", detail.getVersionId());
        out.put("recordId", detail.getRecordId());
        out.put("reportType", detail.getReportType());
        out.put("scopeSku", detail.getScopeSku());
        out.put("versionNo", detail.getVersionNo());
        out.put("mode", detail.getMode());
        out.put("validationStatus", detail.getValidationStatus());
        out.put("validation", detail.getValidation());
        out.put("snapshotId", detail.getSnapshotId());
        out.put("dataSnapshotId", detail.getDataSnapshotId());
        out.put("configVersion", detail.getConfigVersion());
        out.put("promptVersion", detail.getPromptVersion());
        out.put("modelVersion", detail.getModelVersion());
        out.put("publishedAt", detail.getPublishedAt());
        out.put("scopeDetail", detail.getScopeDetail());
        out.put("report", detail.getReport());
        Map<String, Object> fileStatus = fileService.status(reportVersionId);
        out.put("file", fileStatus);
        // fileUrl 仅在 READY 时出现：供老页面 iframe 直接用签名地址；新页面走 /pdf + Blob
        out.put("fileUrl", presignedInline(reportVersionId, fileStatus));
        return ApiResponse.ok(out);
    }

    @Operation(summary = "PDF 预览/下载：鉴权后签发短期预签名 URL 并 302")
    @GetMapping("/versions/{reportVersionId}/file")
    public ResponseEntity<ApiResponse<?>> file(
            @PathVariable Long reportVersionId,
            @RequestParam(defaultValue = "inline") String disposition,
            @RequestHeader HttpHeaders headers) {
        String mode = "attachment".equalsIgnoreCase(disposition) ? "attachment" : "inline";
        accessGuard.requireVersionRead(headers, reportVersionId,
                ("inline".equals(mode) ? "预览" : "下载") + "报告文件");

        ReportVersion version = versionRepository.findById(reportVersionId)
                .orElseThrow(() -> new BusinessException(404, "报告版本不存在：" + reportVersionId));
        if (!"PUBLISHED".equals(version.getStatus())) {
            throw new BusinessException(409, "报告尚未发布，不能获取文件：" + reportVersionId);
        }
        Map<String, Object> status = fileService.status(reportVersionId);
        Object state = status.get("state");

        if (ReportPdfFileService.NOT_CONFIGURED.equals(state)) {
            return ResponseEntity.ok(ApiResponse.ok(status));
        }
        if (!ReportFile.READY.equals(state)) {
            // 排队/生成中/重试/失败：如实返回状态，前端据此展示，不抛 500
            HttpStatus http = ReportFile.FAILED.equals(state) ? HttpStatus.CONFLICT : HttpStatus.ACCEPTED;
            return ResponseEntity.status(http).body(ApiResponse.fail(http.value(),
                    String.valueOf(status.getOrDefault("message", state))));
        }
        ReportFile file = fileService.require(reportVersionId);
        if (file.getObjectKey() == null || file.getObjectKey().isBlank()) {
            throw new BusinessException(409, "文件状态异常：READY 但缺少对象键，请人工补偿");
        }
        String fileName = "voicemind-report-" + reportVersionId + ".pdf";
        String contentDisposition = mode + "; filename=\"" + fileName + "\"; filename*=UTF-8''"
                + URLEncoder.encode("客户之声报告-" + reportVersionId + ".pdf", StandardCharsets.UTF_8);
        String url = storage.presign(file.getObjectKey(), ReportPdfRenderer.CONTENT_TYPE,
                contentDisposition, fileService.ossProperties().getPresignSeconds());
        log.info("report file redirect version={} disposition={} size={}", reportVersionId, mode,
                file.getSizeBytes());
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(java.net.URI.create(url))
                .cacheControl(CacheControl.noStore())
                .header("X-Report-File-State", ReportFile.READY)
                .build();
    }

    /**
     * 预览：后端把 PDF 字节转给浏览器（同源 fetch 可取）。
     *
     * <p>不走 302 的原因：预签名的 inline 覆盖在部分桶上不生效、历史对象元数据可能仍是
     * attachment，结果是「预览」变下载。这里由服务端控制响应头。
     *
     * <p>身份只认请求头；<b>不再接受 {@code ?user=}</b>。iframe 不能带自定义头，所以前端改成
     * 「同源 fetch 带身份头取字节 → {@code URL.createObjectURL} → iframe」，既保留 Blob 预览，
     * 又不把身份放进可被复制、可被日志记录的 URL。
     */
    @GetMapping("/versions/{reportVersionId}/pdf")
    public ResponseEntity<byte[]> pdf(
            @PathVariable Long reportVersionId,
            @RequestHeader HttpHeaders headers) {
        accessGuard.requireVersionRead(headers, reportVersionId, "预览报告文件");
        ReportVersion version = versionRepository.findById(reportVersionId)
                .orElseThrow(() -> new BusinessException(404, "报告版本不存在：" + reportVersionId));
        if (!"PUBLISHED".equals(version.getStatus())) {
            throw new BusinessException(409, "报告尚未发布，不能预览：" + reportVersionId);
        }
        ReportFile file = fileService.require(reportVersionId);
        if (!ReportFile.READY.equals(file.getState()) || file.getObjectKey() == null
                || file.getObjectKey().isBlank()) {
            throw new BusinessException(409, "文件未就绪，暂不能预览");
        }
        byte[] bytes = storage.get(file.getObjectKey());
        if (bytes == null || bytes.length == 0) {
            throw new BusinessException(409, "文件内容为空，请人工补偿");
        }
        return ResponseEntity.ok()
                .contentType(org.springframework.http.MediaType.APPLICATION_PDF)
                .cacheControl(CacheControl.noStore())
                .header("Content-Disposition", "inline; filename=\"voicemind-report-" + reportVersionId + ".pdf\"")
                .body(bytes);
    }

    @Operation(summary = "人工补偿：FAILED/RETRY_WAIT 重新排队（需维护者角色，记操作者/理由/时间审计）")
    @PostMapping("/versions/{reportVersionId}/file/retry")
    public ApiResponse<Map<String, Object>> retry(
            @PathVariable Long reportVersionId,
            @RequestHeader HttpHeaders headers,
            @RequestBody(required = false) RetryRequest body) {
        // 写操作：身份 → 维护者角色 → 对象级范围；越权补建别人的文件同样 403
        ReportAccessGuard.Caller caller = accessGuard.requireVersionMaintainer(headers, reportVersionId,
                "重建报告 PDF");
        String reason = body == null ? null : body.reason();
        // 审计只记操作者 / 目标版本 / 理由 / 时间，理由里的口令与签名 URL 会被脱敏
        ReportAudit.fileRetry(caller.logName(), reportVersionId, reason);
        return ApiResponse.ok(fileService.retry(reportVersionId, caller.logName(), reason));
    }
}
