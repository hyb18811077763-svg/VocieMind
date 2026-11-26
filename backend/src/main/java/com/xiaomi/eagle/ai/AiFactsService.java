package com.xiaomi.eagle.ai;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.common.PageResult;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.Category;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.repository.CategoryRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.service.AlertService;
import com.xiaomi.eagle.service.CommentService;
import com.xiaomi.eagle.service.StatisticsService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * AI 链路的共享取数助手：工具、校验、规则兜底都从这里拿同一份口径。
 *
 * <p>为什么要独立一层：Agent 的工具链不能反向依赖 {@link AiDemoService}，
 * 否则会出现 {@code AiDemoService → Facade → Agent → Toolkit → AiToolService → AiDemoService}
 * 的循环依赖。这里只做只读取数与 facts 序列化，不写库、不打模型、不触发预警扫描。
 *
 * <p>数字口径必须与原规则链路一致：样本门槛、优先商品、差评标签排序、原话选取、
 * 预警覆盖判断都保持原实现，不在 Agent 链路另算一套。
 */
@Service
@RequiredArgsConstructor
public class AiFactsService {

    /** 与原 AI 链路一致：原话最多 3 条。 */
    public static final int MAX_QUOTES = 3;

    private final StatisticsService statisticsService;
    private final CommentService commentService;
    private final AlertService alertService;
    private final ProductRepository productRepository;
    private final CategoryRepository categoryRepository;

    public void applyCategory(MetricQuery query, String categoryName) {
        if (!StringUtils.hasText(categoryName)) {
            return;
        }
        Long categoryId = resolveCategory(categoryName);
        if (categoryId != null) {
            query.setCategoryId(categoryId);
        }
    }

    public Long resolveCategory(String name) {
        if (!StringUtils.hasText(name)) {
            return null;
        }
        return categoryRepository.findAll().stream()
                .filter(c -> name.equals(c.getName()))
                .filter(c -> c.getLevel() == null || c.getLevel() == 1)
                .map(Category::getId)
                .findFirst()
                .orElseThrow(() -> new BusinessException("未找到品类「" + name + "」，本次不使用全量数据替代"));
    }

    public MetricQuery range(LocalDate start, LocalDate end) {
        MetricQuery q = new MetricQuery();
        q.setDatasetKey(AiDatasetScope.current());
        q.setStartDate(start);
        q.setEndDate(end);
        return q;
    }

    public MetricQuery skuScope(LocalDate start, LocalDate end, String sku) {
        MetricQuery q = range(start, end);
        q.setSku(sku);
        return q;
    }

    /** 各 SKU 在同一窗口的指标；productId 从商品表解析，不猜。 */
    public List<AiDemoModels.SkuStat> skuStats(LocalDate start, LocalDate end) {
        List<ViewModels.RankItem> ranking = statisticsService.skuRanking(range(start, end), 50);
        Map<String, Long> ids = productRepository.findAll().stream()
                .filter(p -> p.getSku() != null)
                .collect(Collectors.toMap(Product::getSku, Product::getId, (a, b) -> a));
        return ranking.stream()
                .map(r -> AiDemoModels.SkuStat.builder()
                        .productId(ids.get(r.getName()))
                        .sku(r.getName())
                        .total(r.getTotal())
                        .goodCount(r.getGoodCount())
                        .midCount(r.getMidCount())
                        .badCount(r.getBadCount())
                        .psi(r.getPsi())
                        .badRate(r.getBadRate())
                        .priority(false)
                        .build())
                .toList();
    }

    /** 负向标签（只保留 negativeCount > 0），按负向条数降序。 */
    public List<ViewModels.FocusPoint> negativeTags(MetricQuery query, int limit) {
        return statisticsService.focusPoints(query, Math.max(limit, 200)).stream()
                .peek(AiFactsService::normalizeTagLabel)
                .filter(f -> nullSafe(f.getNegativeCount()) > 0)
                .sorted(Comparator.comparing((ViewModels.FocusPoint f) -> nullSafe(f.getNegativeCount())).reversed()
                        .thenComparing(f -> nullSafe(f.getTotal()), Comparator.reverseOrder()))
                .limit(limit)
                .toList();
    }

    /** 四级极性节点只叫“负向”，问答展示应读其上一级评价对象，保留原 ID 和完整路径。 */
    public static void normalizeTagLabel(ViewModels.FocusPoint tag) {
        if (tag == null || tag.getTagPath() == null || tag.getTagName() == null) return;
        if (!List.of("正向", "负向", "中性").contains(tag.getTagName())) return;
        String[] parts = tag.getTagPath().split("/");
        if (parts.length >= 2) tag.setTagName(parts[parts.length - 2].trim());
    }

    /** 差评点是否分散：负向标签多、且最大单标签条数相对样本很小。 */
    public boolean isDispersion(List<ViewModels.FocusPoint> tags, long badCount) {
        if (tags.isEmpty()) {
            return false;
        }
        long top = tags.stream().mapToLong(f -> nullSafe(f.getNegativeCount())).max().orElse(0);
        long threshold = Math.max(3, badCount / 5);
        return tags.size() >= 4 && top <= threshold;
    }

    /** 优先差评，不足时用范围内其他评论补足；总条数不超过 {@link #MAX_QUOTES}。 */
    public List<AiDemoModels.Quote> quotes(MetricQuery base) {
        MetricQuery bad = copy(base);
        bad.setSentiment(-1);
        List<ViewModels.CommentView> records = new ArrayList<>(
                commentService.page(bad, null, 1, 10).getRecords());
        if (records.isEmpty()) {
            records.addAll(commentService.page(copy(base), null, 1, 10).getRecords());
        }
        return pickQuotes(records);
    }

    private List<AiDemoModels.Quote> pickQuotes(List<ViewModels.CommentView> records) {
        List<ViewModels.CommentView> ordered = new ArrayList<>(records);
        ordered.sort(Comparator.comparing((ViewModels.CommentView c) ->
                c.getSentiment() != null && c.getSentiment() < 0 ? 0 : 1));
        List<AiDemoModels.Quote> list = new ArrayList<>();
        for (ViewModels.CommentView c : ordered) {
            if (list.size() >= MAX_QUOTES) {
                break;
            }
            list.add(AiDemoModels.Quote.builder()
                    .id(c.getId())
                    .productTitle(c.getProductTitle() != null ? c.getProductTitle() : c.getSku())
                    .sentimentLabel(c.getSentimentLabel())
                    .content(c.getContent())
                    .commentDate(c.getPublishTime() == null ? null : c.getPublishTime().toLocalDate().toString())
                    .tagName(pickTag(c.getTags()))
                    .build());
        }
        return list;
    }

    private String pickTag(List<String> tags) {
        if (tags == null) {
            return null;
        }
        for (String tag : tags) {
            if (StringUtils.hasText(tag)) {
                return tag;
            }
        }
        return null;
    }

    public List<AiDemoModels.AlertBrief> alertsCovering(LocalDate start, LocalDate end) {
        PageResult<ViewModels.AlertRecordView> page = alertService.records(null, 1, 100);
        return page.getRecords().stream()
                .filter(r -> r.getWindowStart() != null && r.getWindowEnd() != null)
                .filter(r -> !r.getWindowEnd().isBefore(start) && !r.getWindowStart().isAfter(end))
                .map(r -> AiDemoModels.AlertBrief.builder()
                        .id(r.getId())
                        .targetName(r.getTargetName())
                        .metricName(r.getMetricName())
                        .metricValue(r.getMetricValue())
                        .threshold(r.getThreshold())
                        .status(r.getStatus())
                        .windowStart(r.getWindowStart())
                        .windowEnd(r.getWindowEnd())
                        .message(r.getMessage())
                        .build())
                .toList();
    }

    public MetricQuery copy(MetricQuery base) {
        MetricQuery q = new MetricQuery();
        q.setDatasetKey(AiDatasetScope.current());
        q.setDatasetKey(base.getDatasetKey());
        q.setPlatform(base.getPlatform());
        q.setCategoryId(base.getCategoryId());
        q.setBrandId(base.getBrandId());
        q.setProductId(base.getProductId());
        q.setSku(base.getSku());
        q.setChannelId(base.getChannelId());
        q.setStartDate(base.getStartDate());
        q.setEndDate(base.getEndDate());
        q.setTagId(base.getTagId());
        q.setKeyword(base.getKeyword());
        return q;
    }

    public Map<String, Object> metricMap(ViewModels.Overview o) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (o == null) {
            return m;
        }
        m.put("totalComments", o.getTotalComments());
        m.put("goodCount", o.getGoodCount());
        m.put("midCount", o.getMidCount());
        m.put("badCount", o.getBadCount());
        m.put("psi", o.getPsi());
        m.put("goodRate", o.getGoodRate());
        m.put("badRate", o.getBadRate());
        return m;
    }

    public List<Map<String, Object>> focusFacts(List<ViewModels.FocusPoint> focus) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (ViewModels.FocusPoint f : focus) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tagName", f.getTagName());
            m.put("tagPath", f.getTagPath());
            m.put("total", f.getTotal());
            m.put("negativeCount", f.getNegativeCount());
            m.put("negativeRatio", f.getNegativeRatio());
            list.add(m);
        }
        return list;
    }

    public List<Map<String, Object>> quoteFacts(List<AiDemoModels.Quote> quotes) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (AiDemoModels.Quote q : quotes) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", q.getId());
            m.put("productTitle", q.getProductTitle());
            m.put("sentimentLabel", q.getSentimentLabel());
            m.put("content", q.getContent());
            list.add(m);
        }
        return list;
    }

    public List<Map<String, Object>> alertFacts(List<AiDemoModels.AlertBrief> alerts) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (AiDemoModels.AlertBrief a : alerts) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.getId());
            m.put("targetName", a.getTargetName());
            m.put("metricName", a.getMetricName());
            m.put("metricValue", a.getMetricValue());
            m.put("threshold", a.getThreshold());
            m.put("status", a.getStatus());
            m.put("windowStart", a.getWindowStart() == null ? null : a.getWindowStart().toString());
            m.put("windowEnd", a.getWindowEnd() == null ? null : a.getWindowEnd().toString());
            m.put("message", a.getMessage());
            list.add(m);
        }
        return list;
    }

    public Map<String, Object> queryMap(LocalDate start, LocalDate end, Object... extra) {
        Map<String, Object> q = new LinkedHashMap<>();
        if (start != null) {
            q.put("startDate", start.toString());
        }
        if (end != null) {
            q.put("endDate", end.toString());
        }
        for (int i = 0; i + 1 < extra.length; i += 2) {
            q.put(String.valueOf(extra[i]), extra[i + 1]);
        }
        return q;
    }

    public AiDemoModels.Source source(String api, Map<String, Object> query) {
        return AiDemoModels.Source.builder().api(api).query(query).build();
    }

    public Long productIdOf(String sku) {
        if (!StringUtils.hasText(sku)) {
            return null;
        }
        return productRepository.findAll().stream()
                .filter(p -> sku.equals(p.getSku()))
                .map(Product::getId)
                .findFirst()
                .orElse(null);
    }

    public static long nullSafe(Long v) {
        return v == null ? 0L : v;
    }
}
