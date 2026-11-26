package com.xiaomi.eagle.ai;

import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import com.xiaomi.eagle.service.StatisticsService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 当日舆情排行（只读）。
 *
 * <p>为什么单独建一个服务：首页短入口和研判中心的完整排行必须来自同一套排序，
 * 而看板原有的 {@code GET /api/dashboard/ranking} 按 PSI 降序（口碑好的在前），
 * 直接取前 3 名会把问题最轻的商品当成「严重舆情」。这里复用
 * {@link AiDemoService#skuStats} 与 {@link AiToolService#sortForMetric} 的差评率口径，
 * 并把严重级别、中位数、预警状态、Top 差评点一次性算好，前端只展示。
 *
 * <p>本服务只读：不打模型、不写报告缓存、不触发 alerts/scan。
 */
@Service
@RequiredArgsConstructor
public class OpinionRankingService {

    /** 与 AiDemoService / AiToolService 的样本阈值保持一致。 */
    private static final long MIN_SAMPLE = 20;

    private final AiDemoService aiDemoService;
    private final StatisticsService statisticsService;
    private final BeautyDemoDatasetService datasetService;

    @Transactional(readOnly = true)
    public ViewModels.OpinionRanking ranking(String dateText) {
        boolean defaultDate = dateText == null || dateText.isBlank();
        LocalDate date = defaultDate ? datasetService.current().getDefaultScanDate() : parse(dateText);
        if (date == null) {
            date = datasetService.current().getDefaultScanDate();
            defaultDate = true;
        }

        // 窗口固定为当天；忽略品类 / 品牌 / 渠道等筛选，避免把筛选区间混进当日排行
        MetricQuery query = new MetricQuery();
        query.setPeriod("day");
        query.setStartDate(date);
        query.setEndDate(date);

        List<AiDemoModels.SkuStat> stats = new ArrayList<>(aiDemoService.skuStats(date, date));
        stats.removeIf(s -> AiDemoService.nullSafe(s.getTotal()) <= 0);

        List<AiDemoModels.AlertBrief> alerts = aiDemoService.alertsCovering(date, date);
        Map<String, Integer> alertCounts = new LinkedHashMap<>();
        Map<String, List<AiDemoModels.AlertBrief>> alertsBySku = new LinkedHashMap<>();
        for (AiDemoModels.AlertBrief alert : alerts) {
            if (alert.getTargetName() == null) {
                continue;
            }
            alertCounts.merge(alert.getTargetName(), 1, Integer::sum);
            alertsBySku.computeIfAbsent(alert.getTargetName(), k -> new ArrayList<>()).add(alert);
        }

        // 排行顺序必须走后端：差评率降序，差评量破并列
        List<AiDemoModels.SkuStat> sorted = AiToolService.sortForMetric(stats, alertCounts, "badRate");

        ViewModels.Overview overview = statisticsService.overview(query);
        double median = medianBadRate(sorted);
        double avgBadRate = overview == null || overview.getBadRate() == null ? 0d : overview.getBadRate();

        List<ViewModels.OpinionItem> items = new ArrayList<>();
        int rank = 1;
        for (AiDemoModels.SkuStat stat : sorted) {
            long total = AiDemoService.nullSafe(stat.getTotal());
            boolean sampleOk = total >= MIN_SAMPLE;
            double badRate = stat.getBadRate() == null ? 0d : stat.getBadRate();
            int alertCount = alertCounts.getOrDefault(stat.getSku(), 0);
            String alertStatus = pickAlertStatus(alertsBySku.get(stat.getSku()));

            String severity = severity(sampleOk, badRate, median, avgBadRate, alertCount);

            IssueSummary issueSummary = issueSummary(stat, date);
            items.add(ViewModels.OpinionItem.builder()
                    .rank(rank++)
                    .productId(stat.getProductId())
                    .sku(stat.getSku())
                    .total(stat.getTotal())
                    .goodCount(stat.getGoodCount())
                    .midCount(stat.getMidCount())
                    .badCount(stat.getBadCount())
                    .psi(stat.getPsi())
                    .goodRate(total > 0 ? AiDemoService.nullSafe(stat.getGoodCount()) * 100d / total : 0d)
                    .badRate(stat.getBadRate())
                    .sampleOk(sampleOk)
                    .severity(severity)
                    .severityLabel(label(severity))
                    .alertCount(alertCount)
                    .alertStatus(alertStatus)
                    .dispersed(issueSummary.dispersed())
                    .topIssues(issueSummary.issues())
                    .build());
        }

        return ViewModels.OpinionRanking.builder()
                .date(date.toString())
                .defaultDate(defaultDate)
                .overview(overview == null ? null : ViewModels.OpinionOverview.builder()
                        .totalComments(overview.getTotalComments())
                        .psi(overview.getPsi())
                        .goodRate(overview.getGoodRate())
                        .badRate(overview.getBadRate())
                        .badCount(overview.getBadCount())
                        .build())
                .items(items)
                .build();
    }

    /**
     * 严重级别只在后端算：样本不足一律不标严重，避免 1 条差评就排第一；
     * 当天该商品有相关预警（无论已解决与否）也算严重，但预警状态照原值展示，不写成待办。
     */
    static String severity(boolean sampleOk, double badRate, double median, double avgBadRate, int alertCount) {
        if (!sampleOk) {
            return "NORMAL";
        }
        if ((median > 0 && badRate >= median * 2) || alertCount > 0) {
            return "HIGH";
        }
        return badRate > avgBadRate ? "WATCH" : "NORMAL";
    }

    private LocalDate parse(String text) {
        try {
            return LocalDate.parse(text.trim());
        } catch (RuntimeException e) {
            throw new com.xiaomi.eagle.common.BusinessException("date 需为 yyyy-MM-dd");
        }
    }

    /** 其余商品差评率中位数：取当天全部有评论商品的 badRate。 */
    private double medianBadRate(List<AiDemoModels.SkuStat> stats) {
        if (stats.isEmpty()) {
            return 0d;
        }
        List<Double> rates = stats.stream()
                .map(s -> s.getBadRate() == null ? 0d : s.getBadRate())
                .sorted()
                .toList();
        int n = rates.size();
        return n % 2 == 1 ? rates.get(n / 2) : (rates.get(n / 2 - 1) + rates.get(n / 2)) / 2d;
    }

    /** 同一商品可能有多条预警：优先未处理，其次任意非已解决，最后已解决。 */
    private String pickAlertStatus(List<AiDemoModels.AlertBrief> alerts) {
        if (alerts == null || alerts.isEmpty()) {
            return null;
        }
        String unresolved = null;
        String any = null;
        for (AiDemoModels.AlertBrief a : alerts) {
            String s = a.getStatus() == null ? "" : a.getStatus().toUpperCase(Locale.ROOT);
            if (any == null) {
                any = a.getStatus();
            }
            if ("NEW".equals(s)) {
                return a.getStatus();
            }
            if (!"RESOLVED".equals(s) && unresolved == null) {
                unresolved = a.getStatus();
            }
        }
        return unresolved != null ? unresolved : any;
    }

    private String label(String severity) {
        return switch (severity) {
            case "HIGH" -> "严重";
            case "WATCH" -> "关注";
            default -> "一般";
        };
    }

    /**
     * 当日 Top 差评点：复用统计服务的聚焦点，只为该商品取负向标签。
     * 没有负向标签时返回空数组——前端只显示商品名，不编标签。
     */
    /** 差评点汇总：没有明显突出的槽点时标为分散，不硬挑两个标签冒充「主要」。 */
    private record IssueSummary(List<ViewModels.OpinionIssue> issues, boolean dispersed) {}

    private IssueSummary issueSummary(AiDemoModels.SkuStat stat, LocalDate date) {
        MetricQuery q = new MetricQuery();
        q.setPeriod("day");
        q.setStartDate(date);
        q.setEndDate(date);
        if (stat.getProductId() != null) {
            q.setProductId(stat.getProductId());
        } else {
            q.setSku(stat.getSku());
        }
        List<ViewModels.FocusPoint> points = statisticsService.focusPoints(q, 40);
        // 叶子标签在演示数据里常常条数相同（例如都是 2 条），直接取前两个等于按标签 id 撞运气；
        // 这里按 tagPath 的第二段（如「保湿体验」「物流运输」）汇总，得到的差评点更贴近用户能理解的槽点。
        Map<String, Long> byCategory = new LinkedHashMap<>();
        for (ViewModels.FocusPoint p : points) {
            if (p.getNegativeCount() == null || p.getNegativeCount() <= 0) {
                continue;
            }
            String category = categoryOf(p);
            byCategory.merge(category, p.getNegativeCount(), Long::sum);
        }
        if (byCategory.isEmpty()) {
            return new IssueSummary(List.of(), false);
        }
        long max = byCategory.values().stream().mapToLong(Long::longValue).max().orElse(0);
        long tied = byCategory.values().stream().filter(v -> v == max).count();
        // 演示数据里常见「9 个标签各 2 条」：此时没有突出槽点，直接说明分散，避免按 id 顺序挑两个假的主要差评点
        boolean dispersed = byCategory.size() >= 5 && tied >= 3;
        List<ViewModels.OpinionIssue> issues = byCategory.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(2)
                .map(e -> ViewModels.OpinionIssue.builder()
                        .tagName(e.getKey())
                        .negativeCount(e.getValue())
                        .build())
                .toList();
        return new IssueSummary(dispersed ? List.of() : issues, dispersed);
    }

    /** tagPath 形如「产品 / 保湿体验 / 保湿体验评价 / 保湿体验负向」，取第二段做差评点分类。 */
    private String categoryOf(ViewModels.FocusPoint point) {
        String path = point.getTagPath();
        if (path != null) {
            String[] parts = path.split("/");
            if (parts.length >= 2 && !parts[1].isBlank()) {
                return parts[1].trim();
            }
        }
        return point.getTagName();
    }
}
