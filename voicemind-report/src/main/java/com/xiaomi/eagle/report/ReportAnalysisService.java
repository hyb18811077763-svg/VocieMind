package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 日报解读服务：读取冻结快照生成结构化解读；若配置 DeepSeek API Key 则调用大模型并校验 JSON，否则生成确定性摘要。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportAnalysisService {

    public static final String PROMPT_VERSION = "report-analysis-v1";

    private final ReportProperties properties;
    private final ReportConfigService configService;
    private final ObjectMapper objectMapper;

    public record Attempt(ReportModels.ReportAnalysis analysis, String error, String modelVersion,
                          String configVersion, String promptVersion) {
    }

    public Attempt analyze(Map<String, Object> snapshot, String runId) {
        return analyze(snapshot, runId, List.of(), configService.freeze());
    }

    public Attempt analyze(Map<String, Object> snapshot, String runId, List<String> previousErrors) {
        return analyze(snapshot, runId, previousErrors, configService.freeze());
    }

    public Attempt analyze(Map<String, Object> snapshot, String runId, List<String> previousErrors,
                           ReportConfig config) {
        String apiKey = configService.getDeepseekApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            return deterministicAttempt(snapshot, config);
        }
        try {
            RestClient client = RestClient.builder().baseUrl(configService.getDeepseekBaseUrl()).build();
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("model", config.modelName());
            req.put("temperature", config.temperature());
            req.put("max_tokens", config.maxOutputTokens());
            req.put("response_format", Map.of("type", "json_object"));
            req.put("messages", List.of(
                    Map.of("role", "system", "content", config.systemPrompt()),
                    Map.of("role", "user", "content", buildPromptInput(snapshot, previousErrors))
            ));
            JsonNode resp = client.post()
                    .uri("/v1/chat/completions")
                    .header("Authorization", "Bearer " + apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(req)
                    .retrieve()
                    .body(JsonNode.class);
            String content = resp != null
                    ? resp.path("choices").path(0).path("message").path("content").asText("")
                    : "";
            if (content.isBlank()) {
                return deterministicAttempt(snapshot, config);
            }
            JsonNode node = objectMapper.readTree(content);
            ReportModels.ReportAnalysis analysis = new ReportModels.ReportAnalysis(
                    text(node, "summary"), text(node, "trend"), risks(node), ids(node), texts(node, "suggestions"));
            if (totalComments(snapshot) == 0) {
                analysis = new ReportModels.ReportAnalysis(
                        analysis.summary().isBlank() ? "本期窗口内没有评论，未做风险与趋势判断。" : analysis.summary(),
                        analysis.trend(), List.of(), List.of(), analysis.suggestions());
            }
            return new Attempt(analysis, null, config.modelName(), config.configVersion(), config.promptVersion());
        } catch (Exception e) {
            log.warn("DeepSeek 日报解读调用失败，降级确定性摘要: {}", e.getMessage());
            return deterministicAttempt(snapshot, config);
        }
    }

    @SuppressWarnings("unchecked")
    private Attempt deterministicAttempt(Map<String, Object> snapshot, ReportConfig config) {
        String factsSentence = String.valueOf(snapshot.getOrDefault("factsSentence", ""));
        String conclusion = String.valueOf(snapshot.getOrDefault("conclusion", ""));
        String summary = factsSentence.isBlank() ? "已完成授权区间评论口径汇总。" : factsSentence;
        String trend = conclusion.isBlank() ? "趋势平稳，具体以统计指标为准。" : conclusion;
        long total = totalComments(snapshot);
        List<ReportModels.Risk> risks = new ArrayList<>();
        List<Long> evidenceIds = new ArrayList<>();
        Object rawEv = snapshot.get("evidence");
        if (total > 0 && rawEv instanceof List<?> rows && !rows.isEmpty()) {
            Object first = rows.get(0);
            if (first instanceof Map<?, ?> m) {
                long id = m.get("id") instanceof Number n ? n.longValue() : 0L;
                if (id > 0) {
                    evidenceIds.add(id);
                }
                Object contentObj = m.get("content");
                String quote = contentObj == null ? "高关注负向反馈" : String.valueOf(contentObj);
                if (quote.length() > 80) quote = quote.substring(0, 80);
                risks.add(new ReportModels.Risk("负面反馈重点问题", quote, "HIGH"));
            }
        }
        List<String> suggestions = total == 0
                ? List.of("持续保持渠道采集中，待评论样本充足后再做风险归因。")
                : List.of("结合高频负面标签与引用评论详情定位主要体验痛点并安排排查。");
        return new Attempt(new ReportModels.ReportAnalysis(summary, trend, risks, evidenceIds, suggestions),
                null, "deterministic-v21", config.configVersion(), config.promptVersion());
    }

    private String buildPromptInput(Map<String, Object> snapshot, List<String> previousErrors) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>(snapshot);
            if (previousErrors != null && !previousErrors.isEmpty()) {
                payload.put("previousValidationErrors", previousErrors);
            }
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            return String.valueOf(snapshot.getOrDefault("factsSentence", ""));
        }
    }

    private static long totalComments(Map<String, Object> snapshot) {
        Object m = snapshot.get("metrics");
        if (m instanceof Map<?, ?> map) {
            Object t = map.get("totalComments");
            if (t instanceof Number n) return n.longValue();
            Object t2 = map.get("T");
            if (t2 instanceof Number n2) return n2.longValue();
        }
        return 0L;
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asText("").trim();
    }

    private static List<String> texts(JsonNode node, String field) {
        List<String> list = new ArrayList<>();
        for (JsonNode n : node.path(field)) {
            String t = n.asText("").trim();
            if (!t.isEmpty()) list.add(t);
        }
        return list;
    }

    private static List<Long> ids(JsonNode node) {
        List<Long> out = new ArrayList<>();
        for (JsonNode n : node.path("evidenceIds")) {
            if (n.isNumber()) out.add(n.asLong());
        }
        return out;
    }

    private static List<ReportModels.Risk> risks(JsonNode node) {
        List<ReportModels.Risk> out = new ArrayList<>();
        for (JsonNode r : node.path("risks")) {
            out.add(new ReportModels.Risk(
                    r.path("title").asText(""),
                    r.path("detail").asText(r.path("reason").asText("")),
                    r.path("severity").asText("MEDIUM")));
        }
        return out;
    }
}
