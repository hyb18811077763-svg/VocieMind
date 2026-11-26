package com.xiaomi.eagle.ai;

import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import com.xiaomi.eagle.service.StatisticsService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 组装回答下方的「数据回显」。规则链路（ruleAsk）与工具链路（agentAsk）共用这一份，
 * 否则同一句问题会在两种开关状态下给出两套数字口径。
 *
 * <p>硬规则：回显里的数字只来自 {@link StatisticsService}（也就是页面同一套统计），
 * 不从模型写的句子里反解析，也不让前端二次计算差评率 / PSI / 环比。
 */
@Component
@RequiredArgsConstructor
public class AiEvidenceAssembler {

    private final StatisticsService statisticsService;
    private final BeautyDemoDatasetService datasetService;

    /**
     * @param intent   本轮意图（RANKING / SKU_STATUS / TREND / NEGATIVE_REASON / OVERVIEW / ALERT / AGENT）
     * @param skuName  官方商品名；全盘为 null
     * @param start    窗口开始（与请求 date 同一天）
     * @param end      窗口结束
     * @param metrics  本轮统计数字，键名沿用 NlResponse.metrics
     * @param quotes   已挑好的差评摘录（最多 3 条）
     * @param sources  来源行（工具名 + 参数，或规则取数接口）
     */
    public AiDemoModels.EvidenceBlock build(String intent, String skuName, LocalDate start, LocalDate end,
                                            Map<String, Object> metrics, List<AiDemoModels.Quote> quotes,
                                            List<String> sources) {
        if (start == null || end == null) {
            return null;
        }
        AiDemoModels.EvidenceBlock block = AiDemoModels.EvidenceBlock.builder()
                .skuName(skuName)
                .windowStart(start.toString())
                .windowEnd(end.toString())
                .metrics(cards(skuName, start, end, metrics))
                .charts(charts(intent, skuName, start, end))
                .quotes(quotes == null ? List.of() : quotes)
                .sources(sources == null ? List.of() : sources)
                .links(links(skuName, start, end))
                .build();
        // 四个模块都空时整块不返回，前端就不会画一行空白
        if (block.getMetrics().isEmpty() && block.getCharts().isEmpty()
                && block.getQuotes().isEmpty() && block.getLinks().isEmpty()) {
            return null;
        }
        return block;
    }

    // ------------------------------------------------------------------ 指标卡

    /** 四张卡按「评论数 / 差评数 / 差评率 / PSI」固定顺序；缺哪项就不出哪张。 */
    private List<AiDemoModels.EvidenceMetric> cards(String skuName, LocalDate start, LocalDate end,
                                                   Map<String, Object> metrics) {
        List<AiDemoModels.EvidenceMetric> cards = new ArrayList<>();
        if (metrics == null || metrics.isEmpty()) {
            return cards;
        }
        ViewModels.Overview prev = previousOverview(skuName, end);

        Double total = number(metrics.get("totalComments"));
        Double bad = number(metrics.get("badCount"));
        Double badRate = number(metrics.get("badRate"));
        Double psi = number(metrics.get("psi"));

        if (total != null) {
            cards.add(metric("totalComments", "评论数", total, "条",
                    prev == null ? null : prev.getTotalComments(), "条", "neutral", true));
        }
        if (bad != null) {
            cards.add(metric("badCount", "差评数", bad, "条",
                    prev == null ? null : prev.getBadCount(), "条", "worseWhenUp", false));
        }
        if (badRate != null) {
            cards.add(metric("badRate", "差评率", badRate, "%",
                    prev == null ? null : prev.getBadRate(), "pt", "worseWhenUp", false));
        }
        if (psi != null) {
            cards.add(metric("psi", "PSI", psi, "",
                    prev == null ? null : prev.getPsi(), "pt", "betterWhenUp", false));
        }
        return cards;
    }

    /**
     * @param unit     卡片数值单位
     * @param prevUnit 环比单位：条 / pt（个百分点）
     * @param direction neutral 评论量不着色；worseWhenUp 上升变红；betterWhenUp 上升变绿
     * @param integer  是否整数（评论数、差评数）
     */
    private AiDemoModels.EvidenceMetric metric(String key, String label, double value, String unit,
                                               Number previous, String prevUnit, String direction,
                                               boolean integer) {
        AiDemoModels.EvidenceMetric.EvidenceMetricBuilder builder = AiDemoModels.EvidenceMetric.builder()
                .key(key)
                .label(label)
                // 整数卡保留整数，避免前端出现 30.0 条
                .value(integer ? (Number) Math.round(value) : round2(value))
                .unit(unit);
        if (previous == null || previous.doubleValue() == 0.0) {
            return builder.build();
        }
        double delta = value - previous.doubleValue();
        builder.delta(integer ? (Number) Math.round(delta) : round2(delta));
        if ("条".equals(prevUnit)) {
            builder.deltaText(String.format(Locale.ROOT, "较上日 %+d 条", Math.round(delta)));
        } else {
            builder.deltaText(String.format(Locale.ROOT, "较上日 %+.1f 个百分点", delta));
        }
        if ("neutral".equals(direction) || Math.abs(delta) < 1e-9) {
            builder.deltaDirection("neutral");
        } else if ("betterWhenUp".equals(direction)) {
            builder.deltaDirection(delta > 0 ? "up" : "down");
        } else {
            builder.deltaDirection(delta > 0 ? "down" : "up");
        }
        return builder.build();
    }

    /** 对比对象是窗口末日的前一日；越出数据集区间或当天没有评论则返回 null（前端不画箭头）。 */
    private ViewModels.Overview previousOverview(String skuName, LocalDate end) {
        LocalDate prevDay = end.minusDays(1);
        LocalDate[] range = datasetRange();
        if (range != null && range[0] != null && prevDay.isBefore(range[0])) {
            return null;
        }
        MetricQuery query = new MetricQuery();
        query.setDatasetKey(AiDatasetScope.current());
        query.setStartDate(prevDay);
        query.setEndDate(prevDay);
        query.setPeriod("day");
        query.setPeriods(1);
        if (StringUtils.hasText(skuName)) {
            query.setSku(skuName);
        }
        ViewModels.Overview overview = statisticsService.overview(query);
        if (overview == null || overview.getTotalComments() == null || overview.getTotalComments() == 0) {
            return null;
        }
        return overview;
    }

    // ------------------------------------------------------------------ 图表

    private List<AiDemoModels.EvidenceChart> charts(String intent, String skuName, LocalDate start, LocalDate end) {
        List<AiDemoModels.EvidenceChart> charts = new ArrayList<>();
        String key = intent == null ? "" : intent.toUpperCase(Locale.ROOT);
        if ("RANKING".equals(key)) {
            AiDemoModels.EvidenceChart ranking = rankingChart(start, end);
            if (ranking != null) {
                charts.add(ranking);
            }
        }
        if ("NEGATIVE_REASON".equals(key)) {
            AiDemoModels.EvidenceChart pie = tagPieChart(start, end);
            if (pie != null) {
                charts.add(pie);
            }
        }
        // 单品/趋势要一条 7 天线；排名问题额外给第 1 名补趋势，和静态预览的主示例一致
        boolean wantLine = "SKU_STATUS".equals(key) || "TREND".equals(key) || "AGENT".equals(key)
                || ("RANKING".equals(key) && StringUtils.hasText(skuName));
        if (wantLine || "OVERVIEW".equals(key)) {
            AiDemoModels.EvidenceChart line = trendChart(skuName, end);
            if (line != null) {
                charts.add(line);
            }
        }
        return charts;
    }

    /** Top3 横条：按差评率降序取前三，画图时反转成从低到高（Y 轴最上面是最差的那个）。 */
    private AiDemoModels.EvidenceChart rankingChart(LocalDate start, LocalDate end) {
        List<ViewModels.RankItem> items = statisticsService.skuRanking(range(start, end), 50).stream()
                .filter(r -> r.getBadRate() != null && r.getTotal() != null && r.getTotal() > 0)
                .sorted(Comparator.comparingDouble((ViewModels.RankItem r) -> r.getBadRate()).reversed())
                .limit(3)
                .collect(Collectors.toList());
        if (items.isEmpty()) {
            return null;
        }
        List<ViewModels.RankItem> ascending = new ArrayList<>(items);
        java.util.Collections.reverse(ascending);
        return AiDemoModels.EvidenceChart.builder()
                .type("bar")
                .title("问题商品 Top3（按差评率）")
                .unit("%")
                .categories(ascending.stream().map(ViewModels.RankItem::getName).toList())
                .series(List.of(AiDemoModels.EvidenceSeries.builder()
                        .name("差评率")
                        .data(ascending.stream().map(r -> round2(r.getBadRate())).toList())
                        .build()))
                .build();
    }

    /** 近 7 天差评率：缺失日留 null（图上断点），不能补 0，否则等于说「当天差评率 0%」。 */
    private AiDemoModels.EvidenceChart trendChart(String skuName, LocalDate end) {
        LocalDate from = end.minusDays(6);
        LocalDate[] range = datasetRange();
        if (range != null && range[0] != null && from.isBefore(range[0])) {
            from = range[0];
        }
        if (from.isAfter(end)) {
            return null;
        }
        MetricQuery query = new MetricQuery();
        query.setDatasetKey(AiDatasetScope.current());
        query.setStartDate(from);
        query.setEndDate(end);
        query.setPeriod("day");
        query.setPeriods((int) (end.toEpochDay() - from.toEpochDay()) + 1);
        if (StringUtils.hasText(skuName)) {
            query.setSku(skuName);
        }
        Map<String, Double> byDay = new LinkedHashMap<>();
        for (ViewModels.TrendPoint point : statisticsService.trend(query)) {
            if (point.getPeriod() != null) {
                byDay.put(point.getPeriod(), point.getBadRate() == null ? null : round2(point.getBadRate()));
            }
        }
        List<String> categories = new ArrayList<>();
        List<Double> data = new ArrayList<>();
        LocalDate cursor = from;
        while (!cursor.isAfter(end)) {
            String day = cursor.toString();
            categories.add(day.substring(5));
            data.add(byDay.get(day));
            cursor = cursor.plusDays(1);
        }
        if (data.stream().allMatch(Objects::isNull)) {
            return null;
        }
        return AiDemoModels.EvidenceChart.builder()
                .type("line")
                .title((StringUtils.hasText(skuName) ? skuName : "全盘") + " 近 7 天差评率")
                .unit("%")
                .categories(categories)
                .series(List.of(AiDemoModels.EvidenceSeries.builder().name("差评率").data(data).build()))
                .build();
    }

    /** 差评原因饼图：负向标签前 6 个，其余合并成「其他」，避免扇区碎到看不清。 */
    private AiDemoModels.EvidenceChart tagPieChart(LocalDate start, LocalDate end) {
        MetricQuery query = new MetricQuery();
        query.setDatasetKey(AiDatasetScope.current());
        query.setStartDate(start);
        query.setEndDate(end);
        query.setPeriod("day");
        query.setPeriods(1);
        query.setSentiment(-1);
        List<ViewModels.FocusPoint> points = statisticsService.focusPoints(query, 20);
        List<ViewModels.FocusPoint> sorted = points.stream()
                .filter(p -> p.getNegativeCount() != null && p.getNegativeCount() > 0)
                .sorted(Comparator.comparingLong(ViewModels.FocusPoint::getNegativeCount).reversed())
                .collect(Collectors.toList());
        if (sorted.isEmpty()) {
            return null;
        }
        List<String> categories = new ArrayList<>();
        List<Double> data = new ArrayList<>();
        long other = 0;
        for (int i = 0; i < sorted.size(); i++) {
            ViewModels.FocusPoint point = sorted.get(i);
            if (i < 6) {
                categories.add(point.getTagName() == null ? "未命名标签" : point.getTagName());
                data.add((double) point.getNegativeCount());
            } else {
                other += point.getNegativeCount();
            }
        }
        if (other > 0) {
            categories.add("其他");
            data.add((double) other);
        }
        return AiDemoModels.EvidenceChart.builder()
                .type("pie")
                .title("差评标签占比")
                .unit("条")
                .categories(categories)
                .series(List.of(AiDemoModels.EvidenceSeries.builder().name("差评数").data(data).build()))
                .build();
    }

    // ------------------------------------------------------------------ 跳转

    /**
     * 检索页的 sku 下拉用的是 Product.sku（演示数据里就是官方中文名），
     * 所以这里只能传官方名，传「精华A」或 externalSkuId 都筛不出结果。
     */
    private List<AiDemoModels.EvidenceLink> links(String skuName, LocalDate start, LocalDate end) {
        List<AiDemoModels.EvidenceLink> links = new ArrayList<>();
        Map<String, Object> dashboard = new LinkedHashMap<>();
        if (StringUtils.hasText(skuName)) {
            dashboard.put("sku", skuName);
        }
        dashboard.put("startDate", start.toString());
        dashboard.put("endDate", end.toString());
        dashboard.put("period", start.equals(end) ? "day" : "week");
        links.add(AiDemoModels.EvidenceLink.builder()
                .label("去看板查看").route("/dashboard").query(dashboard).build());

        Map<String, Object> search = new LinkedHashMap<>();
        if (StringUtils.hasText(skuName)) {
            search.put("sku", skuName);
        }
        search.put("sentiment", "差评");
        search.put("startDate", start.toString());
        search.put("endDate", end.toString());
        links.add(AiDemoModels.EvidenceLink.builder()
                .label("去评论检索").route("/search").query(search).build());
        return links;
    }

    // ------------------------------------------------------------------ 工具

    private MetricQuery range(LocalDate start, LocalDate end) {
        MetricQuery query = new MetricQuery();
        query.setDatasetKey(AiDatasetScope.current());
        query.setStartDate(start);
        query.setEndDate(end);
        query.setPeriod("day");
        query.setPeriods((int) Math.max(1, end.toEpochDay() - start.toEpochDay() + 1));
        return query;
    }

    private LocalDate[] datasetRange() {
        try {
            return datasetService.commentDateRange();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Double number(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value instanceof CharSequence s) {
            try {
                return Double.parseDouble(s.toString().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private Double round2(double value) {
        return Math.round(value * 100d) / 100d;
    }
}
