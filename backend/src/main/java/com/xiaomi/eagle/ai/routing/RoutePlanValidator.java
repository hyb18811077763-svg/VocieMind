package com.xiaomi.eagle.ai.routing;

import com.xiaomi.eagle.ai.routing.RouteModels.Coverage;
import com.xiaomi.eagle.ai.routing.RouteModels.Decision;
import com.xiaomi.eagle.ai.routing.RouteModels.MissingField;
import com.xiaomi.eagle.ai.routing.RouteModels.PendingRoute;
import com.xiaomi.eagle.ai.routing.RouteModels.ProductRef;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteDraft;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteInput;
import com.xiaomi.eagle.ai.routing.RouteModels.RoutePlan;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteSource;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteTask;
import com.xiaomi.eagle.ai.routing.RouteModels.Scope;
import com.xiaomi.eagle.ai.routing.RouteModels.ScopeKind;
import com.xiaomi.eagle.ai.routing.RouteModels.TaskType;
import com.xiaomi.eagle.ai.routing.RouteModels.TimeKind;
import com.xiaomi.eagle.ai.routing.RouteModels.TimeSpec;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * 把模型候选 RouteDraft 校验成可执行 RoutePlan：实体、日期、范围与任务兼容性全在这里定。
 *
 * <p>设计原则：
 * <ol>
 *   <li>用户原话里的明确信号（商品、ISO 日期、相对日期）优先于模型输出，模型不得替换；</li>
 *   <li>任何不确定都转成 NEEDS_CLARIFICATION（带 Java 生成的追问），不猜；</li>
 *   <li>首版不支持的语义（双商品/跨窗口比较、业务执行）直接 UNSUPPORTED，不静默只答一半；</li>
 *   <li>日期必须完整落在数据集区间内，不暗中截断。</li>
 * </ol>
 *
 * <p>追问文案统一由 Java 生成：模型给的 clarificationQuestion 只当候选，不原样展示，
 * 避免模型借追问向用户输出任意内容。
 */
@Component
@RequiredArgsConstructor
public class RoutePlanValidator {

    private final RouterPromptProvider promptProvider;

    /** 校验后的计划最多三个任务，与解析器上限一致。 */
    public static final int MAX_TASKS = 3;

    public RoutePlan validate(RouteDraft draft, RouteInput input) {
        if (draft == null) {
            return clarify(Decision.NEEDS_CLARIFICATION, List.of(MissingField.TASK),
                    "ROUTE_INVALID", "我没能整理出要查什么，能说得具体一点吗？例如「精华A最近7天差评原因」。",
                    RouteSource.RULE_FALLBACK, Scope.unresolved(), List.of());
        }
        String text = input.text() == null ? "" : input.text();

        // 1. 越界动作：只要没有否定词，就明确告知没有执行权限。
        if (RouteTextSignals.businessAction(text) && !RouteTextSignals.negated(text)) {
            return unsupported("BUSINESS_ACTION_UNSUPPORTED",
                    "我只做分析和建议，没有下架、退款、发消息这类执行权限。可以问「精华A差评原因和处置建议」。");
        }
        // 2. 比较语义与双商品：首版不做，明确拒绝并给出可行替代。
        if (RouteTextSignals.comparison(text)) {
            return unsupported("COMPARISON_UNSUPPORTED",
                    "首版一次只分析一个对象（一个商品、一个品类或全盘），暂不支持两个商品或两个时间窗对比。可以指定其中一个，我逐个回答。");
        }
        List<ProductRef> textProducts = RouteTextSignals.matchedProducts(text, input.products());
        if (textProducts.size() > 1) {
            return unsupported("COMPARISON_UNSUPPORTED",
                    "这句话里提到多个商品，首版不支持多商品对比。请先选一个商品，我再逐个回答。");
        }
        if (RouteTextSignals.ambiguousRelativeDate(text)) {
            return clarify(Decision.NEEDS_CLARIFICATION, List.of(MissingField.DATE), "DATE_AMBIGUOUS",
                    "一句话里出现了多个时间说法，想让我按哪一个？" + availableRange(input), RouteSource.MODEL,
                    Scope.unresolved(), List.of());
        }

        // 3. 任务：同范围重复任务去重（保留首次出现顺序），为空时不执行任何工具。
        List<TaskType> tasks = new ArrayList<>(new java.util.LinkedHashSet<>(draft.tasks()));
        if (tasks.isEmpty()) {
            if (draft.decision() == Decision.UNSUPPORTED) {
                return unsupported("CAPABILITY_UNSUPPORTED",
                        "这个问题超出了我能做的范围：我只做总览、单品状态、趋势、差评原因、预警、排行和行动建议。");
            }
            return clarify(Decision.NEEDS_CLARIFICATION, List.of(MissingField.TASK), "TASK_MISSING",
                    "你想看哪方面？可以是整体总览、某个商品的差评原因、趋势、预警，或行动建议。",
                    RouteSource.MODEL, Scope.unresolved(), List.of());
        }

        // 4. 范围：文本明确商品优先；模型只能引用目录，不能新建实体。
        ScopeResolution scopeResolution = resolveScope(draft, input, textProducts);
        if (scopeResolution.plan != null) {
            return scopeResolution.plan;
        }
        Scope scope = scopeResolution.scope;

        // 5. 任务与范围兼容性。
        if (tasks.contains(TaskType.RANKING) && scope.scopeKind() == ScopeKind.SKU) {
            return unsupported("RANKING_REQUIRES_BROADER_SCOPE",
                    "商品排行需要全盘或品类范围，不能只排一个商品。可以问「今天哪个商品差评最严重」。");
        }
        if (tasks.contains(TaskType.SKU_STATUS) && scope.scopeKind() != ScopeKind.SKU) {
            return clarify(Decision.NEEDS_CLARIFICATION, List.of(MissingField.SKU), "SKU_REQUIRED",
                    "单品状态需要指定一个商品，你想看哪个商品的？" + catalogHint(input), RouteSource.MODEL,
                    scope, List.of());
        }

        // 6. 日期：文本第一优先，其次本轮请求基准日，再次模型相对日期，最后数据集默认日。
        DateResolution dates = resolveDates(draft.time(), input, text);
        if (dates.plan != null) {
            return dates.plan;
        }

        List<RouteTask> routeTasks = new ArrayList<>();
        for (int i = 0; i < tasks.size(); i++) {
            routeTasks.add(new RouteTask("t" + (i + 1), tasks.get(i)));
        }
        Scope finalScope = new Scope(scope.scopeKind(), scope.productId(), scope.canonicalSku(),
                scope.categoryId(), scope.canonicalCategory(), dates.start, dates.end, dates.basis);
        return new RoutePlan(promptProvider.version(), Decision.READY, routeTasks, finalScope, List.of(),
                null, null, RouteSource.MODEL, tasks.size());
    }

    /** 商品/品类/全盘解析结果：要么带一个失败计划，要么带已解析范围。 */
    private record ScopeResolution(Scope scope, RoutePlan plan) {
    }

    private ScopeResolution resolveScope(RouteDraft draft, RouteInput input, List<ProductRef> textProducts) {
        String text = input.text() == null ? "" : input.text();
        boolean textNamesCategory = false;
        String category = null;
        if (textProducts.isEmpty()) {
            String matched = RouteTextSignals.matchedCategory(text, input.categories());
            if ("__MULTI__".equals(matched)) {
                return new ScopeResolution(null, unsupported("COMPARISON_UNSUPPORTED",
                        "一句话里提到多个品类，首版不支持跨品类对比。请先选一个品类。"));
            }
            category = matched;
            textNamesCategory = category != null;
        }

        // 文本明确点名一个商品：以文本为准，模型说别的范围也不能换掉。
        if (textProducts.size() == 1) {
            ProductRef product = textProducts.get(0);
            return new ScopeResolution(new Scope(ScopeKind.SKU, product.productId(), product.skuName(),
                    null, null, null, null, null), null);
        }
        // 文本只点品类：品类优先，模型不能非法降级成某个商品。
        if (textNamesCategory) {
            return new ScopeResolution(new Scope(ScopeKind.CATEGORY, null, null, null, category,
                    null, null, null), null);
        }

        ScopeKind kind = draft.scopeKind();
        if (kind == ScopeKind.SKU) {
            ProductRef product = resolveSku(draft.skuRef(), input.products());
            if (product == null) {
                // 模型说了一个目录里没有的商品：不猜、不取最长命中，直接让用户确认。
                return new ScopeResolution(null, clarify(Decision.NEEDS_CLARIFICATION,
                        List.of(MissingField.SKU), "UNKNOWN_SKU",
                        "我没找到「" + safe(draft.skuRef()) + "」这个商品。"
                                + catalogHint(input), RouteSource.MODEL, Scope.unresolved(), List.of()));
            }
            return new ScopeResolution(new Scope(ScopeKind.SKU, product.productId(), product.skuName(),
                    null, null, null, null, null), null);
        }
        if (kind == ScopeKind.CATEGORY) {
            String resolved = resolveCategory(draft.categoryRef(), input.categories());
            if (resolved == null) {
                return new ScopeResolution(null, clarify(Decision.NEEDS_CLARIFICATION,
                        List.of(MissingField.SCOPE), "UNKNOWN_CATEGORY",
                        "我没找到「" + safe(draft.categoryRef()) + "」这个品类。" + categoryHint(input),
                        RouteSource.MODEL, Scope.unresolved(), List.of()));
            }
            return new ScopeResolution(new Scope(ScopeKind.CATEGORY, null, null, null, resolved,
                    null, null, null), null);
        }
        if (kind == ScopeKind.ALL) {
            return new ScopeResolution(new Scope(ScopeKind.ALL, null, null, null, null, null, null, null), null);
        }
        // 模型没判定范围：允许用会话里已明确的待补充范围，否则追问。
        PendingRoute pending = input.pending();
        if (pending != null && pending.plan() != null
                && pending.plan().scope().scopeKind() == ScopeKind.SKU) {
            Scope inherited = pending.plan().scope();
            return new ScopeResolution(new Scope(inherited.scopeKind(), inherited.productId(),
                    inherited.canonicalSku(), inherited.categoryId(), inherited.canonicalCategory(),
                    null, null, null), null);
        }
        return new ScopeResolution(null, clarify(Decision.NEEDS_CLARIFICATION,
                List.of(MissingField.SCOPE), "SCOPE_UNRESOLVED",
                "范围没说清：你想看整个大盘、某个品类，还是某个具体商品？" + catalogHint(input),
                RouteSource.MODEL, Scope.unresolved(), List.of()));
    }

    /** 日期解析结果：失败时带计划，成功时带区间与依据。 */
    private record DateResolution(LocalDate start, LocalDate end, String basis, RoutePlan plan) {
    }

    private DateResolution resolveDates(TimeSpec time, RouteInput input, String text) {
        List<LocalDate> isoDates = RouteTextSignals.isoDates(text);
        if (isoDates.size() > 2) {
            return new DateResolution(null, null, null, clarify(Decision.NEEDS_CLARIFICATION,
                    List.of(MissingField.DATE), "DATE_AMBIGUOUS",
                    "这句话里有好几个日期，首版一次只分析一个连续区间。你想查哪一天或哪一段？"
                            + availableRange(input), RouteSource.MODEL, Scope.unresolved(), List.of()));
        }
        LocalDate start;
        LocalDate end;
        String basis;
        LocalDate basisDate = input.basisDate() == null ? LocalDate.now() : input.basisDate();
        if (isoDates.size() == 2) {
            start = isoDates.get(0);
            end = isoDates.get(1);
            basis = "EXPLICIT";
        } else if (isoDates.size() == 1) {
            // 单日：区间两端相等，绝不"只取首日"当成选择。
            start = isoDates.get(0);
            end = start;
            basis = "EXPLICIT";
        } else {
            String hint = RouteTextSignals.relativeDateHint(text);
            if (hint == null) {
                TimeKind kind = time == null ? TimeKind.DEFAULT : time.kind();
                switch (kind == null ? TimeKind.DEFAULT : kind) {
                    case TODAY -> {
                        // "今天"按上海系统当前日算，不拿数据集最后一天伪装今天。
                        start = shanghaiToday();
                        end = start;
                        basis = "EXPLICIT";
                    }
                    case YESTERDAY -> {
                        start = shanghaiToday().minusDays(1);
                        end = start;
                        basis = "EXPLICIT";
                    }
                    case LAST_7_DAYS -> {
                        start = basisDate.minusDays(6);
                        end = basisDate;
                        basis = "REQUEST";
                    }
                    case THIS_WEEK -> {
                        start = basisDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                        end = basisDate;
                        basis = "REQUEST";
                    }
                    case EXPLICIT -> {
                        try {
                            start = LocalDate.parse(Objects.requireNonNull(time.startDate()));
                            end = LocalDate.parse(Objects.requireNonNull(time.endDate()));
                        } catch (RuntimeException e) {
                            return new DateResolution(null, null, null, clarify(Decision.NEEDS_CLARIFICATION,
                                    List.of(MissingField.DATE), "DATE_INVALID",
                                    "这个日期我没看懂，能换成 2026-11-13 这种格式，或者说「最近7天」吗？"
                                            + availableRange(input), RouteSource.MODEL, Scope.unresolved(), List.of()));
                        }
                        basis = "EXPLICIT";
                    }
                    default -> {
                        // DEFAULT：优先沿用会话里已确认的时间窗，其次数据集默认日；都明确展示。
                        PendingRoute pending = input.pending();
                        if (pending != null && pending.plan() != null
                                && pending.plan().scope().startDate() != null
                                && pending.plan().scope().endDate() != null) {
                            start = pending.plan().scope().startDate();
                            end = pending.plan().scope().endDate();
                            basis = "INHERITED";
                        } else {
                            start = input.datasetDefaultDate() != null ? input.datasetDefaultDate() : basisDate;
                            end = start;
                            basis = "DATASET_DEFAULT";
                        }
                    }
                }
            } else {
                switch (hint) {
                    case "TODAY" -> {
                        start = shanghaiToday();
                        end = start;
                    }
                    case "YESTERDAY" -> {
                        // 与上面 YESTERDAY 分支一致：以上海系统当前日为基准，而不是请求里的业务基准日。
                        start = shanghaiToday().minusDays(1);
                        end = start;
                    }
                    case "LAST_7_DAYS" -> {
                        start = basisDate.minusDays(6);
                        end = basisDate;
                    }
                    case "THIS_WEEK" -> {
                        start = basisDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                        end = basisDate;
                    }
                    default -> {
                        start = basisDate;
                        end = basisDate;
                    }
                }
                basis = "EXPLICIT";
            }
        }
        if (start.isAfter(end)) {
            LocalDate swap = start;
            start = end;
            end = swap;
            // 用户把顺序说反了不算错，按时间先后纠正；真正的歧义（三个日期）已在上面追问。
        }
        if (input.datasetStart() != null && input.datasetEnd() != null
                && (start.isBefore(input.datasetStart()) || end.isAfter(input.datasetEnd()))) {
            return new DateResolution(null, null, null, clarify(Decision.NEEDS_CLARIFICATION,
                    List.of(MissingField.DATE), "DATE_OUT_OF_DATASET",
                    "这个时间范围不在数据覆盖内。" + availableRange(input) + "你想查哪一天？",
                    RouteSource.MODEL, Scope.unresolved(), List.of()));
        }
        return new DateResolution(start, end, basis, null);
    }

    /** 上海当前业务日：TODAY/YESTERDAY 的唯一来源，客户端与模型都不能改。 */
    static java.time.LocalDate shanghaiToday() {
        return java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
    }

    public RoutePlan unsupported(String reasonCode, String message) {
        return new RoutePlan(promptProvider.version(), Decision.UNSUPPORTED, List.of(),
                Scope.unresolved(), List.of(), reasonCode, message, RouteSource.MODEL, 0);
    }

    private RoutePlan clarify(Decision decision, List<MissingField> missing, String reasonCode, String message,
                              RouteSource source, Scope scope, List<RouteTask> tasks) {
        return new RoutePlan(promptProvider.version(), decision, tasks, scope, missing, reasonCode, message,
                source, tasks.size());
    }

    /** 可用数据区间提示；不含内部表名或统计口径。 */
    public static String availableRange(RouteInput input) {
        if (input.datasetStart() == null || input.datasetEnd() == null) {
            return "";
        }
        return "数据覆盖 " + input.datasetStart() + " 至 " + input.datasetEnd() + "。";
    }

    private static String catalogHint(RouteInput input) {
        List<String> names = input.products().stream().map(ProductRef::skuName)
                .filter(n -> n != null && !n.isBlank()).distinct().toList();
        if (names.isEmpty()) {
            return "";
        }
        return "可选商品：" + String.join("、", names.stream().limit(8).toList()) + "。";
    }

    private static String categoryHint(RouteInput input) {
        if (input.categories() == null || input.categories().isEmpty()) {
            return "";
        }
        return "可选品类：" + String.join("、", input.categories()) + "。";
    }

    /** 商品名解析：规范名、别名、去掉"演示/护肤"前缀的简称都算命中。 */
    static ProductRef resolveSku(String ref, List<ProductRef> products) {
        if (ref == null || ref.isBlank() || products == null) {
            return null;
        }
        String needle = normalize(ref);
        for (ProductRef product : products) {
            Set<String> names = new LinkedHashSet<>();
            if (product.skuName() != null) {
                names.add(product.skuName());
            }
            names.addAll(product.aliases());
            for (String name : names) {
                String candidate = normalize(name);
                String shortName = candidate.replace("演示", "").replace("护肤", "");
                String shortNeedle = needle.replace("演示", "").replace("护肤", "");
                if (!candidate.isEmpty() && (candidate.equals(needle) || candidate.contains(needle)
                        || (!shortNeedle.isEmpty() && shortName.equals(shortNeedle)))) {
                    return product;
                }
            }
        }
        return null;
    }

    /** 品类解析：只接受目录里给出的名称；"精华"可映射到"护肤精华"。 */
    static String resolveCategory(String ref, List<String> categories) {
        if (ref == null || ref.isBlank() || categories == null) {
            return null;
        }
        String needle = normalize(ref).replace("护肤", "");
        for (String category : categories) {
            String candidate = normalize(category).replace("护肤", "");
            if (candidate.equals(needle) || candidate.contains(needle) || needle.contains(candidate)) {
                return category;
            }
        }
        return null;
    }

    private static String normalize(String raw) {
        return raw == null ? "" : raw.replace(" ", "").replace("\"", "").trim();
    }

    private static String safe(String raw) {
        return raw == null ? "" : raw.trim();
    }

    /** 覆盖结论构建：只在这里拼 route.coverage，避免各处口径不同。 */
    public static Coverage overall(List<RouteModels.TaskCoverage> tasks) {
        long done = tasks.stream().filter(t -> t.state() == RouteModels.TaskState.COMPLETED).count();
        if (tasks.isEmpty() || done == 0) {
            return Coverage.NONE;
        }
        return done == tasks.size() ? Coverage.COMPLETE : Coverage.PARTIAL;
    }

    /** 规范化任务列表的上限校验：路由服务合并待澄清任务时也用它。 */
    public static List<TaskType> dedupeTasks(List<TaskType> tasks) {
        Set<TaskType> unique = new LinkedHashSet<>();
        for (TaskType task : tasks) {
            if (task != null) {
                unique.add(task);
            }
            if (unique.size() >= MAX_TASKS) {
                break;
            }
        }
        return List.copyOf(unique);
    }
}
