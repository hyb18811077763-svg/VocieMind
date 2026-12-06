package com.xiaomi.eagle.ai.v2.spring;

import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.ConditionalTriggerGate;
import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricModels;
import com.xiaomi.eagle.metrics.MetricPolicy;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.metrics.MetricStatus;
import com.xiaomi.eagle.query.EvidenceCriteria;
import com.xiaomi.eagle.query.EvidenceService;
import com.xiaomi.eagle.query.QueryContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 第七层 V2 · G3 7 个轻量 Java Tools + finalize_answer。
 *
 * <p>全部直接注入 G2 冻结的不可变 {@link QueryContext} 调用第六层
 * {@link MetricService} / {@link MetricPolicy} / {@link EvidenceService}，不查询旧表、不自定口径。
 * <ul>
 *   <li>T001 {@code get_trend}：输出逐日趋势 + {@link MetricPolicy} 三态变化判定；</li>
 *   <li>T002 {@code get_negative_reasons}：条件任务受 G3 实时前置校验保护（前置未完成拒绝、
 *       FALSE → NOT_TRIGGERED、UNDETERMINED → UNDETERMINED、TRUE 才查 Top5 标签 + 证据）。</li>
 * </ul>
 */
public class V2L6Toolbox {

    static final List<String> CORE_METRIC_IDS = List.of(
            MetricContract.MetricId.T.id(),
            MetricContract.MetricId.C.id(),
            MetricContract.MetricId.N.id(),
            MetricContract.MetricId.K.id(),
            MetricContract.MetricId.POSITIVE.id(),
            MetricContract.MetricId.NEUTRAL.id(),
            MetricContract.MetricId.NEGATIVE.id(),
            MetricContract.MetricId.UNCONFIRMED.id(),
            MetricContract.MetricId.PSI.id(),
            MetricContract.MetricId.RATIO_N_T.id(),
            MetricContract.MetricId.RATIO_N_C.id(),
            MetricContract.MetricId.RATIO_P_C.id());

    private final V2ToolSession session;
    private final MetricService metricService;
    private final MetricPolicy metricPolicy;
    private final EvidenceService evidenceService;
    private final ConditionalTriggerGate conditionalGate;

    public V2L6Toolbox(V2ToolSession session, MetricService metricService,
                       MetricPolicy metricPolicy, EvidenceService evidenceService,
                       ConditionalTriggerGate conditionalGate) {
        this.session = session;
        this.metricService = metricService;
        this.metricPolicy = metricPolicy;
        this.evidenceService = evidenceService;
        this.conditionalGate = conditionalGate == null ? new ConditionalTriggerGate() : conditionalGate;
    }

    @Tool(name = "get_trend", description = "T001：按冻结范围查询逐日评论量与负面趋势，并返回较上一周期的 MetricPolicy 判定（TRUE/FALSE/UNDETERMINED）")
    public String getTrend(
            @ToolParam(name = "granularity", required = false, description = "粒度，默认 day") String granularity) {
        String g = granularity == null || granularity.isBlank() ? "day" : granularity.trim().toLowerCase(Locale.ROOT);
        Map<String, Object> args = Map.of("granularity", g);
        return session.execute("get_trend", "l6:trend:" + g, args, () -> {
            QueryContext ctx = session.route().context();
            MetricService.MetricRequest req = new MetricService.MetricRequest(CORE_METRIC_IDS, List.of(), g, true, false);
            MetricModels.MetricComputation current = metricService.compute(ctx, req);
            MetricModels.MetricComputation previous = metricService.previous(ctx, req);
            MetricPolicy.PolicyVerdict verdict = metricPolicy.evaluateRise(
                    current, previous, MetricContract.MetricId.RATIO_N_C);

            AiExecutionState state = session.state();
            state.recordPrimaryComputation(current);
            state.recordPreviousComputation(previous);
            state.recordTrendPolicy(verdict);
            state.markTaskExecuted("TREND");
            Map<String, Object> summaryMetrics = extractMetrics(current);
            state.putTrustedMetrics(summaryMetrics);

            List<Map<String, Object>> points = new ArrayList<>();
            for (MetricModels.DayPoint p : current.points()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("date", p.date() == null ? null : p.date().toString());
                row.put("total", p.total());
                row.put("confirmed", p.confirmed());
                row.put("negative", p.negative());
                points.add(row);
            }
            Map<String, Object> chart = new LinkedHashMap<>();
            chart.put("type", "line");
            chart.put("key", "l6-daily");
            chart.put("title", "逐日评论量（L6 同范围口径）");
            chart.put("points", points);
            chart.put("resultVersion", current.snapshot().resultVersion());
            state.addChartSeries(chart);

            if (session.context() != null) {
                session.context().emit("condition_evaluated", Map.of(
                        "ruleId", AiV2Models.ConditionalOutcome.RULE_T002,
                        "policyVerdict", verdict.verdict().name(),
                        "reasons", verdict.reasons()));
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("tool", "get_trend");
            out.put("resultVersion", current.snapshot().resultVersion());
            out.put("metrics", summaryMetrics);
            out.put("pointsCount", points.size());
            out.put("points", points);
            out.put("policyVerdict", verdict.verdict().name());
            out.put("policyDelta", verdict.delta());
            out.put("policyReasons", verdict.reasons());
            return out;
        });
    }

    @Tool(name = "get_negative_reasons", description = "T002：查询负面多标签 Top 5 与代表性差评证据；条件任务必须先完成 get_trend 且判定为 TRUE 才可放行")
    public String getNegativeReasons(
            @ToolParam(name = "limit", required = false, description = "返回 Top 标签数上限，默认 5") Integer limit) {
        int topN = limit == null ? 5 : Math.max(1, Math.min(limit, 10));
        Map<String, Object> args = Map.of("limit", topN);
        return session.execute("get_negative_reasons", "l6:tags:top" + topN, args, () -> {
            AiV2Models.PinnedRoute route = session.route();
            AiExecutionState state = session.state();
            boolean conditional = route.intent() != null && route.intent().conditional();

            if (conditional) {
                if (!state.trendCompleted()) {
                    return Map.of(
                            "error", "PRECONDITION_NOT_MET",
                            "message", "条件任务需先完成 T001(get_trend) 并取得 MetricPolicy 判定后，才能申请 T002");
                }
                MetricPolicy.PolicyVerdict verdict = state.trendPolicyVerdict();
                if (verdict == null || verdict.verdict() == MetricPolicy.Verdict.UNDETERMINED) {
                    List<String> reasons = verdict == null ? List.of("缺少趋势策略判定") : verdict.reasons();
                    AiV2Models.ConditionalOutcome outcome = conditionalGate.decide(
                            AiV2Models.ConditionalOutcome.RULE_T002,
                            ConditionalTriggerGate.Truth.UNDETERMINED,
                            metricPolicy.version(), reasons, state, "l6:t002");
                    state.addConditional(outcome);
                    Map<String, Object> blocked = new LinkedHashMap<>();
                    blocked.put("triggered", false);
                    blocked.put("verdict", outcome.verdict());
                    blocked.put("reason", outcome.reason());
                    return blocked;
                }
                if (verdict.verdict() == MetricPolicy.Verdict.FALSE) {
                    AiV2Models.ConditionalOutcome outcome = conditionalGate.decide(
                            AiV2Models.ConditionalOutcome.RULE_T002,
                            ConditionalTriggerGate.Truth.FALSE,
                            metricPolicy.version(), verdict.reasons(), state, "l6:t002");
                    state.addConditional(outcome);
                    Map<String, Object> blocked = new LinkedHashMap<>();
                    blocked.put("triggered", false);
                    blocked.put("verdict", outcome.verdict());
                    blocked.put("reason", outcome.reason());
                    return blocked;
                }
            }

            QueryContext ctx = route.context();
            MetricService.MetricRequest req = new MetricService.MetricRequest(CORE_METRIC_IDS, List.of(), "day", true, true);
            MetricModels.MetricComputation computation = metricService.compute(ctx, req);
            state.recordPrimaryComputation(computation);
            Map<String, Object> summaryMetrics = extractMetrics(computation);
            state.putTrustedMetrics(summaryMetrics);

            List<Map<String, Object>> topTags = new ArrayList<>();
            long negTotal = computation.snapshot().negative();
            computation.tags().stream()
                    .filter(t -> t.negative() > 0)
                    .sorted(Comparator.comparingLong(MetricModels.TagBucket::negative).reversed())
                    .limit(topN)
                    .forEach(t -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("tagId", t.tagId());
                        row.put("tagName", t.name());
                        row.put("tagPath", t.path());
                        row.put("negativeCount", t.negative());
                        row.put("tagTotal", t.total());
                        row.put("sharePct", negTotal == 0 ? null : MetricService.ratio(t.negative(), negTotal));
                        row.put("tagBadRate", t.total() == 0 ? null : MetricService.ratio(t.negative(), t.total()));
                        topTags.add(row);
                    });
            state.setNegativeTags(topTags);

            EvidenceService.EvidencePage page = evidenceService.find(
                    ctx, EvidenceCriteria.of("N", List.of(), -1, null, 1, 5),
                    computation.snapshot().resultVersion());
            List<Map<String, Object>> evRows = new ArrayList<>();
            List<String> evIds = new ArrayList<>();
            for (EvidenceService.EvidenceItem item : page.items()) {
                evRows.add(evidenceToMap(item));
                evIds.add(String.valueOf(item.commentId()));
            }
            state.addEvidenceRows(evRows, evIds);

            if (conditional) {
                MetricPolicy.PolicyVerdict verdict = state.trendPolicyVerdict();
                String reason = verdict == null || verdict.reasons().isEmpty()
                        ? "条件成立，已执行质量原因分析" : String.join("；", verdict.reasons());
                state.addConditional(new AiV2Models.ConditionalOutcome(
                        AiV2Models.ConditionalOutcome.RULE_T002,
                        AiV2Models.ConditionalOutcome.TRIGGERED,
                        reason,
                        metricPolicy.version(),
                        verdict == null ? List.of() : verdict.reasons()));
                state.markTaskExecuted("TREND_THEN_REASONS");
            }
            state.markTaskExecuted("NEGATIVE_REASON");
            if (!conditional && state.executedTasks().contains("TREND")) {
                state.markTaskExecuted("TREND_THEN_REASONS");
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("triggered", true);
            out.put("verdict", AiV2Models.ConditionalOutcome.TRIGGERED);
            out.put("resultVersion", computation.snapshot().resultVersion());
            out.put("topTags", topTags);
            out.put("evidenceIds", evIds);
            out.put("evidence", evRows);
            return out;
        });
    }

    @Tool(name = "summarize_metrics", description = "按冻结范围汇总评论总量 T、已确认 C、负面 N、情感四项、差评率及 PSI")
    public String summarizeMetrics() {
        return session.execute("summarize_metrics", "l6:metrics", Map.of(), () -> {
            AiExecutionState state = session.state();
            MetricModels.MetricComputation computation = state.primaryComputation();
            if (computation == null) {
                MetricService.MetricRequest req = new MetricService.MetricRequest(CORE_METRIC_IDS, List.of(), "day", true, false);
                computation = metricService.compute(session.route().context(), req);
                state.recordPrimaryComputation(computation);
            }
            Map<String, Object> metrics = extractMetrics(computation);
            state.putTrustedMetrics(metrics);
            state.markTaskExecuted("OVERVIEW");

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("resultVersion", computation.snapshot().resultVersion());
            out.put("metrics", metrics);
            return out;
        });
    }

    @Tool(name = "compare_periods", description = "对比冻结范围与相邻上一周期的 L6 指标与差评率变化判定")
    public String comparePeriods() {
        return session.execute("compare_periods", "l6:compare", Map.of(), () -> {
            QueryContext ctx = session.route().context();
            MetricService.MetricRequest req = new MetricService.MetricRequest(CORE_METRIC_IDS, List.of(), "day", true, false);
            MetricModels.MetricComputation current = session.state().primaryComputation();
            if (current == null) {
                current = metricService.compute(ctx, req);
                session.state().recordPrimaryComputation(current);
            }
            MetricModels.MetricComputation previous = session.state().previousComputation();
            if (previous == null) {
                previous = metricService.previous(ctx, req);
                session.state().recordPreviousComputation(previous);
            }
            MetricPolicy.PolicyVerdict verdict = metricPolicy.evaluateRise(
                    current, previous, MetricContract.MetricId.RATIO_N_C);
            session.state().recordTrendPolicy(verdict);

            Map<String, Object> currentMetrics = extractMetrics(current);
            Map<String, Object> previousMetrics = extractMetrics(previous);
            session.state().putTrustedMetrics(currentMetrics);
            session.state().markTaskExecuted("COMPARISON");

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("current", currentMetrics);
            out.put("previous", previousMetrics);
            out.put("delta", verdict.delta());
            out.put("policyVerdict", verdict.verdict().name());
            out.put("policyReasons", verdict.reasons());
            return out;
        });
    }

    @Tool(name = "search_reviews", description = "按冻结范围检索评论原文证据，可指定关键词、情感(1/-1/0)与条数")
    public String searchReviews(
            @ToolParam(name = "keyword", required = false, description = "关键词") String keyword,
            @ToolParam(name = "sentiment", required = false, description = "1 好评 / 0 中评 / -1 差评") Integer sentiment,
            @ToolParam(name = "limit", required = false, description = "条数上限，默认 5") Integer limit) {
        String kw = keyword == null || keyword.isBlank() ? null : keyword.trim();
        int size = limit == null ? 5 : Math.max(1, Math.min(limit, 20));
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("keyword", kw);
        args.put("sentiment", sentiment);
        args.put("limit", size);

        return session.execute("search_reviews", "l6:evidence", args, () -> {
            AiExecutionState state = session.state();
            String resultVersion = state.primaryComputation() == null ? null
                    : state.primaryComputation().snapshot().resultVersion();
            EvidenceService.EvidencePage page = evidenceService.find(
                    session.route().context(),
                    EvidenceCriteria.of(null, List.of(), sentiment, kw, 1, size),
                    resultVersion);
            List<Map<String, Object>> rows = new ArrayList<>();
            List<String> ids = new ArrayList<>();
            for (EvidenceService.EvidenceItem item : page.items()) {
                rows.add(evidenceToMap(item));
                ids.add(String.valueOf(item.commentId()));
            }
            state.addEvidenceRows(rows, ids);
            state.markTaskExecuted("COMMENT_LIST");

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("total", page.total());
            out.put("returned", rows.size());
            out.put("resultVersion", page.resultVersion());
            out.put("evidenceIds", ids);
            out.put("rows", rows);
            return out;
        });
    }

    @Tool(name = "product_ranking", description = "按冻结范围统计各 SKU 评论量与差评率排行")
    public String productRanking(
            @ToolParam(name = "limit", required = false, description = "排行上限，默认 5") Integer limit) {
        int topN = limit == null ? 5 : Math.max(1, Math.min(limit, 20));
        return session.execute("product_ranking", "l6:ranking:" + topN, Map.of("limit", topN), () -> {
            MetricService.MetricRequest req = new MetricService.MetricRequest(CORE_METRIC_IDS, List.of(), "day", false, true);
            MetricModels.MetricComputation computation = metricService.compute(session.route().context(), req);
            session.state().recordPrimaryComputation(computation);
            session.state().putTrustedMetrics(extractMetrics(computation));

            List<Map<String, Object>> ranking = new ArrayList<>();
            int rank = 1;
            List<MetricModels.SkuBucket> sorted = computation.skus().stream()
                    .sorted((a, b) -> {
                        Double ra = MetricService.ratio(a.negative(), a.total());
                        Double rb = MetricService.ratio(b.negative(), b.total());
                        int cmp = Double.compare(rb == null ? -1d : rb, ra == null ? -1d : ra);
                        return cmp != 0 ? cmp : Long.compare(b.negative(), a.negative());
                    })
                    .limit(topN)
                    .toList();
            for (MetricModels.SkuBucket sku : sorted) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("rank", rank++);
                row.put("sku", sku.sku());
                row.put("total", sku.total());
                row.put("badCount", sku.negative());
                row.put("badRate", MetricService.ratio(sku.negative(), sku.total()));
                ranking.add(row);
            }
            session.state().setRankingRows(ranking);
            session.state().markTaskExecuted("RANKING");

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("resultVersion", computation.snapshot().resultVersion());
            out.put("ranking", ranking);
            return out;
        });
    }

    @Tool(name = "review_detail", description = "按本轮已检索出的评论 ID 查看详情，禁止越界查询未检索评论")
    public String reviewDetail(
            @ToolParam(name = "reviewId", required = true, description = "评论 ID（必须来自本轮工具返回）") String reviewId) {
        String id = reviewId == null ? "" : reviewId.trim();
        return session.execute("review_detail", "l6:review:" + id, Map.of("reviewId", id), () -> {
            AiExecutionState state = session.state();
            if (id.isEmpty() || !state.evidenceIds().contains(id)) {
                return Map.of("error", "REVIEW_OUT_OF_SCOPE",
                        "message", "评论 ID 不在本轮已检索证据范围内");
            }
            for (Map<String, Object> row : state.evidenceRows()) {
                if (id.equals(String.valueOf(row.get("commentId")))) {
                    return row;
                }
            }
            return Map.of("error", "REVIEW_NOT_FOUND", "message", "未找到该评论详情");
        });
    }

    @Tool(name = "finalize_answer", description = "提交最终文字分析草稿（非正式交付，将接受 G4 五层验收）")
    public String finalizeAnswer(
            @ToolParam(name = "answer", required = true, description = "结构化分析正文，所有数字必须来自工具返回值") String answer,
            @ToolParam(name = "conclusion", required = false, description = "一句话核心结论") String conclusion,
            @ToolParam(name = "evidence_ids", required = false, description = "引用的评论 ID，逗号分隔") String evidenceIds,
            @ToolParam(name = "condition_claim", required = false, description = "若有 T002 条件，填 TRIGGERED / NOT_TRIGGERED / UNDETERMINED") String conditionClaim,
            @ToolParam(name = "status", required = false, description = "OK / PARTIAL") String status) {
        Map<String, Object> draft = new LinkedHashMap<>();
        draft.put("answer", answer == null ? "" : answer.trim());
        draft.put("conclusion", conclusion == null ? "" : conclusion.trim());
        draft.put("evidenceIds", evidenceIds == null ? "" : evidenceIds.trim());
        draft.put("conditionClaim", conditionClaim == null || conditionClaim.isBlank()
                ? null : conditionClaim.trim().toUpperCase(Locale.ROOT));
        draft.put("status", status == null || status.isBlank() ? "OK" : status.trim().toUpperCase(Locale.ROOT));
        boolean accepted = session.finalizeDraft(draft);
        return accepted ? "{\"accepted\":true}" : "{\"accepted\":false,\"message\":\"已提交过结论\"}";
    }

    static Map<String, Object> extractMetrics(MetricModels.MetricComputation computation) {
        Map<String, Object> metrics = new LinkedHashMap<>();
        if (computation == null || computation.snapshot() == null) {
            return metrics;
        }
        MetricModels.MetricSnapshot snap = computation.snapshot();
        metrics.put("T", snap.total());
        metrics.put("totalComments", snap.total());
        metrics.put("C", snap.confirmed());
        metrics.put("confirmedComments", snap.confirmed());
        metrics.put("N", snap.negative());
        metrics.put("negativeComments", snap.negative());
        metrics.put("badCount", snap.negative());
        MetricModels.MetricValue pos = computation.value(MetricContract.MetricId.POSITIVE);
        MetricModels.MetricValue neu = computation.value(MetricContract.MetricId.NEUTRAL);
        MetricModels.MetricValue neg = computation.value(MetricContract.MetricId.NEGATIVE);
        MetricModels.MetricValue unc = computation.value(MetricContract.MetricId.UNCONFIRMED);
        if (pos.status().usable()) {
            metrics.put("POSITIVE", pos.count());
            metrics.put("goodCount", pos.count());
        }
        if (neu.status().usable()) {
            metrics.put("NEUTRAL", neu.count());
            metrics.put("midCount", neu.count());
        }
        if (neg.status().usable()) {
            metrics.put("NEGATIVE", neg.count());
        }
        if (unc.status().usable()) {
            metrics.put("UNCONFIRMED", unc.count());
        }
        MetricModels.MetricValue nt = computation.value(MetricContract.MetricId.RATIO_N_T);
        MetricModels.MetricValue nc = computation.value(MetricContract.MetricId.RATIO_N_C);
        MetricModels.MetricValue pc = computation.value(MetricContract.MetricId.RATIO_P_C);
        MetricModels.MetricValue psi = computation.value(MetricContract.MetricId.PSI);
        if (nt.status() != MetricStatus.UNKNOWN && nt.status() != MetricStatus.FAILED) {
            metrics.put("RATIO_N_T", nt.value());
        }
        if (nc.status() != MetricStatus.UNKNOWN && nc.status() != MetricStatus.FAILED) {
            metrics.put("RATIO_N_C", nc.value());
        }
        if (pc.status() != MetricStatus.UNKNOWN && pc.status() != MetricStatus.FAILED) {
            metrics.put("RATIO_P_C", pc.value());
        }
        if (psi.status().usable()) {
            metrics.put("PSI", psi.value());
            metrics.put("psi", psi.value());
        }
        return metrics;
    }

    private Map<String, Object> evidenceToMap(EvidenceService.EvidenceItem item) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("commentId", item.commentId());
        map.put("id", item.commentId());
        map.put("sku", item.sku());
        map.put("platform", item.platform());
        map.put("sentiment", item.sentiment());
        map.put("sentimentLabel", item.sentimentLabel());
        map.put("publishTime", item.publishTime() == null ? null : item.publishTime().toString());
        map.put("content", item.content());
        return map;
    }
}
