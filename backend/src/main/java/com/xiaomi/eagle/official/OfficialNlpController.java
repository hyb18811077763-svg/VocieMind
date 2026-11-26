package com.xiaomi.eagle.official;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.common.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 官方 NLP 正式结果的 open-api（上游系统推送，不是前端页面）。
 *
 * <p>鉴权在 {@link OpenApiKeyGuard}：{@code api-keys} 为空即拒绝所有请求（fail-closed）。
 * {@code X-Api-Timestamp} 只做日志留痕，不参与签名——本轮还没有共享密钥签名契约，
 * 不要假装有（上游按接口文档对接，签名能力留给联调期确认）。
 */
@Slf4j
@RestController
@RequestMapping("/api/open/v1/nlp")
public class OfficialNlpController {

    private final OpenApiKeyGuard guard;
    private final OfficialNlpIngestService ingestService;

    public OfficialNlpController(OpenApiKeyGuard guard, OfficialNlpIngestService ingestService) {
        this.guard = guard;
        this.ingestService = ingestService;
    }

    /** 批量接收正式结果。逐条返回 OK / IDEMPOTENT / STALE / CONFLICT / INVALID。 */
    @PostMapping("/results")
    public ApiResponse<OfficialNlpDtos.IngestResult> ingest(
            @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
            @RequestHeader(value = "X-Api-Timestamp", required = false) String timestamp,
            @RequestBody(required = false) OfficialNlpDtos.BatchRequest request) {
        String caller = guard.require(apiKey);
        String batchId = request == null ? "-" : String.valueOf(request.ingestBatchId());
        log.info("open-api ingest caller={} batch={} ts={}", caller, batchId, timestamp);
        return ApiResponse.ok(ingestService.ingest(request));
    }

    /** 按批次号查接收/登记结果（上游联调与运维排障用）。 */
    @GetMapping("/batches/{ingestBatchId:.+}")
    public ApiResponse<OfficialNlpDtos.BatchView> batch(
            @PathVariable("ingestBatchId") String ingestBatchId,
            @RequestHeader(value = "X-Api-Key", required = false) String apiKey) {
        guard.require(apiKey);
        return ApiResponse.ok(ingestService.view(ingestBatchId)
                .orElseThrow(() -> new BusinessException(404, "批次不存在: " + ingestBatchId)));
    }
}
