package com.xiaomi.eagle.ai.migratedchat;

import com.xiaomi.eagle.ai.AiFactsService;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Observation;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.QueryScope;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ToolName;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.service.CommentService;
import com.xiaomi.eagle.service.StatisticsService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import lombok.RequiredArgsConstructor;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 七个业务工具 + finalize_answer，全部由 MVP 数据服务供数。
 *
 * <p>来源包 {@code AgentToolbox} 的等价实现，差异在取数层：来源包查 ES/统计库，
 * 这里统一走 {@link AiFactsService}、{@link StatisticsService}、{@link CommentService}，
 * 保证同一问题在迁移链路与原链路得到同一份数字（筛条件构造器只有一套）。
 *
 * <p>不写库、不触发扫描、不接受 SQL。模型的参数只决定「查哪一段」，不决定「怎么算」。
 */
@RequiredArgsConstructor
public class MigratedAgentToolbox {

    private final MigratedToolSession session;
    private final AiFactsService facts;
    private final StatisticsService statisticsService;
    private final CommentService commentService;
    private final CommentRepository commentRepository;
    private final MigratedChatProperties properties;

    // ------------------------------------------------------------------ 工具

    @Tool(name = "search_reviews", description = "按口径检索评论原文，返回命中的评论行与情感分布；用于找原话、找例子")
    public String searchReviews(
            @ToolParam(name = "keyword", required = false, description = "评论正文字面关键词，例如 包装") String keyword,
            @ToolParam(name = "sentiment", required = false, description = "1 好评 / 0 中评 / -1 差评") Integer sentiment,
            @ToolParam(name = "startDate", required = false, description = "开始日期 yyyy-MM-dd，默认计划口径") String startDate,
            @ToolParam(name = "endDate", required = false, description = "结束日期 yyyy-MM-dd，默认计划口径") String endDate,
            @ToolParam(name = "limit", required = false, description = "返回行数上限，默认 10") Integer limit) {
        Map<String, Object> args = args("keyword", keyword, "sentiment", sentiment,
                "startDate", startDate, "endDate", endDate, "limit", limit);
        return session.execute(ToolName.SEARCH_REVIEWS, args, a -> {
            LocalDate[] window = window(a);
            MetricQuery query = query(window[0], window[1]);
            String kw = firstText(a.get("keyword"));
            if (kw != null) {
                query.setKeyword(kw);
            }
            Integer senti = intOf(a.get("sentiment"));
            if (senti != null) {
                query.setSentiment(senti);
            }
            int size = Math.min(properties.getMaxReviewRows(), Math.max(1, intOf(a.get("limit")) == null
                    ? 10 : intOf(a.get("limit"))));
            var page = commentService.page(query, kw, 1, size);
            List<ViewModels.CommentView> rows = page.getRecords();
            List<Map<String, Object>> evidence = new ArrayList<>();
            List<String> ids = new ArrayList<>();
            for (ViewModels.CommentView row : rows) {
                evidence.add(evidenceRow(row));
                ids.add(String.valueOf(row.getId()));
            }
            session.store().addEvidence(evidence, ids);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("matchedTotal", page.getTotal());
            data.put("returned", rows.size());
            data.put("rows", evidence);
            data.put("startDate", window[0].toString());
            data.put("endDate", window[1].toString());
            data.put("keyword", kw);
            return data;
        }, data -> new Observation(ToolName.SEARCH_REVIEWS.wireName(),
                "检索到 " + data.get("matchedTotal") + " 条评论，返回 " + data.get("returned")
                        + " 条样本，区间 " + data.get("startDate") + "~" + data.get("endDate"),
                castIds(data.get("rows")), List.of("matchedTotal"), data));
    }

    @Tool(name = "summarize_metrics", description = "汇总口径内的评论量与情感指标：总量、好评数、差评数、好评率、差评率、PSI")
    public String summarizeMetrics(
            @ToolParam(name = "startDate", required = false, description = "开始日期 yyyy-MM-dd") String startDate,
            @ToolParam(name = "endDate", required = false, description = "结束日期 yyyy-MM-dd") String endDate) {
        Map<String, Object> args = args("startDate", startDate, "endDate", endDate);
        return session.execute(ToolName.SUMMARIZE_METRICS, args, a -> {
            LocalDate[] window = window(a);
            ViewModels.Overview overview = statisticsService.overview(query(window[0], window[1]));
            Map<String, Object> values = metricValues(overview);
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("startDate", window[0].toString());
            detail.put("endDate", window[1].toString());
            detail.put("sku", session.plan().scope().sku());
            detail.put("category", session.plan().scope().categoryName());
            detail.putAll(values);
            session.store().putMetrics(values, detail);
            Map<String, Object> data = new LinkedHashMap<>(detail);
            data.put("metrics", values);
            return data;
        }, data -> new Observation(ToolName.SUMMARIZE_METRICS.wireName(),
                "区间 " + data.get("startDate") + "~" + data.get("endDate") + "：评论 "
                        + data.get("totalComments") + " 条，差评 " + data.get("badCount")
                        + " 条，差评率 " + data.get("badRate") + "%，PSI " + data.get("psi"),
                List.of(), List.copyOf(session.store().metrics().keySet()), data));
    }

    @Tool(name = "get_trend", description = "按天/周/月给出指标走势，返回每个周期的评论量、差评数与差评率")
    public String getTrend(
            @ToolParam(name = "startDate", required = false, description = "开始日期 yyyy-MM-dd") String startDate,
            @ToolParam(name = "endDate", required = false, description = "结束日期 yyyy-MM-dd") String endDate,
            @ToolParam(name = "granularity", required = false, description = "day / week / month") String granularity) {
        Map<String, Object> args = args("startDate", startDate, "endDate", endDate,
                "granularity", granularity);
        return session.execute(ToolName.GET_TREND, args, a -> {
            LocalDate[] window = window(a);
            MetricQuery query = query(window[0], window[1]);
            String period = firstText(a.get("granularity"));
            query.setPeriod(period == null ? session.plan().scope().granularity() : period);
            List<ViewModels.TrendPoint> points = statisticsService.trend(query);
            List<Map<String, Object>> series = new ArrayList<>();
            for (ViewModels.TrendPoint p : points) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("period", p.getPeriod());
                row.put("total", p.getTotal());
                row.put("badCount", p.getBadCount());
                row.put("badRate", round(p.getBadRate()));
                row.put("psi", round(p.getPsi()));
                series.add(row);
            }
            Map<String, Object> chart = new LinkedHashMap<>();
            chart.put("type", "trend");
            chart.put("granularity", query.getPeriod());
            chart.put("series", series);
            session.store().putChart(chart);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("startDate", window[0].toString());
            data.put("endDate", window[1].toString());
            data.put("granularity", query.getPeriod());
            data.put("points", series.size());
            data.put("series", series);
            return data;
        }, data -> new Observation(ToolName.GET_TREND.wireName(),
                "区间 " + data.get("startDate") + "~" + data.get("endDate") + " 按 "
                        + data.get("granularity") + " 聚合，共 " + data.get("points") + " 个点",
                List.of(), List.of("series"), data));
    }

    @Tool(name = "compare_periods", description = "取本期与对比期指标并按比率口径比较，返回两期指标与差值和幅度")
    public String comparePeriods(
            @ToolParam(name = "currentStart", required = false, description = "本期开始 yyyy-MM-dd") String currentStart,
            @ToolParam(name = "currentEnd", required = false, description = "本期结束 yyyy-MM-dd") String currentEnd,
            @ToolParam(name = "baselineStart", required = false, description = "对比期开始 yyyy-MM-dd") String baselineStart,
            @ToolParam(name = "baselineEnd", required = false, description = "对比期结束 yyyy-MM-dd") String baselineEnd) {
        Map<String, Object> args = args("currentStart", currentStart, "currentEnd", currentEnd,
                "baselineStart", baselineStart, "baselineEnd", baselineEnd);
        return session.execute(ToolName.COMPARE_PERIODS, args, a -> {
            QueryScope scope = session.plan().scope();
            LocalDate[] current = window(a, "currentStart", "currentEnd");
            if (current == null) {
                current = new LocalDate[]{scope.start(), scope.end()};
            }
            LocalDate[] baseline = window(a, "baselineStart", "baselineEnd");
            if (baseline == null) {
                if (scope.compareStart() == null || scope.compareEnd() == null) {
                    throw new MigratedToolException("MISSING_BASELINE", "缺少对比期参数");
                }
                baseline = new LocalDate[]{scope.compareStart(), scope.compareEnd()};
            }
            ViewModels.Overview now = statisticsService.overview(query(current[0], current[1]));
            ViewModels.Overview before = statisticsService.overview(query(baseline[0], baseline[1]));
            Map<String, Object> currentValues = metricValues(now);
            Map<String, Object> beforeValues = metricValues(before);
            Map<String, Object> comparison = new LinkedHashMap<>();
            comparison.put("currentStart", current[0].toString());
            comparison.put("currentEnd", current[1].toString());
            comparison.put("baselineStart", baseline[0].toString());
            comparison.put("baselineEnd", baseline[1].toString());
            comparison.put("current", currentValues);
            comparison.put("baseline", beforeValues);
            comparison.put("badRateDelta", round(delta(now.getBadRate(), before.getBadRate())));
            comparison.put("badCountDelta", longDelta(now.getBadCount(), before.getBadCount()));
            comparison.put("totalDelta", longDelta(now.getTotalComments(), before.getTotalComments()));
            comparison.put("psiDelta", round(delta(now.getPsi(), before.getPsi())));
            comparison.put("badRateChangePct", ratioChange(now.getBadRate(), before.getBadRate()));
            if (longZero(before.getTotalComments()) == 0) {
                comparison.put("baselineEmpty", true);
            }
            session.store().putMetrics(currentValues, Map.of("current", currentValues,
                    "baseline", beforeValues));
            session.store().addComparison(comparison);
            Map<String, Object> data = new LinkedHashMap<>(comparison);
            return data;
        }, data -> new Observation(ToolName.COMPARE_PERIODS.wireName(),
                "本期 " + data.get("currentStart") + "~" + data.get("currentEnd") + " 差评率 "
                        + value(data, "current", "badRate") + "%，对比期 " + data.get("baselineStart")
                        + "~" + data.get("baselineEnd") + " 差评率 " + value(data, "baseline", "badRate")
                        + "%，差 " + data.get("badRateDelta") + " 个百分点",
                List.of(), List.of("badRateDelta", "badRateChangePct"), data));
    }

    @Tool(name = "tag_breakdown", description = "差评标签分布：每个标签的负向条数、占全部负面评论的比例（sharePct）与该标签下的差评率（tagBadRate），按负向条数降序")
    public String tagBreakdown(
            @ToolParam(name = "startDate", required = false, description = "开始日期 yyyy-MM-dd") String startDate,
            @ToolParam(name = "endDate", required = false, description = "结束日期 yyyy-MM-dd") String endDate,
            @ToolParam(name = "limit", required = false, description = "返回标签数上限，默认 5") Integer limit) {
        Map<String, Object> args = args("startDate", startDate, "endDate", endDate, "limit", limit);
        return session.execute(ToolName.TAG_BREAKDOWN, args, a -> {
            LocalDate[] window = window(a);
            int size = Math.min(properties.getMaxTagBuckets(), Math.max(1,
                    intOf(a.get("limit")) == null ? 5 : intOf(a.get("limit"))));
            List<ViewModels.FocusPoint> focus = facts.negativeTags(query(window[0], window[1]), size);
            // 两个分母不能混用：
            //   占比 = 该标签命中的去重负面评论数 ÷ 同范围全部负面评论数（多标签之和可超 100%）；
            //   标签差评率 = 该标签负面数 ÷ 该标签下全部评论数。
            ViewModels.Overview sameRange = statisticsService.overview(query(window[0], window[1]));
            long negativeTotal = longZero(sameRange == null ? null : sameRange.getBadCount());
            List<Map<String, Object>> rows = new ArrayList<>();
            List<MigratedChatModels.TagStat> stats = new ArrayList<>();
            for (ViewModels.FocusPoint f : focus) {
                long negativeCount = longZero(f.getNegativeCount());
                long tagTotal = longZero(f.getTotal());
                double share = negativeTotal == 0L ? 0d
                        : round(negativeCount * 100d / negativeTotal);
                double tagBadRate = tagTotal == 0L ? 0d
                        : round(negativeCount * 100d / tagTotal);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("tagName", f.getTagName());
                row.put("tagPath", f.getTagPath());
                row.put("negativeCount", negativeCount);
                row.put("negativeTotal", negativeTotal);
                row.put("sharePct", share);
                row.put("tagTotal", tagTotal);
                // 兼容旧字段：negativeRatio 一直是「该标签下的差评率」，保留并给出显式名字。
                row.put("negativeRatio", tagBadRate);
                row.put("tagBadRate", tagBadRate);
                row.put("tagOnlyNegative", tagTotal > 0L && tagTotal <= negativeCount);
                rows.add(row);
                stats.add(new MigratedChatModels.TagStat(f.getTagName(), negativeCount, negativeTotal,
                        share, tagTotal, tagBadRate));
            }
            session.store().addTags(rows);
            session.store().addTagStats(stats);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("startDate", window[0].toString());
            data.put("endDate", window[1].toString());
            data.put("negativeTotal", negativeTotal);
            data.put("tags", rows);
            data.put("size", rows.size());
            return data;
        }, data -> new Observation(ToolName.TAG_BREAKDOWN.wireName(),
                "共 " + data.get("size") + " 个负向标签，最高的是 "
                        + (castRows(data.get("tags")).isEmpty() ? "无"
                        : castRows(data.get("tags")).get(0).get("tagName")),
                List.of(), List.of("tags"), data));
    }

    @Tool(name = "product_ranking", description = "同口径下的商品排行，按差评率降序，返回评论量、差评数与差评率")
    public String productRanking(
            @ToolParam(name = "startDate", required = false, description = "开始日期 yyyy-MM-dd") String startDate,
            @ToolParam(name = "endDate", required = false, description = "结束日期 yyyy-MM-dd") String endDate,
            @ToolParam(name = "limit", required = false, description = "返回行数上限，默认 5") Integer limit) {
        Map<String, Object> args = args("startDate", startDate, "endDate", endDate, "limit", limit);
        return session.execute(ToolName.PRODUCT_RANKING, args, a -> {
            LocalDate[] window = window(a);
            int size = Math.min(properties.getMaxRankingRows(), Math.max(1,
                    intOf(a.get("limit")) == null ? 5 : intOf(a.get("limit"))));
            List<ViewModels.RankItem> ranking = statisticsService.skuRanking(
                    query(window[0], window[1]), size);
            List<Map<String, Object>> rows = new ArrayList<>();
            int rank = 1;
            for (ViewModels.RankItem item : ranking) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("rank", rank++);
                row.put("name", item.getName());
                row.put("total", item.getTotal());
                row.put("badCount", item.getBadCount());
                row.put("badRate", round(item.getBadRate()));
                row.put("psi", round(item.getPsi()));
                rows.add(row);
            }
            session.store().addRanking(rows);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("startDate", window[0].toString());
            data.put("endDate", window[1].toString());
            data.put("ranking", rows);
            data.put("size", rows.size());
            return data;
        }, data -> new Observation(ToolName.PRODUCT_RANKING.wireName(),
                "排行返回 " + data.get("size") + " 个商品，第一名 "
                        + (castRows(data.get("ranking")).isEmpty() ? "无"
                        : castRows(data.get("ranking")).get(0).get("name")),
                List.of(), List.of("ranking"), data));
    }

    @Tool(name = "review_detail", description = "按评论 ID 取单条评论详情，用于核对引用是否真实存在")
    public String reviewDetail(
            @ToolParam(name = "reviewId", required = true, description = "评论 ID，来自 search_reviews 的返回") String reviewId) {
        Map<String, Object> args = args("reviewId", reviewId);
        return session.execute(ToolName.REVIEW_DETAIL, args, a -> {
            Long id = longOf(a.get("reviewId"));
            if (id == null) {
                throw new MigratedToolException("INVALID_ARGUMENT", "reviewId 必须是数字 ID");
            }
            // 空证据集合直接拒绝：没有检索结果就没有「可信证据」，不能靠猜 ID 取数。
            if (session.store().reviewIds().isEmpty()) {
                throw new MigratedToolException("REVIEW_OUT_OF_SCOPE",
                        "本轮还没有检索到任何评论，不能按 ID 取详情");
            }
            if (!session.store().reviewIds().contains(String.valueOf(id))) {
                // 只允许查本轮检索返回过的评论：防止模型拿 ID 猜别的会话数据。
                throw new MigratedToolException("REVIEW_OUT_OF_SCOPE", "该评论不在本轮检索结果内");
            }
            // 详情也走统一取数：ES 模式按文档 ID 取，不再回表；关系库模式行为不变。
            ViewModels.CommentView view = commentService.detail(id)
                    .orElseThrow(() -> new MigratedToolException("REVIEW_NOT_FOUND", "评论不存在"));
            checkPlanScope(view);
            Map<String, Object> row = evidenceRow(view);
            session.store().addEvidence(List.of(row), List.of(String.valueOf(id)));
            Map<String, Object> data = new LinkedHashMap<>(row);
            return data;
        }, data -> new Observation(ToolName.REVIEW_DETAIL.wireName(),
                "取到评论 " + data.get("id") + "：" + clip(String.valueOf(data.get("content")), 60),
                List.of(String.valueOf(data.get("id"))), List.of(), data));
    }

    @Tool(name = "finalize_answer", description = "提交最终结论；必须调用，未调用视为本次分析失败")
    public String finalizeAnswer(
            @ToolParam(name = "answer", required = true, description = "给用户看的结论，2~4 句，含关键数字") String answer,
            @ToolParam(name = "key_findings", required = false, description = "要点，用「；」或换行分隔，每条含数字或证据") String keyFindings,
            @ToolParam(name = "limitations", required = false, description = "数据限制，用「；」分隔，没有传空字符串") String limitations,
            @ToolParam(name = "evidence_review_ids", required = false, description = "引用的评论 ID，用逗号分隔，只能来自工具结果") String evidenceIds,
            @ToolParam(name = "status", required = false, description = "OK / PARTIAL / NO_DATA") String status) {
        Map<String, Object> draft = new LinkedHashMap<>();
        draft.put("answer", answer == null ? "" : answer.trim());
        draft.put("key_findings", split(keyFindings));
        draft.put("limitations", split(limitations));
        draft.put("evidence_review_ids", splitIds(evidenceIds));
        draft.put("status", status == null ? "OK" : status.trim().toUpperCase(Locale.ROOT));
        boolean accepted = session.finalize(draft);
        if (!accepted) {
            return "{\"accepted\":false,\"message\":\"结论已提交过，本次未覆盖\"}";
        }
        return "{\"accepted\":true}";
    }

    /** 列表型参数统一用字符串传：AgentScope 的 @ToolParam 对数组支持不一致，字符串最稳。 */
    private List<String> split(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : raw.split("[;；\\n]|(?<=\\d),(?=\\s*\\d)")) {
            String text = part.trim();
            if (!text.isEmpty() && !"[]".equals(text)) {
                out.add(text);
            }
        }
        return out;
    }

    /** 评论 ID 列表：逗号、顿号、空白都能分，非数字一律丢弃。 */
    private List<String> splitIds(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : raw.split("[,，、\\s\\[\\]\"]+")) {
            String text = part.trim();
            if (text.matches("\\d+") && !out.contains(text)) {
                out.add(text);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ 取数助手

    private MetricQuery query(LocalDate start, LocalDate end) {
        QueryScope scope = session.plan().scope();
        MetricQuery query = facts.range(start, end);
        // 数据集由计划统一注入：统计、趋势、标签、证据必须同源，不能各自回落默认数据集。
        query.setDatasetKey(scope.datasetKey());
        if (scope.sku() != null) {
            query.setSku(scope.sku());
        }
        if (scope.categoryId() != null) {
            query.setCategoryId(scope.categoryId());
        }
        if (scope.productId() != null) {
            query.setProductId(scope.productId());
        }
        if (scope.keyword() != null) {
            query.setKeyword(scope.keyword());
        }
        return query;
    }


    /** 评论详情必须落在本轮计划范围内：ID 可信还不够，范围也要对得上。 */
    private void checkPlanScope(ViewModels.CommentView comment) {
        QueryScope scope = session.plan().scope();
        if (comment.getPublishTime() != null && scope.start() != null && scope.end() != null) {
            LocalDate day = comment.getPublishTime().toLocalDate();
            if (day.isBefore(scope.start()) || day.isAfter(scope.end())) {
                throw new MigratedToolException("REVIEW_OUT_OF_SCOPE", "该评论不在计划时间窗内");
            }
        }
        if (scope.sku() != null && comment.getSku() != null && !scope.sku().equals(comment.getSku())) {
            throw new MigratedToolException("REVIEW_OUT_OF_SCOPE", "该评论不属于计划商品");
        }
    }

    /** 工具窗口：优先用模型给的日期，否则回到计划口径；越界的日期在门禁已拦。 */
    private LocalDate[] window(Map<String, Object> args) {
        return window(args, "startDate", "endDate");
    }

    private LocalDate[] window(Map<String, Object> args, String startKey, String endKey) {
        QueryScope scope = session.plan().scope();
        LocalDate start = dateOf(args.get(startKey));
        LocalDate end = dateOf(args.get(endKey));
        if (start == null && end == null && !"startDate".equals(startKey)) {
            return null;
        }
        start = start == null ? scope.start() : start;
        end = end == null ? scope.end() : end;
        if (start == null || end == null) {
            start = scope.start();
            end = scope.end();
        }
        if (start.isAfter(end)) {
            LocalDate swap = start;
            start = end;
            end = swap;
        }
        return new LocalDate[]{start, end};
    }

    private Map<String, Object> metricValues(ViewModels.Overview overview) {
        Map<String, Object> values = new LinkedHashMap<>();
        if (overview == null) {
            values.put("totalComments", 0L);
            values.put("badCount", 0L);
            values.put("goodCount", 0L);
            values.put("badRate", 0.0d);
            values.put("goodRate", 0.0d);
            values.put("psi", 0.0d);
            return values;
        }
        values.put("totalComments", longZero(overview.getTotalComments()));
        values.put("goodCount", longZero(overview.getGoodCount()));
        values.put("midCount", longZero(overview.getMidCount()));
        values.put("badCount", longZero(overview.getBadCount()));
        values.put("badRate", round(overview.getBadRate()));
        values.put("goodRate", round(overview.getGoodRate()));
        values.put("psi", round(overview.getPsi()));
        return values;
    }

    private Map<String, Object> evidenceRow(ViewModels.CommentView row) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", row.getId());
        map.put("content", row.getContent());
        map.put("sentiment", row.getSentiment());
        map.put("sentimentLabel", row.getSentimentLabel());
        map.put("sku", row.getSku());
        map.put("productTitle", row.getProductTitle());
        map.put("channel", row.getChannelName());
        map.put("publishTime", row.getPublishTime() == null ? null : row.getPublishTime().toString());
        map.put("tags", row.getTags() == null ? List.of() : row.getTags());
        return map;
    }

    private List<String> castIds(Object rows) {
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> row : castRows(rows)) {
            Object id = row.get("id");
            if (id != null) {
                ids.add(String.valueOf(id));
            }
        }
        return ids;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> castRows(Object rows) {
        return rows instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }

    @SuppressWarnings("unchecked")
    private Object value(Map<String, Object> data, String key, String nested) {
        Object node = data.get(key);
        return node instanceof Map<?, ?> map ? ((Map<String, Object>) map).get(nested) : null;
    }

    private Map<String, Object> args(Object... pairs) {
        Map<String, Object> args = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            args.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return args;
    }

    private String firstText(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() || "null".equalsIgnoreCase(text) ? null : text;
    }

    private LocalDate dateOf(Object value) {
        String text = firstText(value);
        if (text == null) {
            return null;
        }
        try {
            return LocalDate.parse(text.length() > 10 ? text.substring(0, 10) : text);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Integer intOf(Object value) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        String text = firstText(value);
        if (text == null) {
            return null;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Long longOf(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        String text = firstText(value);
        if (text == null) {
            return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private long longZero(Long value) {
        return value == null ? 0L : value;
    }

    private Double round(Double value) {
        if (value == null) {
            return null;
        }
        return Math.round(value * 100d) / 100d;
    }

    private Double delta(Double now, Double before) {
        if (now == null || before == null) {
            return null;
        }
        return now - before;
    }

    private Long longDelta(Long now, Long before) {
        if (now == null || before == null) {
            return null;
        }
        return now - before;
    }

    /** 相对变化百分比；基期为 0 时返回 null，不输出「+∞%」这种没法读的东西。 */
    private Double ratioChange(Double now, Double before) {
        if (now == null || before == null || before == 0d) {
            return null;
        }
        return Math.round((now - before) / Math.abs(before) * 10000d) / 100d;
    }

    private String clip(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() > max ? text.substring(0, max) + "…" : text;
    }
}
