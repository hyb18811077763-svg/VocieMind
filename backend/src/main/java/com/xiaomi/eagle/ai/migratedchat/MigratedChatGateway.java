package com.xiaomi.eagle.ai.migratedchat;

import com.xiaomi.eagle.ai.AiDemoModels;
import com.xiaomi.eagle.ai.AiEvidenceAssembler;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.AnalysisResult;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.PendingDraft;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RouteDraft;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RoutePlan;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Status;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Template;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 迁移链路网关：控制器只调这一个方法，拿到的仍是既有 {@link AiDemoModels.NlResponse}。
 *
 * <p>为什么保持返回既有响应类型：SSE 事件契约、持久化结构、前端组件都不改一行，
 * 迁移只换「后端怎么想」，不换「接口怎么说话」。开关关闭、模型未配置、意图不支持时
 * 一律返回空，控制器回落原引擎，迁移风险被限制在这一个分支里。
 *
 * <p>执行顺序固定：路由 → 计划（含补参） → 分析（工具链） → 门禁 → 组装。
 * 每一步的产物都可单独回查（计划版本、工具审计、限制说明）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MigratedChatGateway {

    private final MigratedChatProperties properties;
    private final MigratedChatAgent agent;
    private final MigratedRouter router;
    private final MigratedRoutePlanBuilder planBuilder;
    private final MigratedClarificationService clarification;
    private final MigratedAnalysisService analysisService;
    private final MigratedResultGateService resultGate;
    private final AiEvidenceAssembler evidenceAssembler;

    /**
     * @return 空表示「本条问题不走迁移链路」，控制器必须回落原引擎
     */
    public Optional<AiDemoModels.NlResponse> execute(String question, LocalDate businessDate,
                                                     AiDemoModels.AskContext askContext, String history,
                                                     AiRunContext ctx, String conversationId) {
        if (!properties.isEnabled() || !agent.ready()) {
            return Optional.empty();
        }
        if (!StringUtils.hasText(question) || question.length() > properties.getMaxQuestionLength()) {
            return Optional.empty();
        }
        PendingDraft pending = clarification.pending(conversationId).orElse(null);
        RouteDraft draft = router.route(question, trimHistory(history), pending,
                "以数据集实际区间为准", ctx);
        if (draft == null || draft.template() == null || draft.template() == Template.UNKNOWN) {
            // 不支持的问法交给原引擎：它对「三类建议问法之外」的拒答文案已经验收过。
            return Optional.empty();
        }
        if (ctx.cancelled()) {
            return Optional.empty();
        }
        MigratedRoutePlanBuilder.Outcome outcome = planBuilder.build(draft, pending, question,
                ctx.sessionId(), ctx.requestId(), ctx, businessDate,
                askContext == null ? null : askContext.getSku(),
                askContext == null ? null : askContext.getDatasetKey());
        if (outcome.plan() == null) {
            if (!StringUtils.hasText(outcome.clarification())) {
                return Optional.empty();
            }
            return Optional.of(clarificationResponse(question, draft, pending, outcome.clarification()));
        }
        RoutePlan plan = outcome.plan();
        MigratedAnalysisService.Outcome analysis = analysisService.analyze(plan, question,
                trimHistory(history), ctx);
        AnalysisResult analysisResult = analysis.result();
        if (analysisResult.status() == Status.FAILED) {
            // 模型失败且一条数据都没取到：交给原引擎兜底，不在迁移链路里硬编一个「失败」答案。
            log.info("migrated-chat.fallback requestId={} reason=NO_MODEL_OR_NO_FACT", ctx.requestId());
            return Optional.empty();
        }
        MigratedResultGateService.Gated gated = resultGate.check(analysisResult, plan, analysis.session().store());
        if (!gated.usable()) {
            return Optional.empty();
        }
        return Optional.of(response(question, plan, analysisResult, gated, analysis.session()));
    }

    // ------------------------------------------------------------------ 组装

    /**
     * 迁移模板 → 证据图用的意图名。
     * 只决定画排名条、标签饼还是趋势线，不改路由模板本身。
     */
    static String chartIntent(Template template) {
        if (template == null) {
            return "OVERVIEW";
        }
        return switch (template) {
            case PRODUCT_RANKING -> "RANKING";
            case TAG_BREAKDOWN -> "NEGATIVE_REASON";
            case SINGLE_TREND, TREND_THEN_REASONS, COMPARISON -> "TREND";
            case STAT_SUMMARY, COMMENT_LIST, UNKNOWN -> "OVERVIEW";
        };
    }

    private AiDemoModels.NlResponse clarificationResponse(String question, RouteDraft draft,
                                                          PendingDraft pending, String clarify) {
        Map<String, Object> encoded = clarification.encode(draft, question, pending);
        return AiDemoModels.NlResponse.builder()
                .intent(draft.template().name())
                .utterance(question)
                .question(question)
                .headline(clarify)
                .conclusion(clarify)
                .answerText(clarify)
                .status(Status.NEED_CLARIFICATION.name())
                .provider("migrated-chat")
                .pendingRoute(encoded)
                .points(List.of())
                .evidencePoints(List.of())
                .causes(List.of())
                .quotes(List.of())
                .sources(List.of())
                .build();
    }

    private AiDemoModels.NlResponse response(String question, RoutePlan plan, AnalysisResult result,
                                             MigratedResultGateService.Gated gated,
                                             MigratedToolSession session) {
        List<String> sourceLines = session.records().stream()
                .filter(r -> "OK".equals(r.status()))
                .map(r -> r.tool() + " 耗时 " + r.elapsedMs() + "ms")
                .distinct()
                .toList();
        List<AiDemoModels.Source> sources = new ArrayList<>();
        for (MigratedChatModels.ToolCallRecord record : session.records()) {
            Map<String, Object> query = new LinkedHashMap<>();
            query.put("status", record.status());
            query.put("elapsedMs", record.elapsedMs());
            sources.add(AiDemoModels.Source.builder().api(record.tool()).query(query).build());
        }
        List<AiDemoModels.Quote> quotes = quotesOf(gated.evidenceRows());
        String intent = plan.template() == null ? "MIGRATED" : plan.template().name();
        // 图表组装只认识 RANKING / NEGATIVE_REASON / TREND / OVERVIEW。
        // 模板名直接传进去，排名和标签分布不会出图。
        AiDemoModels.EvidenceBlock block = evidenceAssembler.build(chartIntent(plan.template()),
                plan.scope().productName(), plan.scope().start(), plan.scope().end(),
                gated.metrics(), quotes, sourceLines);

        List<String> evidencePoints = new ArrayList<>(gated.findings());
        evidencePoints.addAll(gated.limitations().stream()
                .map(l -> "限制：" + l)
                .toList());
        List<String> points = new ArrayList<>();
        for (Map<String, Object> row : gated.ranking()) {
            points.add(row.get("rank") + ". " + row.get("name") + "：差评率 " + row.get("badRate")
                    + "%，评论 " + row.get("total") + " 条");
        }
        for (Map<String, Object> row : gated.tags()) {
            String tail = Boolean.TRUE.equals(row.get("tagOnlyNegative"))
                    // 分母等于分子时不报 100%，这在页面上等于没信息量，还容易被读成「全部差评」。
                    ? "，该标签只出现在负面评论中"
                    : "，该标签差评率 " + row.get("tagBadRate") + "%";
            points.add("标签 " + row.get("tagName") + "：负向 " + row.get("negativeCount") + " 条，占全部负面评论 "
                    + row.get("sharePct") + "%（" + row.get("negativeCount") + "/" + row.get("negativeTotal")
                    + "）" + tail);
        }

        Map<String, Object> metrics = new LinkedHashMap<>(gated.metrics());
        Map<String, Object> comparison = comparisonOf(result);
        if (comparison != null) {
            metrics.put("comparison", comparison);
        }
        return AiDemoModels.NlResponse.builder()
                .intent(intent)
                .utterance(question)
                .question(question)
                .headline(gated.answer())
                .conclusion(gated.answer())
                .answerText(gated.answer())
                .riskLevel(riskOf(gated.metrics()))
                .metrics(metrics)
                .evidence(block)
                .evidencePoints(evidencePoints)
                .points(points)
                .causes(gated.tags().stream().map(t -> String.valueOf(t.get("tagName"))).toList())
                .quotes(quotes)
                .sources(sources)
                .toolCalls(toolCalls(session))
                // 逐项交付与趋势/标签的结构化字段：前端据此只展示通过的部分并说明缺失原因。
                .deliverables(gated.deliverables())
                .chartData(chartDataOf(gated.chart()))
                .tagStats(gated.tagStats())
                .skuName(plan.scope().productName())
                .productId(plan.scope().productId())
                .windowStart(plan.scope().start() == null ? null : plan.scope().start().toString())
                .windowEnd(plan.scope().end() == null ? null : plan.scope().end().toString())
                // 实际查询范围与数据集一起回传：页面上必须能看出「这句话统计的是哪几天、哪个数据集」
                .rangeLabel((plan.scope().start() == null ? "-" : plan.scope().start().toString())
                        + "~" + (plan.scope().end() == null ? "-" : plan.scope().end().toString())
                        + " · " + (plan.scope().datasetKey() == null
                        ? com.xiaomi.eagle.search.es.DatasetScope.configured() : plan.scope().datasetKey()))
                .status(gated.status().name())
                .provider("migrated-chat")
                .corrected(gated.limitations().stream().anyMatch(l -> l.contains("重算") || l.contains("改回")))
                .build();
    }

    /** 工具轨迹进响应：运行记录页与前端过程条都用它，字段与既有 ToolCall 一致。 */
    private List<AiDemoModels.ToolCall> toolCalls(MigratedToolSession session) {
        List<AiDemoModels.ToolCall> calls = new ArrayList<>();
        for (MigratedChatModels.ToolCallRecord record : session.records()) {
            calls.add(AiDemoModels.ToolCall.builder()
                    .name(record.tool())
                    .arguments(record.arguments())
                    .ok("OK".equals(record.status()))
                    .dataSource(record.dataSource())
                    .build());
        }
        return calls;
    }

    private List<AiDemoModels.Quote> quotesOf(List<Map<String, Object>> rows) {
        List<AiDemoModels.Quote> quotes = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (quotes.size() >= 3) {
                break;
            }
            Object id = row.get("id");
            quotes.add(AiDemoModels.Quote.builder()
                    .id(id instanceof Number n ? n.longValue() : null)
                    .productTitle(stringOf(row.get("productTitle"), stringOf(row.get("sku"), "")))
                    .sentimentLabel(stringOf(row.get("sentimentLabel"), "差评"))
                    .content(stringOf(row.get("content"), ""))
                    .tagName(firstTag(row.get("tags")))
                    .commentDate(dateOf(row.get("publishTime")))
                    .build());
        }
        return quotes;
    }

    /**
     * 把工具返回的走势序列转成前端迷你图能直接吃的结构：
     * categories = 周期，series = 差评率与负面评论数两组，不在前端改数。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> chartDataOf(Map<String, Object> chart) {
        if (chart == null || chart.isEmpty()) {
            return null;
        }
        Object raw = chart.get("series");
        if (!(raw instanceof List<?> rows) || rows.isEmpty()) {
            return null;
        }
        List<String> categories = new ArrayList<>();
        List<Object> rates = new ArrayList<>();
        List<Object> counts = new ArrayList<>();
        for (Object row : rows) {
            if (!(row instanceof Map<?, ?> map)) {
                continue;
            }
            Map<String, Object> point = (Map<String, Object>) map;
            categories.add(String.valueOf(point.get("period")));
            rates.add(point.get("badRate"));
            counts.add(point.get("badCount"));
        }
        if (categories.isEmpty()) {
            return null;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("type", "line");
        data.put("title", "差评率走势");
        data.put("unit", "%");
        data.put("countUnit", "条");
        data.put("dualAxis", true);
        data.put("categories", categories);
        data.put("granularity", chart.get("granularity"));
        data.put("series", List.of(
                Map.of("name", "差评率", "data", rates),
                Map.of("name", "负面评论数", "data", counts)));
        return data;
    }

    private Map<String, Object> comparisonOf(AnalysisResult result) {
        Object value = result.metrics() == null ? null : result.metrics().get("comparison");
        if (value instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> cast = (Map<String, Object>) map;
            return cast;
        }
        return null;
    }

    /** 风险等级只看差评率：>8 高，>3 中，其余低；没有指标就不给徽章。 */
    private String riskOf(Map<String, Object> metrics) {
        Object raw = metrics == null ? null : metrics.get("badRate");
        if (!(raw instanceof Number n)) {
            return null;
        }
        double rate = n.doubleValue();
        if (rate > 8d) {
            return "high";
        }
        return rate > 3d ? "medium" : "low";
    }

    private String firstTag(Object raw) {
        if (raw instanceof List<?> list && !list.isEmpty()) {
            return list.get(0) == null ? null : String.valueOf(list.get(0));
        }
        return null;
    }

    private String dateOf(Object raw) {
        if (raw == null) {
            return null;
        }
        String text = String.valueOf(raw);
        return text.length() >= 10 ? text.substring(0, 10) : text;
    }

    private String stringOf(Object raw, String fallback) {
        if (raw == null || !StringUtils.hasText(String.valueOf(raw))) {
            return fallback;
        }
        return String.valueOf(raw);
    }

    /** 历史只带最近若干轮：整段历史塞进提示词会把本轮问题和旧问题混在一起。 */
    private String trimHistory(String history) {
        if (!StringUtils.hasText(history)) {
            return "";
        }
        String[] lines = history.split("\n");
        int max = Math.max(2, properties.getHistoryTurns() * 2);
        if (lines.length <= max) {
            return history;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = lines.length - max; i < lines.length; i++) {
            sb.append(lines[i]).append('\n');
        }
        return sb.toString();
    }
}
