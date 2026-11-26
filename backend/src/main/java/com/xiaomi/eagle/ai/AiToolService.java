package com.xiaomi.eagle.ai;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.common.PageResult;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.Category;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.repository.CategoryRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import com.xiaomi.eagle.service.CommentService;
import com.xiaomi.eagle.service.StatisticsService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 工具接口的只读取数层：{@code POST /api/ai/tools/*} 的唯一数据来源。
 *
 * <p>为什么单独一层：agent 链路要求「模型决定问什么、Java 决定给什么数」。
 * 工具只读、只算、只回 facts，不写库、不触发预警扫描，也不把模型的原话当参数
 * 直接拼 SQL。所有日期 / 商品 / 枚举都在这里用 {@link AiQueryParser} 校验。
 *
 * <p>数字口径复用 {@link AiDemoService} 的取数助手（metricMap / negativeTags /
 * quotes / alertsCovering / skuStats），避免工具与规则链路算出两套数字。
 */
@Service
@RequiredArgsConstructor
public class AiToolService {

    /** 与规则链路一致的样本门槛：样本不足的商品不能当「最严重」的第一结论。 */
    private static final long MIN_SAMPLE = 20;

    private final StatisticsService statisticsService;
    private final CommentService commentService;
    private final BeautyDemoDatasetService datasetService;
    private final ProductRepository productRepository;
    private final CategoryRepository categoryRepository;
    /** 共享取数助手：不再依赖 AiDemoService，避免 Agent → Tool → DemoService 的循环依赖。 */
    private final AiFactsService factsService;
    private final ActionPlaybookService actionPlaybookService;

    /** 工具名 → 是否已知；控制器据此在调用前拒绝拼错的工具。共 7 个只读工具。 */
    public static final Set<String> TOOL_NAMES = Set.of(
            "get_overview", "get_sku_status", "get_trend",
            "get_negative_reasons", "get_alerts", "get_sku_ranking",
            "get_action_playbook");

    public Map<String, Object> invoke(String toolName, Map<String, Object> args) {
        String name = toolName == null ? "" : toolName.trim();
        return switch (name) {
            case "get_overview" -> getOverview(args);
            case "get_sku_status" -> getSkuStatus(args);
            case "get_trend" -> getTrend(args);
            case "get_negative_reasons" -> getNegativeReasons(args);
            case "get_alerts" -> getAlerts(args);
            case "get_sku_ranking" -> getSkuRanking(args);
            case "get_action_playbook" -> getActionPlaybook(args);
            default -> throw new BusinessException("不支持的工具「" + name + "」");
        };
    }

    // ------------------------------------------------------------------ 6.1 总览

    public Map<String, Object> getOverview(Map<String, Object> args) {
        Map<String, Object> a = safe(args);
        LocalDate day = baseDay();
        LocalDate[] win = AiQueryParser.toolRange(a, day, datasetStart(), datasetEnd());
        String category = AiQueryParser.requireCategory(a.get("category"), currentCategoryNames());

        MetricQuery query = factsService.range(win[0], win[1]);
        if (category != null) {
            factsService.applyCategory(query, category);
        }
        ViewModels.Overview overview = statisticsService.overview(query);
        List<ViewModels.FocusPoint> tags = factsService.negativeTags(query, 5);
        long badCount = overview == null ? 0L : AiDemoService.nullSafe(overview.getBadCount());

        Map<String, Object> data = envelope("POST /api/ai/tools/get_overview", a);
        putRange(data, win);
        data.put("category", category);
        data.put("today", factsService.metricMap(overview));
        data.put("negativeTags", factsService.focusFacts(tags));
        data.put("negativeTagCount", tags.size());
        data.put("topNegativeCount", tags.isEmpty() ? 0L : AiDemoService.nullSafe(tags.get(0).getNegativeCount()));
        data.put("tagDispersion", factsService.isDispersion(tags, badCount));
        data.put("quotes", factsService.quoteFacts(factsService.quotes(query)));
        return data;
    }

    // ------------------------------------------------------------------ 6.2 单品

    public Map<String, Object> getSkuStatus(Map<String, Object> args) {
        Map<String, Object> a = safe(args);
        Product product = AiQueryParser.requireProduct(str(a.get("sku")), products());
        LocalDate day = baseDay();
        LocalDate[] win = AiQueryParser.toolRange(a, day, datasetStart(), datasetEnd());

        MetricQuery query = factsService.skuScope(win[0], win[1], product.getTitle());
        ViewModels.Overview overview = statisticsService.overview(query);
        List<ViewModels.FocusPoint> tags = factsService.negativeTags(query, 5);
        List<AiDemoModels.AlertBrief> alerts = factsService.alertsCovering(win[0], win[1]);
        AiDemoModels.AlertBrief alert = alerts.stream()
                .filter(item -> product.getTitle().equals(item.getTargetName()))
                .findFirst().orElse(null);
        long badCount = overview == null ? 0L : AiDemoService.nullSafe(overview.getBadCount());

        Map<String, Object> data = envelope("POST /api/ai/tools/get_sku_status", a);
        putRange(data, win);
        data.put("sku", product.getTitle());
        data.put("productId", product.getId());
        data.put("today", factsService.metricMap(overview));
        data.put("negativeTags", factsService.focusFacts(tags));
        data.put("negativeTagCount", tags.size());
        data.put("topNegativeCount", tags.isEmpty() ? 0L : AiDemoService.nullSafe(tags.get(0).getNegativeCount()));
        data.put("tagDispersion", factsService.isDispersion(tags, badCount));
        data.put("alertThreshold", alert == null ? null : alert.getThreshold());
        data.put("alertStatus", alert == null ? null : alert.getStatus());
        data.put("alertWindowStart", alert == null || alert.getWindowStart() == null ? null : alert.getWindowStart().toString());
        data.put("alertWindowEnd", alert == null || alert.getWindowEnd() == null ? null : alert.getWindowEnd().toString());
        data.put("quotes", factsService.quoteFacts(factsService.quotes(query)));
        return data;
    }

    // ------------------------------------------------------------------ 6.3 趋势

    public Map<String, Object> getTrend(Map<String, Object> args) {
        Map<String, Object> a = safe(args);
        LocalDate day = baseDay();
        boolean explicitWindow = a.get("startDate") != null || a.get("endDate") != null;
        LocalDate[] win;
        if (explicitWindow) {
            win = AiQueryParser.toolRange(a, day, datasetStart(), datasetEnd());
        } else {
            // 只给「今天」也要有逐点数据，否则趋势工具等于什么都没答；默认回看 7 天（含当天）。
            LocalDate end = AiQueryParser.parseDay(a.get("date"), day);
            LocalDate anchor = end == null ? day : end;
            LocalDate start = anchor.minusDays(6);
            LocalDate min = datasetStart();
            if (min != null && start.isBefore(min)) {
                start = min;
            }
            win = AiQueryParser.toolRange(
                    Map.of("startDate", start.toString(), "endDate", anchor.toString()),
                    day, datasetStart(), datasetEnd());
        }
        String category = AiQueryParser.requireCategory(a.get("category"), currentCategoryNames());
        Product product = a.get("sku") == null ? null
                : AiQueryParser.requireProduct(str(a.get("sku")), products());

        MetricQuery query = factsService.range(win[0], win[1]);
        query.setPeriod("day");
        query.setPeriods((int) (win[1].toEpochDay() - win[0].toEpochDay()) + 1);
        if (product != null) {
            query.setSku(product.getTitle());
        }
        if (category != null) {
            factsService.applyCategory(query, category);
        }
        List<ViewModels.TrendPoint> points = statisticsService.trend(query);

        MetricQuery todayQuery = factsService.range(win[1], win[1]);
        if (product != null) {
            todayQuery.setSku(product.getTitle());
        }
        if (category != null) {
            factsService.applyCategory(todayQuery, category);
        }
        ViewModels.Overview today = statisticsService.overview(todayQuery);

        // 前一日对比只在区间内才给，避免拿区间外的数字。
        LocalDate prevDay = win[1].minusDays(1);
        LocalDate min = datasetStart();
        Map<String, Object> previous = null;
        Map<String, Object> previousRange = null;
        if (min == null || !prevDay.isBefore(min)) {
            MetricQuery prevQuery = factsService.range(prevDay, prevDay);
            if (product != null) {
                prevQuery.setSku(product.getTitle());
            }
            if (category != null) {
                factsService.applyCategory(prevQuery, category);
            }
            previous = factsService.metricMap(statisticsService.overview(prevQuery));
            previousRange = Map.of("startDate", prevDay.toString(), "endDate", prevDay.toString());
        }

        List<Map<String, Object>> trend = new ArrayList<>();
        for (ViewModels.TrendPoint point : points) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("period", point.getPeriod());
            item.put("totalComments", point.getTotal());
            item.put("badRate", point.getBadRate());
            item.put("psi", point.getPsi());
            trend.add(item);
        }

        Map<String, Object> data = envelope("POST /api/ai/tools/get_trend", a);
        putRange(data, win);
        data.put("sku", product == null ? null : product.getTitle());
        data.put("category", category);
        data.put("trend", trend);
        data.put("today", factsService.metricMap(today));
        data.put("previous", previous);
        data.put("previousRange", previousRange);
        return data;
    }

    // ------------------------------------------------------------------ 6.4 差评原因

    public Map<String, Object> getNegativeReasons(Map<String, Object> args) {
        Map<String, Object> a = safe(args);
        LocalDate day = baseDay();
        LocalDate[] win = AiQueryParser.toolRange(a, day, datasetStart(), datasetEnd());
        String category = AiQueryParser.requireCategory(a.get("category"), currentCategoryNames());
        Product product = a.get("sku") == null ? null
                : AiQueryParser.requireProduct(str(a.get("sku")), products());
        String keyword = str(a.get("keyword"));
        if (keyword != null) {
            keyword = keyword.trim();
            if (keyword.isEmpty() || "null".equalsIgnoreCase(keyword)) {
                keyword = null;
            }
        }

        MetricQuery query = factsService.range(win[0], win[1]);
        query.setSentiment(-1);
        if (product != null) {
            query.setSku(product.getTitle());
        }
        if (category != null) {
            factsService.applyCategory(query, category);
        }
        if (keyword != null) {
            query.setKeyword(keyword);
        }
        PageResult<ViewModels.CommentView> page = commentService.page(query, keyword, 1, 20);
        List<ViewModels.FocusPoint> tags = factsService.negativeTags(query, 5);
        long matched = page == null ? 0L : page.getTotal();

        Map<String, Object> data = envelope("POST /api/ai/tools/get_negative_reasons", a);
        putRange(data, win);
        data.put("matchedTotal", matched);
        data.put("keyword", keyword);
        data.put("sku", product == null ? null : product.getTitle());
        data.put("category", category);
        data.put("negativeTags", factsService.focusFacts(tags));
        data.put("negativeTagCount", tags.size());
        data.put("topNegativeCount", tags.isEmpty() ? 0L : AiDemoService.nullSafe(tags.get(0).getNegativeCount()));
        data.put("tagDispersion", factsService.isDispersion(tags, matched));
        data.put("quotes", factsService.quoteFacts(factsService.quotes(query)));
        // 匹配为 0 也返回完整字段（计数为 0），让模型说「没有给出依据」，而不是 500。
        data.put("sampleOk", matched >= MIN_SAMPLE);
        return data;
    }

    // ------------------------------------------------------------------ 6.5 预警（只读）

    public Map<String, Object> getAlerts(Map<String, Object> args) {
        Map<String, Object> a = safe(args);
        LocalDate day = baseDay();
        LocalDate[] win = AiQueryParser.toolRange(a, day, datasetStart(), datasetEnd());
        Product product = a.get("sku") == null ? null
                : AiQueryParser.requireProduct(str(a.get("sku")), products());

        // 注意：这里只读 records（内部按窗口过滤），绝不调用 alertService.scan()，
        // 否则一次提问就会写预警记录。
        List<AiDemoModels.AlertBrief> alerts = factsService.alertsCovering(win[0], win[1]);
        if (product != null) {
            alerts = alerts.stream().filter(item -> product.getTitle().equals(item.getTargetName())).toList();
        }

        Map<String, Object> data = envelope("POST /api/ai/tools/get_alerts", a);
        putRange(data, win);
        data.put("sku", product == null ? null : product.getTitle());
        data.put("alertCount", alerts.size());
        data.put("alerts", factsService.alertFacts(alerts));
        return data;
    }

    // ------------------------------------------------------------------ 6.6 商品排名

    /**
     * 商品排名工具，用来回答「今天什么商品问题比较严重」「哪个最差」。
     *
     * <p>为什么不能直接用 {@code StatisticsService.skuRanking} 的顺序：它按 PSI
     * 从高到低排（越好越靠前），而「问题严重」要么看差评率降序、要么看 PSI 升序。
     * 所以这里先按窗口取各 SKU 指标，再按 metric 重排：
     * <ul>
     *   <li>{@code badRate}（默认）：差评率降序，并列时差评数降序；</li>
     *   <li>{@code psi}：PSI 升序（越小越差），并列时差评率降序；</li>
     *   <li>{@code badCount}：差评数降序，并列时差评率降序；</li>
     *   <li>{@code alertCount}：窗口内命中预警条数降序，并列时差评率降序。</li>
     * </ul>
     */
    public Map<String, Object> getSkuRanking(Map<String, Object> args) {
        Map<String, Object> a = safe(args);
        LocalDate day = baseDay();
        LocalDate[] win = AiQueryParser.toolRange(a, day, datasetStart(), datasetEnd());
        String metric = str(a.get("metric"));
        if (metric == null || metric.isBlank()) {
            metric = "badRate";
        }
        metric = metric.trim();
        if (!List.of("badRate", "psi", "badCount", "alertCount").contains(metric)) {
            throw new BusinessException("不支持的 metric「" + metric
                    + "」，只支持 badRate / psi / badCount / alertCount");
        }
        int limit = intArg(a.get("limit"), 3);
        if (limit < 1 || limit > 6) {
            throw new BusinessException("limit 必须在 1 到 6 之间");
        }
        String category = AiQueryParser.requireCategory(a.get("category"), currentCategoryNames());

        List<AiDemoModels.SkuStat> stats = new ArrayList<>(factsService.skuStats(win[0], win[1]));
        if (category != null) {
            Set<String> inCategory = skusOfCategory(category);
            stats.removeIf(stat -> !inCategory.contains(stat.getSku()));
        }
        List<AiDemoModels.AlertBrief> alerts = factsService.alertsCovering(win[0], win[1]);
        Map<String, Integer> alertCounts = new LinkedHashMap<>();
        for (AiDemoModels.AlertBrief alert : alerts) {
            if (alert.getTargetName() == null) {
                continue;
            }
            alertCounts.merge(alert.getTargetName(), 1, Integer::sum);
        }

        stats = sortForMetric(stats, alertCounts, metric);

        List<Map<String, Object>> items = new ArrayList<>();
        int rank = 1;
        for (AiDemoModels.SkuStat stat : stats) {
            if (rank > limit) {
                break;
            }
            long total = AiDemoService.nullSafe(stat.getTotal());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("rank", rank++);
            item.put("productId", stat.getProductId());
            item.put("sku", stat.getSku());
            item.put("totalComments", stat.getTotal());
            item.put("goodCount", stat.getGoodCount());
            item.put("midCount", stat.getMidCount());
            item.put("badCount", stat.getBadCount());
            item.put("badRate", stat.getBadRate());
            item.put("psi", stat.getPsi());
            item.put("alertCount", alertCounts.getOrDefault(stat.getSku(), 0));
            item.put("sampleOk", total >= MIN_SAMPLE);
            items.add(item);
        }

        Map<String, Object> data = envelope("POST /api/ai/tools/get_sku_ranking", a);
        putRange(data, win);
        data.put("metric", metric);
        data.put("limit", limit);
        data.put("category", category);
        data.put("items", items);
        if (!items.isEmpty()) {
            Object sampleOk = items.get(0).get("sampleOk");
            if (Boolean.FALSE.equals(sampleOk)) {
                data.put("notice", "第 1 名样本不足 " + MIN_SAMPLE + " 条，不宜作为唯一结论；请优先参考样本充足的商品");
            }
            data.put("topSku", items.get(0).get("sku"));
        }
        return data;
    }

    // ------------------------------------------------------------------ 6.7 运营建议规则库

    /**
     * 第 7 个只读工具：按规则库 + 当日负向标签统计给出分层建议。
     *
     * <p>为什么让它自己统计而不是先调 get_negative_reasons：agent 只有 3 次工具预算，
     * 「排名 + 单品 + 建议」或「单品 + 建议」就能答完，不必为拼 tags 多花一次。
     *
     * <p>返回的 actions 就是模型可用的 actionId 白名单，模型只能挑不能造。
     */
    public Map<String, Object> getActionPlaybook(Map<String, Object> args) {
        Map<String, Object> a = safe(args);
        LocalDate day = baseDay();
        LocalDate[] win = AiQueryParser.toolRange(a, day, datasetStart(), datasetEnd());
        String category = AiQueryParser.requireCategory(a.get("category"), currentCategoryNames());
        Product product = a.get("sku") == null ? null
                : AiQueryParser.requireProduct(str(a.get("sku")), products());
        // 只问品类时不要叠第 1 名商品：sku 与品类会互相过滤成 0 条。
        // 只有既没点名商品、也没问品类时，才按差评率取第 1 名（不对 6 个商品同时铺开）。
        String sku = product != null ? product.getTitle() : null;
        if (product == null && category == null) {
            sku = actionPlaybookService.topSku(win[0], win[1]);
        }

        ActionPlaybookService.PlaybookResult result =
                actionPlaybookService.select(win[0], win[1], sku, category);
        Map<String, Object> data = result.toData(a);
        data.put("sku", sku != null ? sku : result.sku());
        filterPlaybook(data, a);
        // 一条负向标签都没命中时也返回完整字段（计数为 0），让模型说「没有给出依据」，而不是 500。
        data.put("sampleOk", result.sampleOk());
        return data;
    }

    /** tags / categories 是可选过滤：只影响返回的动作与统计行，不影响触发与截断口径。 */
    @SuppressWarnings("unchecked")
    private void filterPlaybook(Map<String, Object> data, Map<String, Object> args) {
        Set<String> categories = stringSet(args.get("categories"));
        Set<String> tags = stringSet(args.get("tags"));
        if (categories.isEmpty() && tags.isEmpty()) {
            return;
        }
        List<Map<String, Object>> stats = (List<Map<String, Object>>) data.get("categoryStats");
        List<Map<String, Object>> actions = (List<Map<String, Object>>) data.get("actions");
        if (stats != null && !categories.isEmpty()) {
            stats.removeIf(item -> !categories.contains(String.valueOf(item.get("categoryId")))
                    && !categories.contains(String.valueOf(item.get("categoryName"))));
        }
        if (actions != null && !categories.isEmpty()) {
            actions.removeIf(item -> !categories.contains(String.valueOf(item.get("categoryId")))
                    && !categories.contains(String.valueOf(item.get("categoryName"))));
        }
        if (stats != null && !tags.isEmpty()) {
            for (Map<String, Object> item : stats) {
                Object rows = item.get("tags");
                if (rows instanceof List<?> list) {
                    ((List<Object>) list).removeIf(row -> row instanceof Map<?, ?> map
                            && !tags.contains(String.valueOf(map.get("tagName")))
                            && !tags.contains(String.valueOf(map.get("tagId"))));
                }
            }
            stats.removeIf(item -> item.get("tags") instanceof List<?> list && list.isEmpty());
        }
        if (actions != null && !tags.isEmpty() && stats != null) {
            Set<String> keep = new HashSet<>();
            for (Map<String, Object> item : stats) {
                keep.add(String.valueOf(item.get("categoryId")));
            }
            actions.removeIf(item -> !keep.contains(String.valueOf(item.get("categoryId"))));
        }
    }

    private Set<String> stringSet(Object value) {
        Set<String> out = new HashSet<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    out.add(String.valueOf(item).trim());
                }
            }
        } else if (value instanceof String text && !text.isBlank()) {
            out.add(text.trim());
        }
        return out;
    }

    /**
     * 排名顺序（与文档表格一一对应），单独抽出来便于单测钉死：
     * badRate 差评率降序、psi 升序（越小越差）、badCount 差评数降序、alertCount 预警条数降序，
     * 并列时除 psi 外都用差评率 / 差评数做第二键。
     */
    static List<AiDemoModels.SkuStat> sortForMetric(List<AiDemoModels.SkuStat> stats,
                                                    Map<String, Integer> alertCounts, String metric) {
        Comparator<AiDemoModels.SkuStat> byBadRate = Comparator.comparingDouble(
                (AiDemoModels.SkuStat s) -> s.getBadRate() == null ? 0d : s.getBadRate()).reversed();
        Comparator<AiDemoModels.SkuStat> byBadCount = Comparator.comparingLong(
                (AiDemoModels.SkuStat s) -> AiDemoService.nullSafe(s.getBadCount())).reversed();
        Comparator<AiDemoModels.SkuStat> byPsi = Comparator.comparingDouble(
                (AiDemoModels.SkuStat s) -> s.getPsi() == null ? 0d : s.getPsi());
        Comparator<AiDemoModels.SkuStat> byAlerts = Comparator.comparingInt(
                (AiDemoModels.SkuStat s) -> alertCounts.getOrDefault(s.getSku(), 0)).reversed();

        Comparator<AiDemoModels.SkuStat> order = switch (metric) {
            case "psi" -> byPsi.thenComparing(byBadRate);
            case "badCount" -> byBadCount.thenComparing(byBadRate);
            case "alertCount" -> byAlerts.thenComparing(byBadRate);
            default -> byBadRate.thenComparing(byBadCount);
        };
        List<AiDemoModels.SkuStat> sorted = new ArrayList<>(stats);
        sorted.sort(order);
        return sorted;
    }

    /** 工具与 AI 提示词使用同一份基础配置，切换行业后不沿用旧演示白名单。 */
    private List<String> currentCategoryNames() {
        return categoryRepository.findAll().stream().map(Category::getName)
                .filter(name -> name != null && !name.isBlank()).distinct().toList();
    }

    private Map<String, Object> safe(Map<String, Object> args) {
        return args == null ? Map.of() : args;
    }

    private Map<String, Object> envelope(String api, Map<String, Object> args) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("source", Map.of("api", api, "query", new LinkedHashMap<>(args)));
        return data;
    }

    private void putRange(Map<String, Object> data, LocalDate[] win) {
        data.put("windowStart", win[0].toString());
        data.put("windowEnd", win[1].toString());
    }

    private List<Product> products() {
        return productRepository.findAll();
    }

    private Set<String> skusOfCategory(String categoryName) {
        Set<String> out = new HashSet<>();
        Long categoryId = factsService.resolveCategory(categoryName);
        if (categoryId == null) {
            return out;
        }
        for (Product product : products()) {
            if (categoryId.equals(product.getCategoryId())) {
                out.add(product.getTitle());
            }
        }
        return out;
    }

    /** 工具校验日期也绑定当前问答范围，不能借用另一份数据的起止日期。 */
    private ViewModels.DatasetView currentDataset() {
        String key = AiDatasetScope.current();
        ViewModels.DatasetView view = key == null ? null : datasetService.currentForDataset(key);
        return view == null ? datasetService.current() : view;
    }

    private LocalDate baseDay() {
        ViewModels.DatasetView dataset = currentDataset();
        if (dataset == null) {
            return LocalDate.now();
        }
        if (dataset.getDefaultScanDate() != null) {
            return dataset.getDefaultScanDate();
        }
        if (dataset.getDefaultEndDate() != null) {
            return dataset.getDefaultEndDate();
        }
        return dataset.getEndDate() == null ? LocalDate.now() : dataset.getEndDate();
    }

    private LocalDate datasetStart() {
        ViewModels.DatasetView dataset = currentDataset();
        return dataset == null ? null : dataset.getStartDate();
    }

    private LocalDate datasetEnd() {
        ViewModels.DatasetView dataset = currentDataset();
        return dataset == null ? null : dataset.getEndDate();
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static int intArg(Object value, int fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            throw new BusinessException("limit 必须是整数");
        }
    }
}
