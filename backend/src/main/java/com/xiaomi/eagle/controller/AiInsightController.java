package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.ai.AiDemoModels;
import com.xiaomi.eagle.ai.AiInsightService;
import com.xiaomi.eagle.common.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * AI 分析师：今日舆情研判 + 页面内 AI 解读。
 *
 * <p>首页进入只调 GET（只读缓存）；只有用户点「生成 / 重新生成」才走 POST。
 * 研判口径固定为扫描日全盘，不接收看板的品类 / 品牌 / 渠道筛选。
 */
@Tag(name = "08-AI 分析师", description = "今日舆情研判与预警 / 图表 AI 解读（模拟数据，结果落 H2 缓存）")
@RestController
@ConditionalOnProperty(name = "eagle.ai.v2.local-request-api-enabled", havingValue = "true", matchIfMissing = true)
@RequestMapping("/api/ai/insight")
@RequiredArgsConstructor
public class AiInsightController {

    private final AiInsightService aiInsightService;

    public record GenerateRequest(LocalDate date, Boolean refresh) {
    }

    public record ExplainRequest(String targetType, String targetId, String sku, LocalDate date,
                                 String chartKey, Boolean refresh) {
    }

    @Operation(summary = "读取今日研判缓存（无缓存返回 data=null，不生成、不打模型）")
    @GetMapping("/daily")
    public ApiResponse<AiDemoModels.DailyInsight> daily(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return ApiResponse.ok(aiInsightService.getDaily(date));
    }

    @Operation(summary = "生成今日研判；refresh=false 且已有缓存时直接返回缓存")
    @PostMapping("/daily/generate")
    public ApiResponse<AiDemoModels.DailyInsight> generate(
            @RequestBody(required = false) GenerateRequest body) {
        return ApiResponse.ok(aiInsightService.generateDaily(
                body == null ? null : body.date(),
                body != null && Boolean.TRUE.equals(body.refresh())));
    }

    @Operation(summary = "已生成研判的日期列表（研判中心用，只读）")
    @GetMapping("/daily/dates")
    public ApiResponse<List<LocalDate>> dates() {
        return ApiResponse.ok(aiInsightService.generatedDates());
    }

    @Operation(summary = "AI 解读：预警行 / 商品 / 图表卡；同目标同日期命中缓存不打模型")
    @PostMapping("/explain")
    public ApiResponse<AiDemoModels.ExplainResponse> explain(
            @RequestBody(required = false) ExplainRequest body) {
        if (body == null) {
            throw new com.xiaomi.eagle.common.BusinessException("请求体不能为空");
        }
        return ApiResponse.ok(aiInsightService.explain(
                body.targetType(), body.targetId(), body.sku(), body.date(), body.chartKey(),
                Boolean.TRUE.equals(body.refresh())));
    }
}
