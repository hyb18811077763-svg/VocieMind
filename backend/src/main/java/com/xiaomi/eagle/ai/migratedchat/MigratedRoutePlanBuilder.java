package com.xiaomi.eagle.ai.migratedchat;

import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.AiQueryParser;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Intent;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.MetricContract;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.MetricPolicy;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.QueryScope;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RouteDraft;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RoutePlan;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Template;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ToolBudget;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.repository.CategoryRepository;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 计划构建：把路由草案变成「不可再被模型改动」的执行计划。
 *
 * <p>来源包 {@code RoutePlanBuilder} 的等价实现，关键约束：
 * <ul>
 *   <li>日期一律在 Java 侧算成绝对日期，并夹在数据集区间内；模型给的越界日期不使用。</li>
 *   <li>商品必须解析到 MVP 商品表；解析不到就是缺失槽位，不猜。</li>
 *   <li>预算取「配置上限」与「本次请求已设预算」的较小值，不放大请求上下文。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class MigratedRoutePlanBuilder {

    private static final String VERSION = "migrated-plan-v1";

    private final MigratedChatProperties properties;
    private final AiProperties aiProperties;
    private final MigratedChatPrompts prompts;
    private final ProductRepository productRepository;
    private final CategoryRepository categoryRepository;
    private final BeautyDemoDatasetService datasetService;

    /** 计划或追问二选一：clarification 非空表示本轮不执行。 */
    public record Outcome(RoutePlan plan, String clarification) {

        public static Outcome ask(String question) {
            return new Outcome(null, question);
        }
    }

    public Outcome build(RouteDraft draft, MigratedChatModels.PendingDraft pending, String question,
                         String sessionId, String requestId, AiRunContext ctx) {
        return build(draft, pending, question, sessionId, requestId, ctx, null, null, null);
    }

    /**
     * @param businessDate 本轮业务日期（页面/演示/请求传入），决定「最近 N 个完整自然日」的锚点
     * @param pageSku      页面筛选带来的商品；只在问题没有点名商品/品类时作为兜底口径
     */
    public Outcome build(RouteDraft draft, MigratedChatModels.PendingDraft pending, String question,
                         String sessionId, String requestId, AiRunContext ctx,
                         LocalDate businessDate, String pageSku, String pageDatasetKey) {
        RouteDraft merged = merge(draft, pending);
        if (merged.template() == null || merged.template() == Template.UNKNOWN) {
            return Outcome.ask(null);
        }
        LocalDate[] range = datasetService.commentDateRange();
        LocalDate max = range == null || range[1] == null ? LocalDate.now() : range[1];
        LocalDate min = range == null || range[0] == null ? max.minusDays(180) : range[0];
        int days = daysOf(merged, properties.getDefaultWindowDays());

        Map<String, Object> slots = merged.slots() == null ? Map.of() : merged.slots();
        String productName = stringOf(slots.get("product"));
        String categoryName = stringOf(slots.get("category"));
        Product product = productName == null ? null : resolveProduct(productName);
        if (product == null && productName == null && categoryName == null
                && StringUtils.hasText(pageSku) && !wholeScope(question)) {
            // 页面筛选是合法口径，但只在问题没说商品/品类时兜底，不覆盖用户原话。
            product = resolveProduct(pageSku);
        }
        Long categoryId = resolveCategory(categoryName);
        if (product != null && product.getCategoryId() != null && categoryId == null) {
            // 商品自带品类时用它兜底：问「精华A」时口径自动收窄到护肤精华，不让模型自由填品类。
            var category = categoryRepository.findById(product.getCategoryId()).orElse(null);
            if (category != null) {
                categoryName = category.getName();
                categoryId = category.getId();
            }
        }

        // 需要点名商品却没点名：对比/归因类问题不点名就给全量结论，容易被当成「某个商品变差了」。
        // 所以这类问题先追问一句；用户明确说「整体/全量/大盘」或给了品类时照常执行。
        boolean needProduct = product == null && requiresProduct(merged.template())
                && categoryId == null && !wholeScope(question);
        if (needProduct) {
            int round = pending == null ? 0 : pending.round();
            if (round < properties.getMaxClarificationRounds()) {
                return Outcome.ask(clarificationFor(productName, categoryName));
            }
        }

        // 对比窗以用户原话为准：模型漏填 compare 时，「比前 7 天 / 环比 / 相比」这类问法仍要留两段窗口，
        // 否则条件任务会因为「没有对比期」直接判 UNKNOWN，用户看到的永远是「无法判断」。
        boolean compare = Boolean.TRUE.equals(slots.get("compare"))
                || merged.template() == Template.COMPARISON || compares(question);
        // 业务锚点：页面/演示业务日期优先；没有时按请求日期（上海），再对齐到数据截止日。
        LocalDate anchor = businessDate == null ? MigratedChatWindows.today() : businessDate;
        // 用户点名了某一天就查那一天：业务锚点只用于「最近 N 个完整自然日」，
        // 不能把「11-13 差评」悄悄换成「11-12」（那会让演示里看到的窗口和用户说的日期不一致）。
        LocalDate explicitDay = explicitDayIn(question, anchor, min, max);
        if (explicitDay != null) {
            anchor = explicitDay.plusDays(1);
            days = 1;
        }
        MigratedChatWindows.Window window = MigratedChatWindows.resolve(anchor, days, min, max, compare);
        LocalDate start = window.start();
        LocalDate end = window.endInclusive();
        LocalDate compareStart = window.compareStart();
        LocalDate compareEnd = window.compareEndInclusive();
        List<String> coverageNotes = new ArrayList<>(window.limitations());
        if (businessDate == null) {
            // 没给业务日期时按数据截止日兜底，不必提示「业务日期晚于数据」。
            coverageNotes.removeIf(n -> n.startsWith("业务日期晚于数据截止日"));
        }

        QueryScope scope = new QueryScope(
                product == null ? (StringUtils.hasText(productName) ? productName : null) : displayName(product),
                product == null ? null : product.getSku(),
                product == null ? null : product.getId(),
                categoryName, categoryId,
                stringOf(slots.get("keyword")),
                sentimentOf(slots.get("sentiment")),
                start, end,
                compare ? compareStart : null,
                compare ? compareEnd : null,
                granularityOf(slots.get("granularity")),
                com.xiaomi.eagle.search.es.DatasetScope.resolve(pageDatasetKey,
                        com.xiaomi.eagle.search.es.DatasetScope.configured()));

        int maxToolCalls = Math.max(1, Math.min(properties.getMaxToolCalls(), ctx.maxToolCalls()));
        ToolBudget budget = new ToolBudget(
                Math.max(2, Math.min(properties.getMaxRounds(), maxToolCalls + 2)),
                maxToolCalls,
                properties.getToolTimeoutMs(),
                Math.min(properties.getAnalysisTimeoutMs(), ctx.remainingMillis()));

        Map<String, Object> conditions = new LinkedHashMap<>();
        conditions.put("compareRequested", compare);
        conditions.put("windowDays", days);
        conditions.put("compareWindowAvailable", !compare || !window.compareStart().isBefore(min));
        conditions.put("anchorDate", anchor.toString());
        conditions.put("windowStart", start.toString());
        conditions.put("windowEnd", end.toString());
        if (compare) {
            conditions.put("compareStart", compareStart.toString());
            conditions.put("compareEnd", compareEnd.toString());
        }
        conditions.put("coverageLimitations", coverageNotes);
        // 「如果恶化再查原因」在计划里记条件依赖；「给我看趋势和原因」是无条件双交付。
        boolean conditional = Boolean.TRUE.equals(slots.get("conditional"))
                || "CONDITIONAL".equalsIgnoreCase(stringOf(slots.get("reason_mode")));
        conditions.put("reasonMode", merged.template() == Template.TREND_THEN_REASONS && conditional
                ? "CONDITIONAL" : "ALWAYS");
        conditions.put("dataMin", min.toString());
        conditions.put("datasetKey", scope.datasetKey());
        conditions.put("dataMax", max.toString());

        return new Outcome(new RoutePlan(
                UUID.randomUUID().toString(),
                sessionId,
                requestId,
                merged.template(),
                scope,
                contracts(),
                policies(),
                prompts.allowedTools(merged.template()),
                requiredOutputs(merged.template(), conditional),
                budget,
                conditions,
                VERSION), null);
    }

    /**
     * 合并待补参草案：
     * <ul>
     *   <li>补参轮：以草案槽位为底，用本轮新槽位覆盖，并清掉已补的缺失项。</li>
     *   <li>新问题：完全不继承槽位，避免「上一轮问精华A，这一轮问全盘」被悄悄缩窄。</li>
     * </ul>
     */
    public RouteDraft merge(RouteDraft draft, MigratedChatModels.PendingDraft pending) {
        if (draft == null) {
            return RouteDraft.unknown("");
        }
        if (pending == null || pending.draft() == null || draft.intent() != Intent.CLARIFICATION_ANSWER) {
            return draft;
        }
        Map<String, Object> slots = new LinkedHashMap<>(pending.draft().slots());
        if (draft.slots() != null) {
            draft.slots().forEach((k, v) -> {
                if (v != null && StringUtils.hasText(String.valueOf(v))) {
                    slots.put(k, v);
                }
            });
        }
        List<String> missing = new ArrayList<>();
        for (String slot : pending.draft().missingSlots()) {
            Object value = slots.get(slot);
            if (value == null || !StringUtils.hasText(String.valueOf(value))) {
                missing.add(slot);
            }
        }
        Template template = draft.template() == null || draft.template() == Template.UNKNOWN
                ? pending.draft().template() : draft.template();
        return new RouteDraft(Intent.CLARIFICATION_ANSWER, template, slots, missing,
                missing.isEmpty() ? null : draft.clarificationQuestion(), draft.confidence());
    }

    /** 计划构建后的自然语言口径，写进提示词，模型据此传工具参数。 */
    public String describe(QueryScope scope) {
        StringBuilder sb = new StringBuilder();
        sb.append("商品=").append(scope.productName() == null ? "全部商品" : scope.productName());
        sb.append("；品类=").append(scope.categoryName() == null ? "全部品类" : scope.categoryName());
        if (scope.keyword() != null) {
            sb.append("；关键词=").append(scope.keyword());
        }
        if (scope.sentiment() != null) {
            sb.append("；情感=").append(scope.sentiment() > 0 ? "好评" : scope.sentiment() < 0 ? "差评" : "中评");
        }
        sb.append("；本期=").append(scope.start()).append("~").append(scope.end());
        if (scope.compareStart() != null) {
            sb.append("；对比期=").append(scope.compareStart()).append("~").append(scope.compareEnd());
        }
        return sb.toString();
    }

    public List<MetricContract> contracts() {
        return List.of(
                new MetricContract("total_comments", "评论总量", "条", "区间内评论条数"),
                new MetricContract("bad_count", "差评数", "条", "情感=负向的评论条数"),
                new MetricContract("bad_rate", "差评率", "%", "差评数 / 评论总量 * 100"),
                new MetricContract("good_rate", "好评率", "%", "好评数 / 评论总量 * 100"),
                new MetricContract("psi", "净推荐值 PSI", "", "(好评数 - 差评数) / 评论总量 * 100"));
    }

    public List<MetricPolicy> policies() {
        return List.of(
                new MetricPolicy("bad_rate", "EXPLAIN_REASONS", 3.0d),
                new MetricPolicy("bad_count", "SHOW_SAMPLES", 5.0d));
    }

    /** 问法里出现对比语义：条件任务与两期比较都靠它决定要不要留第二段窗口。 */
    private boolean compares(String question) {
        String text = question == null ? "" : question;
        if (text.isEmpty()) {
            return false;
        }
        return text.contains("比前") || text.contains("对比") || text.contains("环比")
                || text.contains("相比") || text.contains("较前") || text.contains("高于前")
                || text.contains("低于前") || text.contains("前 7 天") || text.contains("前7天")
                || text.contains("上一个周期") || text.contains("上一周期");
    }

    /**
     * 条件任务的必交付项是「两期对比 + 原因」，不是「趋势图 + 原因」：
     * 用户问的是「比前 7 天是否恶化」，对比指标就是趋势结论，硬要一张逐日折线反而是形式主义。
     */
    private Set<String> requiredOutputs(Template template, boolean conditional) {
        if (template == Template.TREND_THEN_REASONS && conditional) {
            return allOf("comparison", "tags");
        }
        return prompts.requiredOutputs(template);
    }

    private Set<String> allOf(String... names) {
        return java.util.Collections.unmodifiableSet(new java.util.LinkedHashSet<>(java.util.List.of(names)));
    }

    private boolean requiresProduct(Template template) {
        return template == Template.COMMENT_LIST || template == Template.TAG_BREAKDOWN
                || template == Template.TREND_THEN_REASONS || template == Template.COMPARISON;
    }

    /** 用户明确要看大盘时不再追问，否则每句「整体」都要多一轮。 */
    /**
     * 从问题里取用户明确点名的日期：支持 2026-11-13 / 11-13 / 11月13日。
     * 只接受落在数据集覆盖区间内的日期，越界时返回 null 交给锚点兜底。
     */
    public static LocalDate explicitDayIn(String question, LocalDate anchor, LocalDate min, LocalDate max) {
        if (!StringUtils.hasText(question)) {
            return null;
        }
        java.util.List<LocalDate> found = new java.util.ArrayList<>();
        java.util.regex.Matcher full = java.util.regex.Pattern
                .compile("(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})").matcher(question);
        while (full.find()) {
            try {
                found.add(LocalDate.of(Integer.parseInt(full.group(1)), Integer.parseInt(full.group(2)),
                        Integer.parseInt(full.group(3))));
            } catch (RuntimeException ignored) {
                // 非法日期跳过
            }
        }
        if (found.isEmpty()) {
            java.util.regex.Matcher shortDay = java.util.regex.Pattern
                    .compile("(?:^|[^\\d])(\\d{1,2})[-/月](\\d{1,2})日?(?!\\d)").matcher(question);
            while (shortDay.find()) {
                try {
                    found.add(LocalDate.of(anchor.getYear(), Integer.parseInt(shortDay.group(1)),
                            Integer.parseInt(shortDay.group(2))));
                } catch (RuntimeException ignored) {
                    // 非法日期跳过
                }
            }
        }
        LocalDate best = null;
        for (LocalDate day : found) {
            if (day.isBefore(min) || day.isAfter(max)) {
                continue;
            }
            if (best == null || day.isAfter(best)) {
                best = day;
            }
        }
        return best;
    }

    private boolean wholeScope(String question) {
        if (!StringUtils.hasText(question)) {
            return false;
        }
        return question.contains("整体") || question.contains("全部") || question.contains("全量")
                || question.contains("所有") || question.contains("大盘") || question.contains("总体")
                || question.contains("各品类") || question.contains("每个品类");
    }

    private String clarificationFor(String productName, String categoryName) {
        if (StringUtils.hasText(productName)) {
            return "没在数据里找到商品「" + productName + "」。请换成数据里已有的商品名，或告诉我要看的品类（护肤精华 / 粉底液 / 口红）。";
        }
        return "要看哪个商品或品类？可以点名商品（例如 精华A），也可以只说品类（护肤精华 / 粉底液 / 口红）。";
    }

    private Product resolveProduct(String name) {
        try {
            return AiQueryParser.requireProduct(name, productRepository.findAll());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String displayName(Product product) {
        if (product.getTitle() != null) {
            return product.getTitle().replace("演示", "");
        }
        return product.getSku();
    }

    private Long resolveCategory(String name) {
        if (!StringUtils.hasText(name)) {
            return null;
        }
        return categoryRepository.findAll().stream()
                .filter(c -> name.equals(c.getName()))
                .filter(c -> c.getLevel() == null || c.getLevel() == 1)
                .map(c -> c.getId())
                .findFirst()
                .orElse(null);
    }

    private int daysOf(RouteDraft draft, int fallback) {
        Object raw = draft.slots() == null ? null : draft.slots().get("days");
        if (raw instanceof Number n && n.intValue() > 0) {
            return Math.min(180, n.intValue());
        }
        if (raw != null) {
            try {
                int parsed = Integer.parseInt(String.valueOf(raw).trim());
                if (parsed > 0) {
                    return Math.min(180, parsed);
                }
            } catch (NumberFormatException ignored) {
                // 非数字槽位按默认窗口
            }
        }
        return fallback;
    }

    private String granularityOf(Object raw) {
        String value = stringOf(raw);
        if (value == null) {
            return "day";
        }
        return switch (value.toLowerCase()) {
            case "week", "周" -> "week";
            case "month", "月" -> "month";
            default -> "day";
        };
    }

    private Integer sentimentOf(Object raw) {
        String value = stringOf(raw);
        if (value == null) {
            return null;
        }
        return switch (value.toLowerCase()) {
            case "negative", "bad", "差评", "负向" -> -1;
            case "positive", "good", "好评", "正向" -> 1;
            case "neutral", "中评" -> 0;
            default -> null;
        };
    }

    private String stringOf(Object raw) {
        if (raw == null) {
            return null;
        }
        String value = String.valueOf(raw).trim();
        return value.isEmpty() || "null".equalsIgnoreCase(value) ? null : value;
    }

    private LocalDate clamp(LocalDate date, LocalDate min, LocalDate max) {
        if (date == null) {
            return max;
        }
        if (date.isAfter(max)) {
            return max;
        }
        return date.isBefore(min) ? min : date;
    }

    Set<String> requiredOutputs(Template template) {
        return prompts.requiredOutputs(template);
    }
}
