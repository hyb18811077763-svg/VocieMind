package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 自动周报解读服务。AgentScope 读取冻结快照并生成候选 JSON，发布前由 Java 验收。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportAnalysisService {

    public static final String PROMPT_VERSION = "report-analysis-v1";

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
            return failedAttempt(config, "REPORT_MODEL_UNAVAILABLE");
        }
        try {
            // ① 只交付冻结快照给无工具 Agent。周报任务负责有限重试和基础版降级。
            var timeout = Duration.ofMillis(Math.max(1, config.timeoutMs()));
            var options = GenerateOptions.builder()
                    .temperature(config.temperature()).maxTokens(config.maxOutputTokens()).stream(false)
                    .additionalBodyParam("response_format", Map.of("type", "json_object")).build();
            String baseUrl = configService.getDeepseekBaseUrl().trim().replaceFirst("/+$", "").replaceFirst("/v1$", "");
            var model = OpenAIChatModel.builder().apiKey(apiKey).modelName(config.modelName())
                    .baseUrl(baseUrl).endpointPath("/v1/chat/completions")
                    .stream(false).generateOptions(options).build();
            var agent = ReActAgent.builder().name("voicemind-weekly-report")
                    .sysPrompt(config.systemPrompt()).toolkit(new Toolkit()).model(model).maxIters(1)
                    .generateOptions(options)
                    .modelExecutionConfig(ExecutionConfig.builder().maxAttempts(1).timeout(timeout).build())
                    .build();
            var runtime = RuntimeContext.builder().sessionId(runId).build();
            var answer = agent.call(buildPromptInput(snapshot, previousErrors), runtime).block(timeout);
            String content = answer == null ? "" : answer.getTextContent();
            if (content == null || content.isBlank()) {
                return failedAttempt(config, "REPORT_MODEL_EMPTY");
            }
            JsonNode node = objectMapper.readTree(content);
            ReportModels.ReportAnalysis analysis = new ReportModels.ReportAnalysis(
                    text(node, "summary"), text(node, "trend"), risks(node), ids(node), texts(node, "suggestions"));
            if (node == null || !node.isObject()) {
                return failedAttempt(config, "REPORT_MODEL_INVALID_JSON");
            }
            if (totalComments(snapshot) == 0) {
                analysis = new ReportModels.ReportAnalysis(
                        analysis.summary().isBlank() ? "本期窗口内没有评论，未做风险与趋势判断。" : analysis.summary(),
                        analysis.trend(), List.of(), List.of(), analysis.suggestions());
            }
            return new Attempt(analysis, null, config.modelName(), config.configVersion(), config.promptVersion());
        } catch (Exception e) {
            log.warn("周报解读失败 runId={} type={}", runId, e.getClass().getSimpleName());
            return failedAttempt(config, "REPORT_MODEL_FAILED");
        }
    }

    private static Attempt failedAttempt(ReportConfig config, String code) {
        return new Attempt(null, code, config.modelName(), config.configVersion(), config.promptVersion());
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
