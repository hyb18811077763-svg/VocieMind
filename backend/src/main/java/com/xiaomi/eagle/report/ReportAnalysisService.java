package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatAgent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 日报解读：读快照、写解读，不取数。
 *
 * <p>模型只做「把已算好的数字讲清楚」，所以提示词里把口径钉死：
 * 只能引用快照中出现的计数与比率、证据 ID 必须来自快照、方向必须与两期差值一致。
 * 这些要求在 {@link ReportValidationService} 里还会再核一遍——提示词是约束，校验才是门禁。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportAnalysisService {

    public static final String PROMPT_VERSION = "report-analysis-v1";

    private final MigratedChatAgent agent;
    private final ReportProperties properties;
    private final AiProperties aiProperties;
    private final ReportConfigService configService;
    private final ObjectMapper objectMapper;

    /** 一次模型尝试的结果：成功给 analysis，失败给 error（可纠正的错误也走这里）。 */
    public record Attempt(ReportModels.ReportAnalysis analysis, String error, String modelVersion,
                          String configVersion, String promptVersion) {
    }

    public Attempt analyze(Map<String, Object> snapshot, String runId) {
        return analyze(snapshot, runId, List.of(), configService.freeze());
    }

    public Attempt analyze(Map<String, Object> snapshot, String runId, List<String> previousErrors) {
        return analyze(snapshot, runId, previousErrors, configService.freeze());
    }

    /**
     * @param previousErrors 上一次被校验打回的原因；带上它重试，模型才知道该改哪一句，
     *                       否则三次重试会得到三份一模一样的错误答案。
     */
    public Attempt analyze(Map<String, Object> snapshot, String runId, List<String> previousErrors,
                           ReportConfig config) {
        if (!agent.ready()) {
            return new Attempt(null, "MODEL_NOT_CONFIGURED", config.modelName(), config.configVersion(),
                    config.promptVersion());
        }
        // 提示词与模型参数都用本轮冻结值：重试期间配置热更新不影响这一轮
        String systemPrompt = config.systemPrompt();
        String input = inputOf(snapshot, previousErrors);
        AiRunContext ctx = context(runId, config);
        long timeout = Math.min(properties.getAnalysisTimeoutMs(), config.timeoutMs());
        JsonNode node;
        try {
            node = agent.callJson("eagle-report", systemPrompt, input, ctx,
                    Math.min(timeout, ctx.remainingMillis()));
        } catch (RuntimeException e) {
            log.warn("report analysis failed run={} err={}", runId, e.getMessage());
            return new Attempt(null, "MODEL_ERROR:" + e.getMessage(), config.modelName(),
                    config.configVersion(), config.promptVersion());
        }
        if (node == null) {
            return new Attempt(null, "MODEL_EMPTY_RESPONSE", config.modelName(), config.configVersion(),
                    config.promptVersion());
        }
        try {
            ReportModels.ReportAnalysis analysis = new ReportModels.ReportAnalysis(
                    text(node, "summary"), text(node, "trend"), risks(node), ids(node), texts(node, "suggestions"));
            // 本期一条评论都没有时，任何「风险项」都是模型编出来的：
            // 校验会以 RISK_WITHOUT_EVIDENCE 打回（真机就是这样把 0 条的日报降级成基础版）。
            // 零样本不许下风险判断，直接收成空清单，正文改说「本期无评论」。
            if (totalComments(snapshot) == 0) {
                analysis = new ReportModels.ReportAnalysis(
                        analysis.summary() == null || analysis.summary().isBlank()
                                ? "本期窗口内没有评论，未做风险与趋势判断。" : analysis.summary(),
                        analysis.trend(), List.of(), List.of(), analysis.suggestions());
            }
            return new Attempt(analysis, null, config.modelName(), config.configVersion(),
                    config.promptVersion());
        } catch (RuntimeException e) {
            return new Attempt(null, "MODEL_BAD_JSON:" + e.getMessage(), config.modelName(),
                    config.configVersion(), config.promptVersion());
        }
    }

    /** 快照里的评论总数；取不到按 0（零样本语义最安全）。 */
    private long totalComments(Map<String, Object> snapshot) {
        if (snapshot == null) {
            return 0;
        }
        Object metrics = snapshot.get("metrics");
        if (metrics instanceof Map<?, ?> map) {
            Object t = map.get("T");
            if (t == null) {
                t = map.get("totalComments");
            }
            try {
                return t == null ? 0 : Long.parseLong(String.valueOf(t));
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return 0;
    }

    /** 报告任务没有会话，单独造一个只用于预算与超时的上下文。 */
    private AiRunContext context(String runId, ReportConfig config) {
        long budget = Math.min(properties.getAnalysisTimeoutMs(), config.timeoutMs());
        // 带上冻结的配置快照：模型层从这里取 model/temperature/maxTokens，不再回读可变配置
        return new AiRunContext("report:" + runId, "report-job", null, System.currentTimeMillis(),
                budget, budget + 5_000L, 0, 2, event -> {
        }, configService.snapshotOf(config));
    }

    private String inputOf(Map<String, Object> snapshot, List<String> previousErrors) {
        // 顺序有意义：factsDigest 必须排在 JSON 最前面，超长截断时先丢的是证据原文而不是口径
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("factsDigest", digest(snapshot));
        input.put("metrics", snapshot.get("metrics"));
        input.put("metricStatus", snapshot.get("metricStatus"));
        input.put("metricNotes", snapshot.get("metricNotes"));
        input.put("comparison", snapshot.get("comparison"));
        input.put("range", snapshot.get("range"));
        input.put("tags", crop(snapshot.get("tags"), properties.getMaxTagBuckets()));
        input.put("trend", crop(snapshot.get("trend"), 14));
        input.put("skus", crop(snapshot.get("skus"), 8));
        input.put("evidence", slimEvidence(snapshot.get("evidence")));
        input.put("alerts", crop(snapshot.get("alerts"), 5));
        input.put("headline", snapshot.get("headline"));
        input.put("zeroComments", snapshot.get("zeroComments"));
        if (previousErrors != null && !previousErrors.isEmpty()) {
            input.put("previousRejections", previousErrors.subList(0, Math.min(6, previousErrors.size())));
        }
        try {
            String json = objectMapper.writeValueAsString(input);
            return json.length() > 24_000 ? json.substring(0, 24_000) : json;
        } catch (Exception e) {
            throw new IllegalStateException("快照序列化失败", e);
        }
    }

    /** 证据只给识别信息，评论原文不进提示词——它最容易把 JSON 顶爆。 */
    private List<Map<String, Object>> slimEvidence(Object value) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!(value instanceof List<?> list)) {
            return rows;
        }
        int limit = Math.min(list.size(), Math.max(properties.getMaxEvidence(), 5));
        for (int i = 0; i < limit; i++) {
            if (!(list.get(i) instanceof Map<?, ?> row)) {
                continue;
            }
            Map<String, Object> slim = new LinkedHashMap<>();
            slim.put("id", row.get("id"));
            slim.put("sku", row.get("sku"));
            slim.put("sentimentLabel", row.get("sentimentLabel"));
            slim.put("commentDate", row.get("commentDate"));
            slim.put("tagName", row.get("tagName"));
            rows.add(slim);
        }
        return rows;
    }

    private List<?> crop(Object value, int limit) {
        if (value instanceof List<?> list && list.size() > limit) {
            return list.subList(0, limit);
        }
        return value instanceof List<?> list ? list : List.of();
    }

    /**
     * 把关键数字先写成一句人话给模型抄。
     *
     * <p>没有这段时模型会自己拿 badCount 除 totalComments（历史上就出过 40.00% 这种错），
     * 数字校验虽然能拦住，但会把一次正常生成降级成 BASIC。
     */
    @SuppressWarnings("unchecked")
    private String digest(Map<String, Object> snapshot) {
        Map<String, Object> metrics = asMap(snapshot.get("metrics"));
        Map<String, Object> status = asMap(snapshot.get("metricStatus"));
        Map<String, Object> comparison = asMap(snapshot.get("comparison"));
        Map<String, Object> range = asMap(snapshot.get("range"));
        StringBuilder text = new StringBuilder();
        StringBuilder sentence = new StringBuilder();
        Object authoritative = snapshot.get("factsSentence");
        if (authoritative != null && !String.valueOf(authoritative).isBlank()) {
            // 权威事实句由取数层生成（含「不可用（N/A）」这类状态），模型照抄即可
            sentence.append(String.valueOf(authoritative).trim());
        } else {
            sentence.append("本期评论 ").append(countText(metrics.get("totalComments"), status.get("totalComments")))
                    .append("，负面 ").append(countText(metrics.get("badCount"), status.get("badCount")))
                    .append("，差评率 ").append(rateText(metrics.get("badRate"), status.get("badRate")))
                    .append("。");
        }
        if (Boolean.TRUE.equals(comparison.get("available"))) {
            sentence.append("较对比期").append(deltaText(comparison.get("badRateDelta"))).append("。");
        }
        sentence.append("指标状态：").append(statusSummary(status)).append("。");
        text.append("factsSentence（summary 首句必须原样使用）：").append(sentence).append("\n");
        text.append("本期（").append(range.get("start")).append(" ~ ").append(range.get("end")).append("）")
                .append("评论 ").append(countText(metrics.get("totalComments"), status.get("totalComments")))
                .append("，差评 ").append(countText(metrics.get("badCount"), status.get("badCount")))
                .append("，差评率 ").append(rateText(metrics.get("badRate"), status.get("badRate")))
                .append("，PSI ").append(rateText(metrics.get("psi"), "N/A")).append("。");
        if (Boolean.TRUE.equals(comparison.get("available"))) {
            Map<String, Object> previous = asMap(comparison.get("previous"));
            text.append("对比期差评率 ").append(rateText(previous.get("badRate"), "N/A")).append("，")
                    .append("变化 ").append(comparison.get("badRateDelta") == null ? "不可比"
                            : comparison.get("badRateDelta") + " 个百分点").append("。");
        } else {
            text.append("没有可比对比期，禁止使用「较上期/环比」这类表述。");
        }
        Object tagsValue = snapshot.get("tags");
        if (tagsValue instanceof List<?> tags && !tags.isEmpty()) {
            text.append("问题分布前几位：");
            int limit = Math.min(3, tags.size());
            for (int i = 0; i < limit; i++) {
                Map<String, Object> tag = asMap(tags.get(i));
                text.append(tag.get("tagName")).append(" 负面 ").append(tag.get("negativeCount"))
                        .append(" 条（占全部负面 ").append(pctText(tag.get("sharePct"))).append("）");
                text.append(i == limit - 1 ? "。" : "；");
            }
        }
        text.append("可用比率：");
        List<String> rates = new ArrayList<>();
        collectRate(rates, metrics.get("badRate"));
        collectRate(rates, metrics.get("goodRate"));
        collectRate(rates, metrics.get("psi"));
        Map<String, Object> previousMetrics = asMap(comparison.get("previous"));
        collectRate(rates, previousMetrics.get("badRate"));
        collectRate(rates, previousMetrics.get("goodRate"));
        collectRate(rates, comparison.get("badRateDelta"));
        if (tagsValue instanceof List<?> tagRows) {
            for (Object item : tagRows) {
                collectRate(rates, asMap(item).get("sharePct"));
                collectRate(rates, asMap(item).get("tagBadRate"));
            }
        }
        text.append(String.join("、", rates)).append("。");

        Object evidenceValue = snapshot.get("evidence");
        if (evidenceValue instanceof List<?> evidence && !evidence.isEmpty()) {
            text.append("可引用证据 ID：");
            for (int i = 0; i < Math.min(5, evidence.size()); i++) {
                text.append(asMap(evidence.get(i)).get("id"));
                text.append(i == Math.min(5, evidence.size()) - 1 ? "。" : "、");
            }
        }
        return text.toString();
    }

    /** 「算不出来」与「算出来是 0」必须在文字上区分开：前者写状态，后者写 0。 */
    private String countText(Object value, Object status) {
        if (value instanceof Number number) {
            return number.longValue() + " 条";
        }
        return "不可用（" + state(status) + "）";
    }

    private String rateText(Object value, Object status) {
        if (value instanceof Number number) {
            return String.format(java.util.Locale.ROOT, "%.2f%%", number.doubleValue());
        }
        return "不可用（" + ("N/A".equals(status) ? "N/A" : state(status)) + "）";
    }

    private String pctText(Object value) {
        return value instanceof Number number
                ? String.format(java.util.Locale.ROOT, "%.2f%%", number.doubleValue()) : "不可用";
    }

    private String state(Object status) {
        return status == null || String.valueOf(status).isBlank() ? "UNKNOWN" : String.valueOf(status);
    }

    private String deltaText(Object value) {
        if (!(value instanceof Number number)) {
            return "不可比";
        }
        double delta = number.doubleValue();
        if (Math.abs(delta) <= 0.2d) {
            return "基本持平";
        }
        return (delta > 0 ? "上升 " : "下降 ") + String.format(java.util.Locale.ROOT, "%.2f", Math.abs(delta))
                + " 个百分点";
    }

    /** 状态摘要：只列非 OK 的项，模型据此知道哪些数不能写。 */
    private String statusSummary(Map<String, Object> status) {
        List<String> abnormal = new ArrayList<>();
        for (Map.Entry<String, Object> entry : status.entrySet()) {
            String code = entry.getValue() == null ? "" : String.valueOf(entry.getValue());
            if (code.isEmpty() || "OK".equals(code) || "ZERO".equals(code)) {
                continue;
            }
            abnormal.add(entry.getKey() + "=" + code);
        }
        return abnormal.isEmpty() ? "全部可用（OK/ZERO）" : String.join("、", abnormal);
    }

    private void collectRate(List<String> rates, Object value) {
        String text = value == null ? "" : String.valueOf(value).trim();
        if (text.isEmpty() || "null".equals(text)) {
            return;
        }
        String percent = text.endsWith("%") ? text : text + "%";
        if (!rates.contains(percent)) {
            rates.add(percent);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asText("");
    }

    private List<String> texts(JsonNode node, String field) {
        List<String> out = new ArrayList<>();
        JsonNode value = node.get(field);
        if (value != null && value.isArray()) {
            value.forEach(item -> {
                String text = item.isTextual() ? item.asText() : item.toString();
                if (text != null && !text.isBlank()) {
                    out.add(text.trim());
                }
            });
        }
        return out;
    }

    private List<ReportModels.Risk> risks(JsonNode node) {
        List<ReportModels.Risk> out = new ArrayList<>();
        JsonNode value = node.get("risks");
        if (value == null || !value.isArray()) {
            return out;
        }
        for (JsonNode item : value) {
            if (item.isTextual()) {
                out.add(new ReportModels.Risk(item.asText(), item.asText(), "medium"));
                continue;
            }
            String title = item.path("title").asText("");
            String detail = item.path("detail").asText("");
            if (title.isBlank() && detail.isBlank()) {
                continue;
            }
            out.add(new ReportModels.Risk(title.isBlank() ? detail : title, detail, severity(item)));
        }
        return out;
    }

    private String severity(JsonNode item) {
        String raw = item.path("severity").asText("medium").toLowerCase();
        return switch (raw) {
            case "high", "critical", "严重", "高" -> "high";
            case "low", "轻微", "低" -> "low";
            default -> "medium";
        };
    }

    private List<Long> ids(JsonNode node) {
        List<Long> out = new ArrayList<>();
        JsonNode value = node.get("evidenceIds");
        if (value == null || !value.isArray()) {
            return out;
        }
        for (JsonNode item : value) {
            if (item.isNumber()) {
                out.add(item.asLong());
            } else if (item.isTextual() && item.asText().matches("\\d+")) {
                out.add(Long.parseLong(item.asText()));
            }
        }
        return out;
    }

    private String modelVersion() {
        return aiProperties.getModel() + "|temperature=" + aiProperties.getTemperature()
                + "|maxTokens=" + aiProperties.getMaxOutputTokens();
    }

    private String configVersion() {
        return "local|" + aiProperties.getModel() + "|" + aiProperties.getEndpointPath();
    }
}
