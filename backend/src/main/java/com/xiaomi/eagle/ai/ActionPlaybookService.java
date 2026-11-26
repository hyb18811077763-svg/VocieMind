package com.xiaomi.eagle.ai;

import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.service.StatisticsService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 运营建议选择器：规则库 + 当日负向标签统计 → 触发的动作清单。
 *
 * <p>为什么必须由 Java 选、模型只挑：阈值（占比 20% / 条数 3 / 差评率 40% / 安全类 1 条）
 * 是业务口径，模型既不该心算也不该自创动作。规则回退链路和第 7 个工具都调用本类，
 * 这样「agent 开 / 关」给出的是同一组 actionId，不会变成两套建议。
 *
 * <p>取数一律复用 {@link AiDemoService} 的包内方法（negativeTags / isDispersion /
 * skuStats / alertsCovering），禁止在这里另写一份口径不同的统计。
 */
@Service
@Slf4j
public class ActionPlaybookService {

    /** 固定声明：回答第四段与跟进卡都要展示，且不允许模型改写。 */
    public static final String ADVICE_DISCLAIMER = "AI 建议，仅供参考，不替代人工决策。";

    private static final List<String> LAYER_ORDER = List.of("immediate", "short_term", "watch");
    private static final List<String> PRIORITY_ORDER = List.of("P0", "P1", "P2");

    private final ActionPlaybookLoader loader;
    private final StatisticsService statisticsService;
    private final AiDemoService aiDemoService;

    /**
     * AiDemoService 也依赖本类（规则链路要用选择器），构造注入会成环；
     * 这里用 {@code @Lazy} 拿到代理，调用发生在请求期，此时两边都已完成初始化。
     */
    public ActionPlaybookService(ActionPlaybookLoader loader, StatisticsService statisticsService,
                                @Lazy AiDemoService aiDemoService) {
        this.loader = loader;
        this.statisticsService = statisticsService;
        this.aiDemoService = aiDemoService;
    }

    // ------------------------------------------------------------------ 返回结构

    public record TagCount(String tagId, String tagName, long count, double share) {
    }

    public record CategoryStat(String categoryId, String categoryName, long count, double share,
                               boolean safety, boolean triggered, List<String> triggerReasons,
                               List<TagCount> tags) {
    }

    public record Omitted(String actionId, String reason) {
    }

    public record PlaybookResult(boolean available, String error,
                                 String windowStart, String windowEnd, String sku, String category,
                                 Long totalComments, Long goodCount, Long midCount, Long badCount,
                                 Double badRate, Double psi, boolean sampleOk, boolean tagDispersion,
                                 boolean alertOpen, String alertRule,
                                 Map<String, Object> thresholds, String disclaimer, String selectionRule,
                                 List<CategoryStat> categoryStats,
                                 List<AiDemoModels.AnswerAction> actions,
                                 List<Omitted> omitted) {

        public boolean hasActions() {
            return actions != null && !actions.isEmpty();
        }

        /** 跟进卡与回答第四段共用同一批动作，避免两处文案对不上。 */
        public List<AiDemoModels.ActionFollowup> followups() {
            List<AiDemoModels.ActionFollowup> list = new ArrayList<>();
            if (actions == null) {
                return list;
            }
            for (AiDemoModels.AnswerAction action : actions) {
                list.add(AiDemoModels.ActionFollowup.builder()
                        .actionId(action.getActionId())
                        .layer(action.getLayer())
                        .layerLabel(action.getLayerLabel())
                        .title(action.getTitle())
                        .owner(action.getOwner())
                        .priority(action.getPriority())
                        .watchMetric(action.getWatchMetric())
                        .expectedEffect(action.getExpectedEffect())
                        .triggerReason(action.getTriggerReason())
                        .build());
            }
            return list;
        }

        /** 工具接口出参：字段齐全，模型写 20 / 3 / 40 时才能通过数字白名单。 */
        public Map<String, Object> toData(Map<String, Object> query) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("source", Map.of("api", "POST /api/ai/tools/get_action_playbook",
                    "query", new LinkedHashMap<>(query == null ? Map.of() : query)));
            data.put("windowStart", windowStart);
            data.put("windowEnd", windowEnd);
            data.put("sku", sku);
            data.put("category", category);
            data.put("totalComments", totalComments);
            data.put("goodCount", goodCount);
            data.put("midCount", midCount);
            data.put("badCount", badCount);
            data.put("badRate", badRate);
            data.put("psi", psi);
            data.put("sampleOk", sampleOk);
            data.put("tagDispersion", tagDispersion);
            data.put("alertOpen", alertOpen);
            data.put("alertRule", alertRule);
            data.put("disclaimer", disclaimer);
            data.put("thresholds", thresholds);
            data.put("selectionRule", selectionRule);
            List<Map<String, Object>> stats = new ArrayList<>();
            for (CategoryStat stat : categoryStats) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("categoryId", stat.categoryId());
                item.put("categoryName", stat.categoryName());
                item.put("count", stat.count());
                item.put("shareOfNegatives", round2(stat.share()));
                item.put("safety", stat.safety());
                item.put("triggered", stat.triggered());
                item.put("triggerReasons", stat.triggerReasons());
                List<Map<String, Object>> tagItems = new ArrayList<>();
                for (TagCount tag : stat.tags()) {
                    Map<String, Object> tagItem = new LinkedHashMap<>();
                    tagItem.put("tagId", tag.tagId());
                    tagItem.put("tagName", tag.tagName());
                    tagItem.put("count", tag.count());
                    tagItem.put("shareOfNegatives", round2(tag.share()));
                    tagItems.add(tagItem);
                }
                item.put("tags", tagItems);
                stats.add(item);
            }
            data.put("categoryStats", stats);
            List<Map<String, Object>> actionItems = new ArrayList<>();
            for (AiDemoModels.AnswerAction action : actions) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("actionId", action.getActionId());
                item.put("layer", action.getLayer());
                item.put("layerLabel", action.getLayerLabel());
                item.put("owner", action.getOwner());
                item.put("priority", action.getPriority());
                item.put("title", action.getTitle());
                item.put("text", action.getText());
                item.put("categoryId", action.getCategoryId());
                item.put("categoryName", action.getCategoryName());
                item.put("triggerReason", action.getTriggerReason());
                item.put("watchMetric", action.getWatchMetric());
                item.put("expectedEffect", action.getExpectedEffect());
                item.put("riskNote", action.getRiskNote());
                actionItems.add(item);
            }
            data.put("actions", actionItems);
            List<Map<String, Object>> omitItems = new ArrayList<>();
            for (Omitted item : omitted) {
                omitItems.add(Map.of("actionId", item.actionId(), "reason", item.reason()));
            }
            data.put("omitted", omitItems);
            if (error != null) {
                data.put("error", error);
            }
            return data;
        }
    }

    // ------------------------------------------------------------------ 选择

    /**
     * 按规则库 + 当日统计选出建议动作。
     *
     * @param skuName 官方商品名；全盘提问传 null（调用方先按差评率取第 1 名）
     * @param categoryName 品类名；只问品类时用它合计
     */
    public PlaybookResult select(LocalDate start, LocalDate end, String skuName, String categoryName) {
        ActionPlaybook book = loader.get();
        if (book == null) {
            return new PlaybookResult(false, StringUtils.hasText(loader.error()) ? loader.error() : "规则库不可用",
                    start.toString(), end.toString(), skuName, categoryName,
                    null, null, null, null, null, null, false, false, false, null,
                    Map.of(), "", selectionRule(book), List.of(), List.of(),
                    List.of(new Omitted("", "规则库不可用，暂无法给出规则化建议")));
        }

        MetricQuery query = skuName == null
                ? aiDemoService.range(start, end) : aiDemoService.skuScope(start, end, skuName);
        if (StringUtils.hasText(categoryName)) {
            aiDemoService.applyCategory(query, categoryName);
        }
        ViewModels.Overview overview = statisticsService.overview(query);
        long total = overview == null ? 0L : nz(overview.getTotalComments());
        long good = overview == null ? 0L : nz(overview.getGoodCount());
        long mid = overview == null ? 0L : nz(overview.getMidCount());
        long bad = overview == null ? 0L : nz(overview.getBadCount());
        Double badRate = overview == null ? null : overview.getBadRate();
        Double psi = overview == null ? null : overview.getPsi();
        ActionPlaybook.Thresholds t = book.getThresholds();
        boolean sampleOk = total >= t.getSkuMinSample();

        // 预警：有未解决记录则用记录；否则「差评率已达预警线 + 样本足够」也算达标，且只写口径不编单号。
        AiDemoModels.AlertBrief alert = skuName == null ? null
                : aiDemoService.alertsCovering(start, end).stream()
                .filter(a -> skuName.equals(a.getTargetName()))
                .findFirst().orElse(null);
        boolean reachedLine = badRate != null && badRate >= t.getSkuBadRatePct() && sampleOk;
        boolean alertOpen = alert != null || reachedLine;
        String alertRule = alert != null && StringUtils.hasText(alert.getMessage()) ? alert.getMessage()
                : (skuName == null ? "全盘" : skuName) + " 完整日差评率达到 "
                + fmt(t.getSkuBadRatePct()) + "% 且样本不少于 " + t.getSkuMinSample();

        List<ViewModels.FocusPoint> tagPoints = aiDemoService.negativeTags(query, 200);
        boolean dispersion = aiDemoService.isDispersion(tagPoints, bad);

        // 标签 → 大类：只认四级负向。未映射的新标签打 warn 后跳过，绝不猜归类。
        Map<String, List<TagCount>> grouped = new LinkedHashMap<>();
        for (ViewModels.FocusPoint point : tagPoints) {
            ActionPlaybook.TagMapping mapping = loader.mappingOf(point.getTagName());
            if (mapping == null) {
                log.warn("ai.playbook unmapped tag={}", point.getTagName());
                continue;
            }
            if (!mapping.isActionable() || !StringUtils.hasText(mapping.getCategoryId())) {
                continue;
            }
            long count = nz(point.getNegativeCount());
            if (count <= 0) {
                continue;
            }
            double share = bad == 0 ? 0 : count * 100d / bad;
            grouped.computeIfAbsent(mapping.getCategoryId(), k -> new ArrayList<>())
                    .add(new TagCount(loader.idOf(point.getTagName()), point.getTagName(), count, share));
        }

        boolean injected = bad > 0 && sampleOk && (reachedLine || alert != null);
        List<CategoryStat> stats = new ArrayList<>();
        Map<String, ActionPlaybook.Category> categoriesById = new LinkedHashMap<>();
        for (ActionPlaybook.Category category : book.getCategories()) {
            if ("sku-level".equals(category.getId())) {
                continue;
            }
            categoriesById.put(category.getId(), category);
            List<TagCount> tags = grouped.getOrDefault(category.getId(), List.of());
            long count = tags.stream().mapToLong(TagCount::count).sum();
            double share = bad == 0 ? 0 : count * 100d / bad;
            List<String> reasons = new ArrayList<>();
            boolean triggered = false;
            if (count > 0 && category.isSafety() && count >= t.getSafetyMinCount()) {
                triggered = true;
                reasons.add("安全类：" + topTagName(tags) + " " + count + " 条，触发即 P0");
            }
            if (count > 0 && (share >= t.getCategorySharePct() || count >= t.getCategoryMinCount())) {
                triggered = true;
                reasons.add(share >= t.getCategorySharePct()
                        ? String.format(Locale.ROOT, "占比 %.2f%% ≥ %s%%", share, fmt(t.getCategorySharePct()))
                        : "条数 " + count + " ≥ " + t.getCategoryMinCount());
            }
            boolean valid = count > 0;
            boolean injectedHere = valid && !triggered && injected;
            if (injectedHere) {
                reasons.add("差评率 " + fmt(badRate) + "% 已达预警线 " + fmt(t.getSkuBadRatePct())
                        + "%，按权重补入「" + category.getName() + "」（当日 " + count + " 条"
                        + tagSummary(tags) + "）");
            }
            stats.add(new CategoryStat(category.getId(), category.getName(), count, share,
                    category.isSafety(), triggered || injectedHere, reasons, tags));
        }

        // 候选动作：安全类只展开 P0（避免 2 周详情页动作挤掉到货缺陷的短期名额）。
        List<Candidate> candidates = new ArrayList<>();
        int order = 0;
        for (CategoryStat stat : stats) {
            if (!stat.triggered()) {
                continue;
            }
            ActionPlaybook.Category category = categoriesById.get(stat.categoryId());
            if (category == null) {
                continue;
            }
            String reason = stat.triggerReasons().isEmpty() ? "" : stat.triggerReasons().get(0);
            for (ActionPlaybook.Action action : category.getActions()) {
                order++;
                String priority = action.getPriority() == null ? "P1"
                        : action.getPriority().toUpperCase(Locale.ROOT);
                // 安全类只在「立即处理」层给 P0：2 周详情页提示、观察项不该挤占
                // 到货缺陷的短期名额，也不该顶掉商品级观察动作。
                if (category.isSafety() && !"immediate".equals(action.getLayer())) {
                    continue;
                }
                candidates.add(new Candidate(action, category.getId(), category.getName(),
                        category.getWeight(), stat.share(), stat.count(), order, reason));
            }
        }
        ActionPlaybook.Category skuLevel = loader.category("sku-level");
        if (skuLevel != null && (injected || reachedLine) && bad > 0) {
            String reason = "差评率 " + fmt(badRate) + "%、PSI " + fmt(psi)
                    + (dispersion ? "，且差评点分散，盯总体指标" : "，盯总体指标")
                    + " " + t.getWatchDaysShort() + " 天，目标差评率回落到 "
                    + fmt(t.getTargetBadRatePct()) + "% 以下";
            for (ActionPlaybook.Action action : skuLevel.getActions()) {
                order++;
                candidates.add(new Candidate(action, skuLevel.getId(), skuLevel.getName(),
                        skuLevel.getWeight(), 0, bad, order, reason));
            }
        }

        candidates.sort(Comparator
                .comparingInt((Candidate c) -> layerIndex(c.action.getLayer()))
                .thenComparingInt(c -> priorityIndex(c.action.getPriority()))
                .thenComparing(Comparator.comparingInt(Candidate::weight).reversed())
                .thenComparing(Comparator.comparingDouble(Candidate::share).reversed())
                .thenComparing(Comparator.comparingLong(Candidate::count).reversed())
                .thenComparingInt(Candidate::order));

        Map<String, Integer> perLayer = new LinkedHashMap<>();
        List<AiDemoModels.AnswerAction> selected = new ArrayList<>();
        List<Omitted> omitted = new ArrayList<>();
        for (Candidate candidate : candidates) {
            String layer = candidate.action.getLayer();
            if (selected.size() >= book.getLimits().getMaxTotal()
                    || perLayer.getOrDefault(layer, 0) >= book.getLimits().getMaxPerLayer()) {
                if (omitted.size() < 3) {
                    omitted.add(new Omitted(candidate.action.getActionId(),
                            layerLabel(book, layer) + "名额已满（每层最多 "
                                    + book.getLimits().getMaxPerLayer() + " 条）"));
                }
                continue;
            }
            perLayer.merge(layer, 1, Integer::sum);
            selected.add(toAction(book, candidate));
        }

        return new PlaybookResult(true, null, start.toString(), end.toString(), skuName, categoryName,
                total, good, mid, bad, badRate, psi, sampleOk, dispersion, alertOpen, alertRule,
                thresholds(book), book.getDisclaimer(), selectionRule(book), stats, selected, omitted);
    }

    /** 未点名商品时先取差评率第 1 名（样本充足优先），再对它有针对性算建议。 */
    public String topSku(LocalDate start, LocalDate end) {
        List<AiDemoModels.SkuStat> stats = new ArrayList<>(aiDemoService.skuStats(start, end));
        Map<String, Integer> alerts = new LinkedHashMap<>();
        for (AiDemoModels.AlertBrief brief : aiDemoService.alertsCovering(start, end)) {
            if (brief.getTargetName() != null) {
                alerts.merge(brief.getTargetName(), 1, Integer::sum);
            }
        }
        List<AiDemoModels.SkuStat> ranked = AiToolService.sortForMetric(stats, alerts, "badRate");
        return ranked.isEmpty() ? null : ranked.get(0).getSku();
    }

    // ------------------------------------------------------------------ 内部

    private record Candidate(ActionPlaybook.Action action, String categoryId, String categoryName,
                             int weight, double share, long count, int order, String triggerReason) {
    }

    private AiDemoModels.AnswerAction toAction(ActionPlaybook book, Candidate candidate) {
        ActionPlaybook.Action action = candidate.action();
        return AiDemoModels.AnswerAction.builder()
                .actionId(action.getActionId())
                .layer(action.getLayer())
                .layerLabel(layerLabel(book, action.getLayer()))
                .categoryId(candidate.categoryId())
                .categoryName(candidate.categoryName())
                .title(action.getTitle())
                .owner(action.getOwner())
                .priority(action.getPriority() == null ? "P1"
                        : action.getPriority().toUpperCase(Locale.ROOT))
                .text(action.getText())
                .triggerReason(candidate.triggerReason())
                .watchMetric(action.getWatchMetric())
                .expectedEffect(action.getExpectedEffect())
                .riskNote(action.getRiskNote())
                .build();
    }

    private String layerLabel(ActionPlaybook book, String layer) {
        if (book == null || book.getLayers() == null) {
            return "建议";
        }
        ActionPlaybook.Layer info = book.getLayers().get(layer);
        return info == null || !StringUtils.hasText(info.getLabel()) ? layer : info.getLabel();
    }

    private static int layerIndex(String layer) {
        int index = LAYER_ORDER.indexOf(layer);
        return index < 0 ? LAYER_ORDER.size() : index;
    }

    private static int priorityIndex(String priority) {
        int index = PRIORITY_ORDER.indexOf(priority == null ? "" : priority.toUpperCase(Locale.ROOT));
        return index < 0 ? PRIORITY_ORDER.size() : index;
    }

    private static String topTagName(List<TagCount> tags) {
        return tags.stream().max(Comparator.comparingLong(TagCount::count))
                .map(TagCount::tagName).orElse("");
    }

    /** 触发依据里只写当日真实出现的标签名，避免把「遮瑕」写进精华的建议。 */
    private static String tagSummary(List<TagCount> tags) {
        if (tags.isEmpty()) {
            return "";
        }
        return "，" + topTagName(tags);
    }

    private static Map<String, Object> thresholds(ActionPlaybook book) {
        Map<String, Object> map = new LinkedHashMap<>();
        ActionPlaybook.Thresholds t = book.getThresholds();
        map.put("safetyMinCount", t.getSafetyMinCount());
        map.put("categorySharePct", t.getCategorySharePct());
        map.put("categoryMinCount", t.getCategoryMinCount());
        map.put("skuBadRatePct", t.getSkuBadRatePct());
        map.put("skuMinSample", t.getSkuMinSample());
        map.put("targetBadRatePct", t.getTargetBadRatePct());
        return map;
    }

    private static String selectionRule(ActionPlaybook book) {
        if (book == null || book.getLimits() == null) {
            return "每层最多 2 条，合计最多 5 条；安全类优先；占比并列时按大类权重";
        }
        return "每层最多 " + book.getLimits().getMaxPerLayer() + " 条，合计最多 "
                + book.getLimits().getMaxTotal() + " 条；安全类优先；占比并列时按大类权重";
    }

    static long nz(Long value) {
        return value == null ? 0L : value;
    }

    static Double round2(Double value) {
        return value == null ? null : Math.round(value * 100d) / 100d;
    }

    /** 数字写法与其它工具保持一致：整数不带小数点，小数保留 2 位。 */
    static String fmt(Double value) {
        if (value == null) {
            return "无";
        }
        return Math.abs(value - Math.rint(value)) < 1e-9
                ? String.valueOf(value.longValue()) : String.format(Locale.ROOT, "%.2f", value);
    }
}
