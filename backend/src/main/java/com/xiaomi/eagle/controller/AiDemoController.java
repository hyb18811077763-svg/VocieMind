package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.ai.AiCacheStore;
import com.xiaomi.eagle.ai.AiDemoModels;
import com.xiaomi.eagle.ai.AiDemoService;
import com.xiaomi.eagle.common.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * AI 洞察入口：简报与预置问题问答。
 *
 * <p>GET 只读 H2 缓存，不生成、不 scan、不打模型；POST 才生成，refresh=false 命中缓存直接返回。
 * 数字来自统计接口，模型只写说明。
 */
@Tag(name = "07-AI 分析师", description = "追问、旧简报与预置问题问答（模拟数据 / AI 生成，结果落 H2 缓存）")
@RestController
@RequestMapping("/api/ai")
@RequiredArgsConstructor
public class AiDemoController {

    private final AiDemoService aiDemoService;
    private final AiCacheStore aiCacheStore;

    @Value("${eagle.ai.v2.local-request-api-enabled:true}")
    private boolean localRequestApiEnabled = true;

    public record AskRequest(String questionId, LocalDate date, Boolean refresh) {
    }

    /**
     * 自然语言 / 追问入口：Java 识别意图并算 facts，再交给 eagle-ai 写说明。
     * context 可选，只用于补商品 / 日期与展示引用条；历史消息不会传给模型。
     */
    public record NlAskRequest(String text, LocalDate date, AiDemoModels.AskContext context) {
    }

    @Operation(summary = "读取已生成的报告缓存（无缓存返回 data=null，不生成）")
    @GetMapping("/reports")
    public ApiResponse<AiDemoModels.ReportResponse> getReport(
            @RequestParam String type,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return ApiResponse.ok(aiDemoService.getReport(type, date));
    }

    @Operation(summary = "已生成报告的历史日期（只读；无缓存返回空数组，不生成）")
    @GetMapping("/reports/dates")
    public ApiResponse<List<LocalDate>> reportDates(
            @RequestParam(defaultValue = "DAILY") String type) {
        return ApiResponse.ok(aiCacheStore.reportDates(type));
    }

    @Operation(summary = "读取已生成的问答缓存（无缓存返回 data=null，不生成）")
    @GetMapping("/qa")
    public ApiResponse<AiDemoModels.QaResponse> getQa(
            @RequestParam String questionId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return ApiResponse.ok(aiDemoService.getQa(questionId, date));
    }

    @Operation(summary = "自然语言提问：Java 识别意图 + 算 facts，eagle-ai 只写说明（不落缓存）")
    @PostMapping("/nl/ask")
    public ApiResponse<AiDemoModels.NlResponse> nlAsk(@RequestBody(required = false) NlAskRequest body) {
        requireLocalRequestApi();
        return ApiResponse.ok(aiDemoService.nlAsk(
                body == null ? null : body.text(),
                body == null ? null : body.date(),
                body == null ? null : body.context()));
    }

    @Operation(summary = "预置问题问答 Q1-Q4；refresh=false 且已有缓存时直接返回缓存")
    @PostMapping("/qa/ask")
    public ApiResponse<AiDemoModels.QaResponse> ask(@RequestBody(required = false) AskRequest body) {
        requireLocalRequestApi();
        return ApiResponse.ok(aiDemoService.ask(
                body == null ? null : body.questionId(),
                body == null ? null : body.date(),
                body != null && Boolean.TRUE.equals(body.refresh())));
    }
    private void requireLocalRequestApi() {
        // ① 统一部署时，旧接口只提供历史缓存。
        if (!localRequestApiEnabled) {
            throw new ResponseStatusException(HttpStatus.GONE, "新问答请使用 /api/ai/requests");
        }
    }
}
