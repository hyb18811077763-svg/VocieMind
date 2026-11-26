package com.xiaomi.eagle.report;

import com.xiaomi.eagle.ai.AiFactsService;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.service.StatisticsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.xiaomi.eagle.ai.AiFactsService.nullSafe;

/**
 * 日报取数与指标组装：所有数字在这一层算完，模型只能读。
 *
 * <p>指标来源由 {@link ReportProperties#getMetricSource()} 决定：
 * <ul>
 *   <li><b>l6（默认）</b>：{@link ReportL6MetricSource}，与看板/问答共用
 *       {@link com.xiaomi.eagle.metrics.MetricService} 的 T/C/N 契约、同一个 QueryScope、
 *       同一个 Asia/Shanghai 左闭右开窗口；</li>
 *   <li><b>legacy</b>：旧的 {@link StatisticsService}（MySQL）口径，只在 L6 不可用时显式启用，
 *       并且报告会被标记降级（{@code METRIC_SOURCE_DEGRADED}）——两套口径不能装作一回事。</li>
 * </ul>
 *
 * <p>无论走哪条路，最终产出的 payload 形状一致：{@code metrics}（旧字段 + T/C/N + 比率）、
 * {@code metricStatus}/{@code metricNotes}（ZERO / N/A / UNKNOWN / FAILED 四态）、
 * {@code comparison}、{@code trend}、{@code tags}、{@code skus}、{@code evidence}、
 * 以及由权威指标生成的 {@code headline}/{@code factsSentence}/{@code conclusion}。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportMetricService {

    public static final String SOURCE_L6 = "l6";
    public static final String SOURCE_LEGACY = "legacy";

    private final AiFactsService facts;
    private final StatisticsService statisticsService;
    private final CommentRepository commentRepository;
    private final ReportProperties properties;
    private final ReportL6MetricSource l6Source;
    private final ReportNarrativeService narrative;

    /** 计算本期/对比期窗口。 */
    public Window window(String reportType, ReportModels.ReportScope scope, ViewModels.DatasetView dataset) {
        LocalDate day = scope.bizDate();
        LocalDate dataStart = dataset == null ? null : dataset.getStartDate();
        LocalDate dataEnd = dataset == null ? null : dataset.getEndDate();
        LocalDate start;
        LocalDate end;
        LocalDate prevStart = null;
        LocalDate prevEnd = null;

        if (ReportModels.WEEKLY.equals(reportType)) {
            // 周报是完整自然周（周一~周日）：不裁到数据集边界，缺口由就绪阶段拦下。
            LocalDate monday = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            start = monday;
            end = monday.plusDays(6);
            LocalDate pm = monday.minusWeeks(1);
            LocalDate ps = max(pm, dataStart);
            LocalDate pe = min(pm.plusDays(6), dataEnd);
            if (ps != null && pe != null && !ps.isAfter(pe)) {
                prevStart = ps;
                prevEnd = pe;
            }
        } else {
            start = day;
            end = day;
            LocalDate prev = day.minusDays(1);
            if (dataStart == null || !prev.isBefore(dataStart)) {
                prevStart = prev;
                prevEnd = prev;
            }
        }

        int trendDays = Math.max(properties.getTrendDays(), 1);
        LocalDate trendStart = max(day.minusDays(trendDays - 1L),
                ReportModels.WEEKLY.equals(reportType) ? start : dataStart);
        LocalDate trendEnd = end;
        return new Window(start, end, prevStart, prevEnd, trendStart, trendEnd);
    }

    public record Window(LocalDate start, LocalDate end, LocalDate previousStart, LocalDate previousEnd,
                         LocalDate trendStart, LocalDate trendEnd) {
    }

    /**
     * 取一次完整指标：本期/对比期、排行、趋势、标签分布、证据评论。
     *
     * @throws com.xiaomi.eagle.common.BusinessException 关键统计取不到时抛出，任务据此记 FAILED
     */
    public Map<String, Object> collect(ReportModels.ReportScope scope, ViewModels.DatasetView dataset) {
        return collect(scope, dataset, null);
    }

    /**
     * @param readiness 就绪凭据；带了就在取数后核对「条数/水位是否还是判定时就绪的那一份」。
     *                  取数期间数据被重灌（导入又跑了一轮）会让报告数字与凭据对不上，此时宁可回去等，
     *                  也不要发一份「凭据说 180 条、正文说 240 条」的报告。
     */
    public Map<String, Object> collect(ReportModels.ReportScope scope, ViewModels.DatasetView dataset,
                                       ReportModels.Readiness readiness) {
        Window window = window(scope.reportType(), scope, dataset);
        Map<String, Object> out = collectBySource(scope, dataset, window);
        out.put("alerts", facts.alertFacts(facts.alertsCovering(window.start(), window.end())));
        // headline / 结论句只由权威指标生成：模型与前端都读这两行，不能各算一遍
        ReportNarrativeService.Facts factsView = narrative.factsOf(out);
        out.put("headline", factsView.headline());
        out.put("factsSentence", factsView.factsSentence());
        out.put("conclusion", factsView.conclusion());
        verify(readiness, out);
        return out;
    }

    /** 指标来源开关：l6 默认；legacy 只在显式配置或显式开启回落时才用，并标记降级。 */
    private Map<String, Object> collectBySource(ReportModels.ReportScope scope, ViewModels.DatasetView dataset,
                                                Window window) {
        if (!legacyConfigured()) {
            try {
                return l6Source.collect(scope, window);
            } catch (RuntimeException e) {
                if (!properties.isLegacyFallbackEnabled()) {
                    throw e;
                }
                log.warn("l6 metric source failed, fallback to legacy: {}", e.getMessage());
                return degrade(collectLegacy(scope, dataset, window), SOURCE_LEGACY,
                        "LEGACY_FALLBACK:" + e.getMessage());
            }
        }
        log.info("report metric source=legacy scope={}；本份报告按旧口径出数并标记降级",
                scope.scopeKey());
        return degrade(collectLegacy(scope, dataset, window), SOURCE_LEGACY, "LEGACY_METRIC_SOURCE");
    }

    private boolean legacyConfigured() {
        String source = properties.getMetricSource();
        return source != null && SOURCE_LEGACY.equalsIgnoreCase(source.trim());
    }

    /** 旧口径的数字可用，但口径不是 L6：明确标记降级，避免两份数字被当成同一件事。 */
    private Map<String, Object> degrade(Map<String, Object> out, String source, String reason) {
        out.put("metricSource", source);
        out.put("degraded", true);
        out.put("degradedReason", reason);
        out.put("metricsAvailable", out.get("metrics") instanceof Map);
        return out;
    }

    // ------------------------------------------------------------------ legacy（MySQL）

    private Map<String, Object> collectLegacy(ReportModels.ReportScope scope, ViewModels.DatasetView dataset,
                                              Window window) {
        MetricQuery today = query(window.start(), window.end(), scope.sku(), scope.datasetKey());
        ViewModels.Overview overview = statisticsService.overview(today);
        if (overview == null) {
            throw new com.xiaomi.eagle.common.BusinessException("本期统计取数为空：" + window.start());
        }

        ViewModels.Overview previous = null;
        if (window.previousStart() != null) {
            previous = statisticsService.overview(
                    query(window.previousStart(), window.previousEnd(), scope.sku(), scope.datasetKey()));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reportType", scope.reportType());
        out.put("bizDate", scope.bizDate().toString());
        out.put("scopeKey", scope.scopeKey());
        out.put("scope", Map.of(
                "datasetKey", scope.datasetKey(),
                "sku", scope.sku() == null ? "" : scope.sku(),
                "wholeDataset", scope.sku() == null));

        out.put("range", range(window));

        Map<String, Object> metrics = facts.metricMap(overview);
        // 契约字段补齐：旧口径里「有效评论」就等于 good+mid+bad，故 T=C
        metrics.put("T", nullSafe(overview.getTotalComments()));
        metrics.put("C", nullSafe(overview.getTotalComments()));
        metrics.put("N", nullSafe(overview.getBadCount()));
        metrics.put("K", null);
        metrics.put("badRateNT", overview.getBadRate());
        metrics.put("badRateNC", overview.getBadRate());
        metrics.put("sentimentCoverage", nullSafe(overview.getTotalComments()) == 0L ? null : 1d);
        out.put("metrics", metrics);
        out.put("metricStatus", legacyStatus(overview));
        out.put("metricNotes", Map.of("K", "旧口径不计算完整标签负面"));
        out.put("metricSource", SOURCE_LEGACY);
        out.put("metricContractVersion", "legacy-mysql");
        out.put("metricResultVersion", null);
        out.put("dataStatus", "OK");
        out.put("dataStatusReasons", List.of());
        out.put("comparison", comparison(overview, previous));
        out.put("skus", skuRows(today));
        out.put("trend", trendRows(window, scope.datasetKey()));
        out.put("tags", tagRows(overview, today));
        out.put("evidence", evidenceRows(today));
        out.put("zeroComments", nullSafe(overview.getTotalComments()) == 0L);
        return out;
    }

    /** 旧口径只有 OK/ZERO 两态：它拿不到索引缺失/查询失败的区别，只能靠调用方判断。 */
    private Map<String, Object> legacyStatus(ViewModels.Overview overview) {
        String counts = nullSafe(overview.getTotalComments()) == 0L ? "ZERO" : "OK";
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("T", counts);
        status.put("C", counts);
        status.put("N", counts);
        status.put("K", "UNKNOWN");
        status.put("N/T", overview.getBadRate() == null ? "N/A" : counts);
        status.put("N/C", overview.getBadRate() == null ? "N/A" : counts);
        status.put("totalComments", counts);
        status.put("badCount", counts);
        status.put("goodCount", counts);
        status.put("badRate", overview.getBadRate() == null ? "N/A" : counts);
        return status;
    }

    private Map<String, Object> range(Window window) {
        Map<String, Object> range = new LinkedHashMap<>();
        range.put("start", window.start().toString());
        range.put("end", window.end().toString());
        range.put("days", ChronoUnit.DAYS.between(window.start(), window.end()) + 1);
        range.put("previousStart", window.previousStart() == null ? null : window.previousStart().toString());
        range.put("previousEnd", window.previousEnd() == null ? null : window.previousEnd().toString());
        range.put("trendStart", window.trendStart().toString());
        range.put("trendEnd", window.trendEnd().toString());
        return range;
    }

    /**
     * 报告自己的取数条件：数据集来自任务范围，不能靠全局默认值兜底。
     * 少了 datasetKey，商品日报在「别的数据集也有同名商品」时会串号。
     */
    private MetricQuery query(LocalDate start, LocalDate end, String sku, String datasetKey) {
        MetricQuery query = sku == null || sku.isBlank()
                ? facts.range(start, end) : facts.skuScope(start, end, sku);
        query.setPeriod("day");
        query.setDatasetKey(datasetKey);
        return query;
    }

    private Map<String, Object> comparison(ViewModels.Overview today, ViewModels.Overview previous) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", previous != null);
        out.put("previous", previous == null ? null : facts.metricMap(previous));
        Double deltaRate = today.getBadRate() == null || previous == null || previous.getBadRate() == null
                ? null : round(today.getBadRate() - previous.getBadRate());
        Long deltaTotal = previous == null ? null
                : nullSafe(today.getTotalComments()) - nullSafe(previous.getTotalComments());
        out.put("badRateDelta", deltaRate);
        out.put("totalDelta", deltaTotal);
        return out;
    }

    private List<Map<String, Object>> skuRows(MetricQuery query) {
        List<Map<String, Object>> rows = new ArrayList<>();
        facts.skuStats(query.getStartDate(), query.getEndDate()).stream()
                .limit(Math.max(properties.getMaxSkus(), 1))
                .forEach(s -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("sku", s.getSku());
                    row.put("productId", s.getProductId());
                    row.put("total", s.getTotal());
                    row.put("badCount", s.getBadCount());
                    row.put("badRate", s.getBadRate());
                    row.put("psi", s.getPsi());
                    rows.add(row);
                });
        return rows;
    }

    private List<Map<String, Object>> trendRows(Window window, String datasetKey) {
        MetricQuery query = query(window.trendStart(), window.trendEnd(), null, datasetKey);
        query.setPeriod("day");
        query.setPeriods((int) (ChronoUnit.DAYS.between(window.trendStart(), window.trendEnd()) + 1));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ViewModels.TrendPoint p : statisticsService.trend(query)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("period", p.getPeriod());
            row.put("total", p.getTotal());
            row.put("badCount", p.getBadCount());
            row.put("badRate", p.getBadRate());
            rows.add(row);
        }
        return rows;
    }

    /**
     * 标签分布：两个分母必须分开。
     *
     * <p>{@code sharePct} = 该标签命中的去重负面评论数 ÷ 同范围全部负面评论数（多标签之和可 >100%）；
     * {@code tagBadRate} = 该标签负面数 ÷ 该标签下全部评论数。
     */
    private List<Map<String, Object>> tagRows(ViewModels.Overview overview, MetricQuery query) {
        long negativeTotal = nullSafe(overview.getBadCount());
        List<ViewModels.FocusPoint> focus = facts.negativeTags(query, 60);
        List<Map<String, Object>> rows = new ArrayList<>();
        focus.stream()
                .limit(Math.max(properties.getMaxTagBuckets(), 1))
                .forEach(f -> {
                    long negative = nullSafe(f.getNegativeCount());
                    long total = nullSafe(f.getTotal());
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("tagName", f.getTagName());
                    row.put("tagPath", f.getTagPath());
                    row.put("tagId", f.getTagId());
                    row.put("negativeCount", negative);
                    row.put("negativeTotal", negativeTotal);
                    row.put("tagTotal", total);
                    row.put("sharePct", negativeTotal == 0 ? 0d : round(negative * 100d / negativeTotal));
                    row.put("tagBadRate", total == 0 ? 0d : round(negative * 100d / total));
                    row.put("onlyNegative", total > 0 && total <= negative);
                    rows.add(row);
                });
        return rows;
    }

    /** 证据：本期（有商品范围就限该商品）的差评评论，ID 即校验用的证据集合。 */
    private List<Map<String, Object>> evidenceRows(MetricQuery query) {
        MetricQuery scoped = facts.copy(query);
        scoped.setSentiment(-1);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (com.xiaomi.eagle.ai.AiDemoModels.Quote q : facts.quotes(scoped)) {
            if (rows.size() >= Math.max(properties.getMaxEvidence(), 1)) {
                break;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", q.getId());
            row.put("sku", productSkuOf(q));
            row.put("sentimentLabel", q.getSentimentLabel());
            row.put("content", q.getContent());
            row.put("commentDate", q.getCommentDate());
            row.put("tagName", q.getTagName());
            rows.add(row);
        }
        return rows;
    }

    // ------------------------------------------------------------------ 就绪核对

    /**
     * 就绪凭据 vs 实际取数：条数或水位对不上说明统计期间数据在变，交给上层重新等待。
     *
     * <p>只对 legacy 口径做数值比对：就绪侧按 {@code bizDate} 计数，L6 指标按 {@code publishTime}
     * 左闭右开计数，两者不是同一个分母。拿它们比会得到「数据在变」的假警报，让任务在
     * WAITING_DATA 上无限重查。L6 模式下数据的「变没变」由 {@code dataVersion} 复核兜住。
     */
    @SuppressWarnings("unchecked")
    private void verify(ReportModels.Readiness readiness, Map<String, Object> out) {
        if (readiness == null || readiness.credential() == null) {
            return;
        }
        if (SOURCE_L6.equals(out.get("metricSource"))) {
            log.debug("l6 metrics skip count credential check (不同分母)：{}", readiness.credential().dataCount());
            return;
        }
        ReportModels.Readiness.Credential credential = readiness.credential();
        Object metricsRaw = out.get("metrics");
        if (!(metricsRaw instanceof Map<?, ?> metrics)) {
            return;
        }
        Object totalRaw = metrics.get("totalComments");
        if (!(totalRaw instanceof Number number)) {
            // 口径不可用时没有「条数」可比，交给降级逻辑，不要伪装成数据变化
            return;
        }
        long actual = number.longValue();
        if (actual != credential.dataCount()) {
            throw new DataChangedException("统计期间数据发生变化：就绪时 " + credential.dataCount()
                    + " 条，取数为 " + actual + " 条，业务日期 " + credential.bizDate());
        }
    }

    /** 取数期间数据版本变了：重回 WAITING_DATA，不算失败。 */
    public static class DataChangedException extends RuntimeException {
        public DataChangedException(String message) {
            super(message);
        }
    }

    private String productSkuOf(com.xiaomi.eagle.ai.AiDemoModels.Quote quote) {
        if (quote.getId() == null) {
            return null;
        }
        return commentRepository.findById(quote.getId()).map(Comment::getSku).orElse(null);
    }

    private static LocalDate max(LocalDate a, LocalDate b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.isAfter(b) ? a : b;
    }

    private static LocalDate min(LocalDate a, LocalDate b) {
        if (a == null || b == null) {
            return a == null ? b : a;
        }
        return a.isBefore(b) ? a : b;
    }

    private static double round(double value) {
        return Math.round(value * 100d) / 100d;
    }
}
