package com.xiaomi.eagle.report;

import com.xiaomi.eagle.common.Metrics;
import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricModels;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.metrics.MetricStatus;
import com.xiaomi.eagle.metrics.MetricsProperties;
import com.xiaomi.eagle.query.EvidenceCriteria;
import com.xiaomi.eagle.query.EvidenceService;
import com.xiaomi.eagle.query.QueryBudget;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryProperties;
import com.xiaomi.eagle.query.QueryScope;
import com.xiaomi.eagle.query.QueryService;
import com.xiaomi.eagle.query.QueryTimeRange;
import com.xiaomi.eagle.query.SearchView;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 日报/周报的 L6 指标来源：与看板、问答共用 {@link MetricService} / {@link MetricContract} 口径。
 *
 * <p>为什么不能继续让报告自己查关系库：
 * <ul>
 *   <li>看板说「差评率 100%」、日报说「0 条」时，用户没法判断该信哪个；</li>
 *   <li>旧口径只数「已确认情感」的评论（good+mid+bad），L6 的 T 是「有效评论数」（含未确认），
 *       两套分母本来就不同；</li>
 *   <li>旧口径拿不到 ZERO / N/A / UNKNOWN / FAILED 四态，只能把「查不到」写成 0。</li>
 * </ul>
 *
 * <p>窗口映射（报告侧仍是「自然日含首尾」，这里是唯一一处换算）：
 * <pre>
 *   主窗口   [start 00:00, end+1 00:00)          —— bizDate 当天 / 自然周 7 天
 *   对比窗口 [previousStart 00:00, previousEnd+1 00:00)
 *   趋势窗口 [trendStart 00:00, trendEnd+1 00:00)  —— 近 trend-days 天
 * </pre>
 * 全部交给 {@link QueryTimeRange} 的左闭右开区间，绝不在报告侧拼 ES DSL：
 * 查询条件是 {@link QueryService#baseQuery(QueryScope)} 的唯一产物。
 */
@Slf4j
@Service
public class ReportL6MetricSource {

    private static final ZoneId ZONE = QueryTimeRange.ZONE;

    /** 报告要的指标：三个核心计数 + 完整标签负面 + 两个派生比率（一次聚合算完）。 */
    private static final List<String> REPORT_METRIC_IDS = List.of(
            MetricContract.MetricId.T.id(),
            MetricContract.MetricId.C.id(),
            MetricContract.MetricId.N.id(),
            MetricContract.MetricId.K.id(),
            MetricContract.MetricId.RATIO_N_T.id(),
            MetricContract.MetricId.RATIO_N_C.id());

    private final MetricService metricService;
    private final QueryService queryService;
    private final QueryProperties queryProperties;
    private final MetricsProperties metricsProperties;
    private final EvidenceService evidenceService;
    private final ReportProperties properties;

    public ReportL6MetricSource(MetricService metricService, QueryService queryService,
                                QueryProperties queryProperties, MetricsProperties metricsProperties,
                                EvidenceService evidenceService, ReportProperties properties) {
        this.metricService = metricService;
        this.queryService = queryService;
        this.queryProperties = queryProperties;
        this.metricsProperties = metricsProperties;
        this.evidenceService = evidenceService;
        this.properties = properties;
    }

    /**
     * 取一份完整的 L6 口径快照：指标 + 四态 + 对比期 + 趋势 + 标签/商品分布 + 证据。
     *
     * <p>返回的 key 与旧 {@link ReportMetricService} 完全一致（metrics/comparison/trend/tags/skus/evidence），
     * 额外补 metricStatus / metricNotes / metricSource / metricContractVersion / metricResultVersion /
     * dataStatus / metricsAvailable。下游（校验、发布、PDF）不用为两套来源写分支。
     */
    public Map<String, Object> collect(ReportModels.ReportScope scope, ReportMetricService.Window window) {
        QueryTimeRange currentRange = dayRange(window.start(), window.end());
        QueryContext current = context(scope, currentRange);
        MetricModels.MetricComputation now = metricService.compute(current, request(true, true));

        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> metrics = metricsOf(now);
        /*
         * 范围块必须由「实际查询上下文」生成：QueryContext.scope() 就是这次聚合真正过滤的
         * dataset/sku/平台/时间窗口。以前这里什么都不写，下游拿不到范围，
         * 于是头条退回「全盘」、range 变成 {}——数字是对的，标题是错的。
         */
        ReportModels.Readiness.Scope scopeBlock = ReportScopeBlocks.ofQuery(current, scope.datasetKey(),
                scope.bizDate(), null);
        out.put("bizDate", scope.bizDate() == null ? null : scope.bizDate().toString());
        out.put("scope", ReportScopeBlocks.scopeMap(scopeBlock));
        out.put("range", ReportScopeBlocks.rangeMap(scopeBlock));
        out.put("scopeDetail", ReportScopeBlocks.detailMap(scopeBlock, null, List.of(), Map.of(), null, null));
        out.put("metrics", metrics);
        out.put("metricStatus", statusOf(now));
        out.put("metricNotes", notesOf(now));
        out.put("metricSource", "l6");
        out.put("metricContractVersion", MetricContract.VERSION);
        out.put("metricResultVersion", now.snapshot().resultVersion());
        out.put("dataStatus", now.dataStatus().name());
        out.put("dataStatusReasons", now.reasons());
        out.put("degraded", false);
        out.put("degradedReason", null);
        String unavailable = unavailableReason(now);
        out.put("metricsAvailable", unavailable == null);
        out.put("metricsUnavailableReason", unavailable);
        out.put("comparison", comparison(now, window, current));
        out.put("trend", trendRows(now, window, current));
        out.put("tags", tagRows(now, (Long) metrics.get("badCount")));
        out.put("skus", skuRows(now));
        out.put("evidence", evidenceRows(current, now));
        out.put("zeroComments", isZero(now.value(MetricContract.MetricId.T)));
        return out;
    }

    /** 窗口 → 左闭右开区间：报告侧「含首尾的自然日」只在这里换算一次。 */
    public static QueryTimeRange dayRange(LocalDate startInclusive, LocalDate endInclusive) {
        if (startInclusive == null || endInclusive == null) {
            throw new IllegalArgumentException("报告窗口不能为空");
        }
        if (endInclusive.isBefore(startInclusive)) {
            throw new IllegalArgumentException("报告窗口结束早于开始：" + startInclusive + "~" + endInclusive);
        }
        LocalDate endExclusive = endInclusive.plusDays(1);
        return new QueryTimeRange(startInclusive.atStartOfDay(), endExclusive.atStartOfDay());
    }

    private QueryContext context(ReportModels.ReportScope scope, QueryTimeRange range) {
        QueryScope queryScope = new QueryScope(scope.datasetKey(),
                scope.sku() == null || scope.sku().isBlank() ? List.of() : List.of(scope.sku()),
                List.of(), range);
        SearchView view = queryService.resolveSearchView(range);
        // requestId 用业务键：同一次报告里指标、趋势、证据共用同一个标识，日志里能串起来
        return new QueryContext("report:" + scope.scopeKey() + "@" + scope.bizDate(), queryScope,
                MetricContract.VERSION, metricsProperties.getPolicyVersion(),
                QueryBudget.of(queryProperties), view, LocalDateTime.now(ZONE));
    }

    private MetricService.MetricRequest request(boolean trend, boolean distribution) {
        return new MetricService.MetricRequest(REPORT_METRIC_IDS, List.of(), "day", trend, distribution);
    }

    // ------------------------------------------------------------------ 指标

    private Map<String, Object> metricsOf(MetricModels.MetricComputation computation) {
        Long total = count(computation, MetricContract.MetricId.T);
        Long confirmed = count(computation, MetricContract.MetricId.C);
        Long negative = count(computation, MetricContract.MetricId.N);
        Long completeTagNegative = count(computation, MetricContract.MetricId.K);
        Long good = confirmed == null || negative == null ? null : Pct.max(confirmed - negative, 0L);
        Long mid = total == null || confirmed == null ? null : Pct.max(total - confirmed, 0L);

        Map<String, Object> m = new LinkedHashMap<>();
        // 旧契约字段：类型不变（计数是整数、比率是两位小数的 Double），前端不用改
        m.put("totalComments", total);
        m.put("goodCount", good);
        m.put("midCount", mid);
        m.put("badCount", negative);
        m.put("psi", good == null || negative == null ? null : Metrics.psi(good, negative));
        m.put("goodRate", good == null || total == null ? null : Metrics.rate(good, total));
        m.put("badRate", negative == null || total == null ? null : Metrics.rate(negative, total));
        // 契约口径：T/C/N/K + 两条派生比率（补字段，不改旧字段含义）
        m.put("T", total);
        m.put("C", confirmed);
        m.put("N", negative);
        m.put("K", completeTagNegative);
        m.put("badRateNT", ratioPercent(computation, MetricContract.MetricId.RATIO_N_T));
        m.put("badRateNC", ratioPercent(computation, MetricContract.MetricId.RATIO_N_C));
        m.put("sentimentCoverage", coverage(total, confirmed));
        return m;
    }

    /** 可用（OK/ZERO）才给数；UNKNOWN/FAILED 一律 null，绝不当 0。 */
    private Long count(MetricModels.MetricComputation computation, MetricContract.MetricId id) {
        MetricModels.MetricValue value = computation.value(id);
        return value != null && value.status().usable() ? value.count() : null;
    }

    private Double ratioPercent(MetricModels.MetricComputation computation, MetricContract.MetricId id) {
        MetricModels.MetricValue value = computation.value(id);
        return value == null ? null : value.value();
    }

    /** 情感确认覆盖率（0~1），T=0 时不可除。 */
    private Double coverage(Long total, Long confirmed) {
        if (total == null || confirmed == null || total <= 0L) {
            return null;
        }
        return Math.round((double) confirmed / total * 10000d) / 10000d;
    }

    private Map<String, Object> statusOf(MetricModels.MetricComputation computation) {
        Map<String, Object> status = new LinkedHashMap<>();
        for (MetricContract.MetricId id : computation.requested()) {
            MetricModels.MetricValue value = computation.value(id);
            status.put(id.id(), value == null ? MetricStatus.UNKNOWN.code() : value.status().code());
        }
        // 旧字段名也给一份状态：前端只看 totalComments/badRate 时同样能看出「不可用」
        status.put("totalComments", stateOf(computation, MetricContract.MetricId.T));
        status.put("badCount", stateOf(computation, MetricContract.MetricId.N));
        status.put("goodCount", combine(computation, MetricContract.MetricId.C, MetricContract.MetricId.N));
        status.put("badRate", stateOf(computation, MetricContract.MetricId.RATIO_N_T));
        return status;
    }

    private Map<String, Object> notesOf(MetricModels.MetricComputation computation) {
        Map<String, Object> notes = new LinkedHashMap<>();
        for (MetricContract.MetricId id : computation.requested()) {
            MetricModels.MetricValue value = computation.value(id);
            if (value != null && value.reason() != null && !value.reason().isBlank()) {
                notes.put(id.id(), value.reason());
            }
        }
        return notes;
    }

    private String stateOf(MetricModels.MetricComputation computation, MetricContract.MetricId id) {
        MetricModels.MetricValue value = computation.value(id);
        return value == null ? MetricStatus.UNKNOWN.code() : value.status().code();
    }

    private String combine(MetricModels.MetricComputation computation, MetricContract.MetricId... ids) {
        String worst = MetricStatus.OK.code();
        for (MetricContract.MetricId id : ids) {
            String code = stateOf(computation, id);
            if (MetricStatus.FAILED.code().equals(code)) {
                return code;
            }
            if (MetricStatus.UNKNOWN.code().equals(code)) {
                worst = code;
            }
        }
        return worst;
    }

    /** 数据缺失/失败时报告不能当成 0：返回一句可展示的原因，正常时返回 null。 */
    private String unavailableReason(MetricModels.MetricComputation computation) {
        List<String> broken = new ArrayList<>();
        for (MetricContract.MetricId id : List.of(MetricContract.MetricId.T, MetricContract.MetricId.C,
                MetricContract.MetricId.N)) {
            MetricModels.MetricValue value = computation.value(id);
            if (value == null || !value.status().usable()) {
                String code = value == null ? MetricStatus.UNKNOWN.code() : value.status().code();
                String reason = value == null ? null : value.reason();
                broken.add(id.id() + "=" + code + (reason == null || reason.isBlank() ? "" : "（" + reason + "）"));
            }
        }
        return broken.isEmpty() ? null : String.join("；", broken);
    }

    private boolean isZero(MetricModels.MetricValue value) {
        return value != null && value.status() == MetricStatus.ZERO;
    }

    // ------------------------------------------------------------------ 对比 / 趋势 / 分布

    private Map<String, Object> comparison(MetricModels.MetricComputation now, ReportMetricService.Window window,
                                           QueryContext current) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (window.previousStart() == null || window.previousEnd() == null) {
            out.put("available", false);
            out.put("previous", null);
            out.put("badRateDelta", null);
            out.put("totalDelta", null);
            return out;
        }
        // 同一 scope 换区间后重算：索引视图由 QueryService 重新解析（跨月时才不会漏月）
        QueryContext previousContext = queryService.withRange(current,
                dayRange(window.previousStart(), window.previousEnd()));
        MetricModels.MetricComputation previous = metricService.compute(previousContext,
                request(false, false));
        Map<String, Object> today = metricsOf(now);
        Map<String, Object> before = metricsOf(previous);
        Double deltaRate = today.get("badRate") == null || before.get("badRate") == null ? null
                : Pct.round((Double) today.get("badRate") - (Double) before.get("badRate"));
        Long deltaTotal = today.get("totalComments") == null || before.get("totalComments") == null ? null
                : (Long) today.get("totalComments") - (Long) before.get("totalComments");
        out.put("available", true);
        out.put("previous", before);
        out.put("badRateDelta", deltaRate);
        out.put("totalDelta", deltaTotal);
        return out;
    }

    private List<Map<String, Object>> trendRows(MetricModels.MetricComputation now,
                                                ReportMetricService.Window window, QueryContext current) {
        MetricModels.MetricComputation trend = now;
        if (!window.trendStart().equals(window.start()) || !window.trendEnd().equals(window.end())) {
            QueryContext trendContext = queryService.withRange(current,
                    dayRange(window.trendStart(), window.trendEnd()));
            trend = metricService.compute(trendContext, request(true, false));
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (MetricModels.DayPoint point : trend.points()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("period", point.date().toString());
            row.put("total", point.total());
            row.put("badCount", point.negative());
            row.put("badRate", point.total() == null ? null : MetricService.ratio(point.negative(), point.total()));
            rows.add(row);
        }
        return rows;
    }

    /**
     * 标签分布：两个分母分开（与旧口径同名）。
     *
     * <p>{@code sharePct} = 该标签命中的负面评论 ÷ 全部负面评论（多标签之和可 >100%）；
     * {@code tagBadRate} = 该标签负面 ÷ 该标签下全部评论。
     */
    private List<Map<String, Object>> tagRows(MetricModels.MetricComputation computation, Long negativeValue) {
        long negativeTotal = negativeValue == null ? 0L : negativeValue;
        List<Map<String, Object>> rows = new ArrayList<>();
        for (MetricModels.TagBucket tag : computation.tags()) {
            if (rows.size() >= Math.max(properties.getMaxTagBuckets(), 1)) {
                break;
            }
            if (tag.negative() <= 0L) {
                // 零负面的标签进不了「问题分布」；硬塞进去只会让占比变成 0/0
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tagName", tag.name());
            row.put("tagPath", tag.path());
            row.put("tagId", tag.tagId());
            row.put("negativeCount", tag.negative());
            row.put("negativeTotal", negativeTotal);
            row.put("tagTotal", tag.total());
            row.put("sharePct", negativeTotal == 0L ? null
                    : Metrics.rate(tag.negative(), negativeTotal));
            row.put("tagBadRate", tag.total() == 0L ? null : Metrics.rate(tag.negative(), tag.total()));
            row.put("onlyNegative", tag.total() > 0L && tag.total() <= tag.negative());
            rows.add(row);
        }
        return rows;
    }

    private List<Map<String, Object>> skuRows(MetricModels.MetricComputation computation) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (MetricModels.SkuBucket bucket : computation.skus()) {
            if (rows.size() >= Math.max(properties.getMaxSkus(), 1)) {
                break;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sku", bucket.sku());
            row.put("productId", bucket.sku());
            row.put("total", bucket.total());
            row.put("badCount", bucket.negative());
            row.put("badRate", MetricService.ratio(bucket.negative(), bucket.total()));
            row.put("psi", null);
            rows.add(row);
        }
        return rows;
    }

    /** 证据：同一 scope、同一结果版本；查不到就是空数组，不编造，也不回落到别的库。 */
    private List<Map<String, Object>> evidenceRows(QueryContext context,
                                                   MetricModels.MetricComputation computation) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (evidenceService == null) {
            return rows;
        }
        try {
            EvidenceService.EvidencePage page = evidenceService.find(context,
                    EvidenceCriteria.of(MetricContract.MetricId.N.id(), List.of(), null, null, 1,
                            Math.max(properties.getMaxEvidence(), 1)),
                    computation.snapshot().resultVersion());
            for (EvidenceService.EvidenceItem item : page.items()) {
                if (rows.size() >= Math.max(properties.getMaxEvidence(), 1)) {
                    break;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", item.commentId());
                row.put("sku", item.sku());
                row.put("sentimentLabel", item.sentimentLabel());
                row.put("content", item.content());
                row.put("commentDate", item.publishTime() == null ? null
                        : item.publishTime().toLocalDate().toString());
                row.put("tagName", item.tags().isEmpty() ? null
                        : item.tags().get(0).path("name").asText(null));
                rows.add(row);
            }
        } catch (RuntimeException e) {
            log.warn("report evidence unavailable scope={} err={}", context.scope().describe(), e.getMessage());
        }
        return rows;
    }

    /** 小的数值帮助：只做展示口径（两位小数/非负），不参与业务判断。 */
    private static final class Pct {

        private Pct() {
        }

        static long max(long value, long floor) {
            return Math.max(value, floor);
        }

        static double round(double value) {
            return Math.round(value * 100d) / 100d;
        }
    }
}
