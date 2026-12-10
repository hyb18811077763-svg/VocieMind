package com.xiaomi.eagle.ai.v2;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.query.QueryContext;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * G2 门：从 L6 取可信商品范围与权限，产出不可变 {@link AiV2Models.PinnedRoute}。
 *
 * <p>只做四件事：
 * <ol>
 *   <li>数据集授权 —— 越权直接 403，不进入队列；</li>
 *   <li>商品解析 —— 显式 sku 优先，其次从问题里识别 sku/spu/系列/别名；
 *       找不到/歧义时返回真实候选并以「待补参」结束本轮，绝不猜一个商品；</li>
 *   <li>时间窗 —— 显式日期优先，其次问题里的「本周/上周/最近 N 天」，都没有才用默认窗；</li>
 *   <li>冻结 QueryContext —— 指标口径、策略版本、预算、搜索视图一次定死，后面任何层都不能再改。</li>
 * </ol>
 *
 * <p>真的解不出商品（问题是「最近整体怎么样」）时才返回 context=null 的固定范围；
 * 这种回答必须在 G4 里标成 {@code metric-contract:UNVERIFIED} 并降级，
 * 不允许把旧引擎的数字当可信值交付。
 */
public class RouteScopeGate {

    private final AiProductScopePort products;
    private final Supplier<LocalDate> today;
    private final long maxRangeDays;

    public RouteScopeGate(AiProductScopePort products) {
        this(products, () -> LocalDate.now(Clock.system(QueryContext.ZONE)), 92);
    }

    public RouteScopeGate(AiProductScopePort products, Supplier<LocalDate> today, long maxRangeDays) {
        this.products = products;
        this.today = today == null ? () -> LocalDate.now(QueryContext.ZONE) : today;
        this.maxRangeDays = maxRangeDays <= 0 ? 92 : maxRangeDays;
    }

    /** 增量授权升级或从 G2 冻结范围签发不可变执行计划 RoutePlan v1。 */
    public com.xiaomi.eagle.ai.v2.harness.RoutePlan approvePlan(
            AiV2Models.PinnedRoute pinned,
            com.xiaomi.eagle.ai.v2.harness.ExecutionBudget budget,
            boolean onDemandReportIntent) {
        if (pinned == null || !pinned.pinnedContext()) {
            throw new IllegalStateException("未冻结有效 QueryContext，拒绝签发 RoutePlan");
        }
        return com.xiaomi.eagle.ai.v2.harness.RoutePlanPlanner.plan(pinned, budget, onDemandReportIntent);
    }

    /** 扩权重新审批：再次核验数据集权限后从 RoutePlan vN 升级到 v(N+1)。 */
    public com.xiaomi.eagle.ai.v2.harness.RoutePlan upgradePlan(
            com.xiaomi.eagle.ai.v2.harness.RoutePlan current,
            java.util.Set<com.xiaomi.eagle.ai.v2.harness.ExpertRole> extraExperts,
            java.util.Set<String> extraTools,
            boolean grantWrite,
            String reason) {
        if (current == null || current.pinnedRoute() == null) {
            throw new IllegalStateException("缺少当前 RoutePlan，无法升级授权");
        }
        authorizeOnly(current.pinnedRoute().intent());
        return current.upgradeToV2(extraExperts, extraTools, grantWrite, reason);
    }

    /** 提交阶段只做授权预检：越权必须在 HTTP 层 403，不能先收单再后台失败。 */
    public String authorizeOnly(AiV2Models.RouteIntent intent) {
        return products.authorize(intent == null ? null : intent.datasetKey());
    }

    public AiV2Models.RouteGateResult pin(AiV2Models.RouteIntent intent, String requestId) {
        String datasetKey;
        try {
            datasetKey = products.authorize(intent == null ? null : intent.datasetKey());
        } catch (BusinessException e) {
            // 授权失败是硬拒绝：调用方转 403，不伪装成「待补参」。
            throw e;
        }
        AiV2Models.RouteIntent base = intent == null
                ? new AiV2Models.RouteIntent("", "OVERVIEW", null, null, datasetKey, null, null, false)
                : intent;

        AiProductScopePort.Resolution resolution = resolveScope(base);

        // 无商品：先确认时间窗合法（可能是问题里的「最近 500 天」），再返回 context=null 的范围。
        // ③ 明确问指标/原因/趋势/证据但没有商品时，G2 返回具体追问，不拿全盘数据冒充该商品。
        if (resolution == null) {
            if (requiresExplicitProduct(base.question())) {
                return AiV2Models.RouteGateResult.rejected(AiV2Models.Rejection.clarification(
                        "SKU_MISSING", "请指定要查询的商品（SKU、商品名、系列或别名），我再按该范围取数", List.of()));
            }
            WindowDecision decision = decide(base, false);
            if (!decision.ok()) {
                return AiV2Models.RouteGateResult.rejected(AiV2Models.Rejection.clarification(
                        decision.errorCode(), decision.message(), List.of()));
            }
            DateRange range = decision.range();
            AiV2Models.RouteIntent resolved = new AiV2Models.RouteIntent(base.question(), base.task(), null,
                    base.category(), datasetKey, range == null ? null : range.start(),
                    range == null ? null : range.end(), base.conditional(), base.platforms());
            return AiV2Models.RouteGateResult.ok(new AiV2Models.PinnedRoute(requestId, resolved, List.of(),
                    null, fingerprint(datasetKey, List.of(), resolved, null)));
        }

        if (!resolution.found()) {
            // 歧义：命中方式的词面必须回给用户，否则「同一个别名」下一轮还会歧义一次
            String code = resolution.ambiguous() ? "SKU_AMBIGUOUS" : "SKU_NOT_FOUND";
            List<String> candidates = resolution.candidates().isEmpty()
                    ? List.of(resolution.term() == null ? String.valueOf(base.sku()) : resolution.term())
                    : resolution.candidates();
            return AiV2Models.RouteGateResult.rejected(AiV2Models.Rejection.clarification(code,
                    resolution.reason() == null ? "未找到该商品" : resolution.reason(), candidates));
        }

        // ③ 分析类意图若既没有页面/显式日期，也没有问句可解析时间，先补问时间，避免默认窗掩盖范围歧义。
        if (requiresExplicitRange(base.question()) && pageRange(base) == null
                && !QuestionScope.parse(base.question(), today.get()).resolved()) {
            return AiV2Models.RouteGateResult.rejected(AiV2Models.Rejection.clarification(
                    "DATE_MISSING", "请补充要分析的时间范围（例如 2026-11-07 至 2026-11-13，或最近7天）", List.of()));
        }
        WindowDecision decision = decide(base, true);
        if (!decision.ok()) {
            return AiV2Models.RouteGateResult.rejected(AiV2Models.Rejection.clarification(
                    decision.errorCode(), decision.message(), List.of()));
        }
        DateRange range = decision.range();
        List<String> skus = resolution.skus();
        if (skus.isEmpty()) {
            // 解析器说找到了却没给 sku：不能凭空造范围，按缺参处理
            return AiV2Models.RouteGateResult.rejected(AiV2Models.Rejection.clarification("SKU_NOT_FOUND",
                    resolution.reason() == null ? "未找到该商品" : resolution.reason(), List.of()));
        }
        QueryContext context;
        try {
            // 用「命中语义」打开上下文：系列/SPU 命中多 sku 时不会被压成单品口径
            // 传的是「闭区间自然日」，端口负责转成 ES 的左闭右开（to = end + 1）。
            Optional<QueryContext> opened = products.openContext(requestId, datasetKey, resolution.target(),
                    range.start(), range.end(), base.platforms());
            context = opened.orElse(null);
        } catch (BusinessException e) {
            if (e.getCode() == 403) {
                throw e;
            }
            AiV2Models.RouteGateResult rejected = AiV2Models.RouteGateResult.rejected(
                    AiV2Models.Rejection.clarification(
                            e.getCode() == 409 ? "SKU_AMBIGUOUS" : "SCOPE_UNAVAILABLE", e.getMessage(), skus));
            return rejected;
        } catch (IllegalArgumentException e) {
            return AiV2Models.RouteGateResult.rejected(AiV2Models.Rejection.clarification("INVALID_SCOPE",
                    e.getMessage(), skus));
        }
        AiV2Models.RouteIntent resolved = new AiV2Models.RouteIntent(base.question(), base.task(), skus.get(0),
                base.category(), datasetKey, range.start(), range.end(), base.conditional(), base.platforms());
        return AiV2Models.RouteGateResult.ok(new AiV2Models.PinnedRoute(requestId, resolved, skus, context,
                fingerprint(datasetKey, skus, resolved, context)));
    }

    /**
     * 商品范围来源：显式 sku → 问题里的商品词 → 无。
     *
     * <p>问题里「像商品但维表里没有」时不拦（避免把普通提问误判成缺参），
     * 但要落到无上下文路径：宁可降级，也不能拿别的东西冒充这个商品。
     */
    private AiProductScopePort.Resolution resolveScope(AiV2Models.RouteIntent base) {
        if (base.sku() != null && !base.sku().isBlank()) {
            return products.resolveSku(base.sku());
        }
        if (base.question() == null || base.question().isBlank()) {
            return null;
        }
        AiProductScopePort.Resolution mentioned = products.resolveMentioned(base.question()).orElse(null);
        if (mentioned == null) {
            return null;
        }
        if (!mentioned.found() && !mentioned.ambiguous()) {
            return null;
        }
        return mentioned;
    }

    /** 从问题里识别候选 sku（补参时用户往往直接回一个候选值）。 */
    public static String candidateIn(String question, List<String> candidates) {
        if (question == null || candidates == null || candidates.isEmpty()) {
            return null;
        }
        String upper = question.toUpperCase(Locale.ROOT);
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()
                    && upper.contains(candidate.toUpperCase(Locale.ROOT))) {
                return candidate;
            }
        }
        return null;
    }

    private record DateRange(LocalDate start, LocalDate end) {
    }

    /**
     * 时间窗决议结果：要么给出范围，要么给出「必须让用户先说清」的错误码。
     *
     * <p>{@code errorCode} 非空表示不能继续：日期写错不能回落默认窗（否则用户以为问的是那天），
     * 问句与页面锁定范围冲突也不能自己选一边（否则同一个问题在两个范围下给出两个数）。
     */
    private record WindowDecision(DateRange range, String errorCode, String message) {

        static WindowDecision ok(DateRange range) {
            return new WindowDecision(range, null, null);
        }

        static WindowDecision error(String code, String message) {
            return new WindowDecision(null, code, message);
        }

        boolean ok() {
            return errorCode == null;
        }
    }

    /**
     * 范围优先级（本轮修复的核心）：
     * <ol>
     *   <li>问句里的明确日期（ISO / 中文全日期）—— 最高，因为这是用户这轮真正在问的那天；</li>
     *   <li>问句里的相对时间（本周/上周/最近 N 天/今天…）；</li>
     *   <li>页面筛选带过来的日期段（{@code from/to}）或单日 {@code date} —— 属于「默认值」；</li>
     *   <li>都没有 → 最近 7 个完整自然日（不含今天）。</li>
     * </ol>
     *
     * <p>问句日期与页面锁定范围（from/to 都给了）不一致时返回 {@code SCOPE_CONFLICT} 让用户确认：
     * 悄悄用其中一个，是「我选的日期」和「回答的日期」对不上的另一半根因。
     */
    private WindowDecision decide(AiV2Models.RouteIntent intent, boolean allowDefault) {
        QuestionScope.Result question = QuestionScope.parse(intent.question(), today.get());
        switch (question.status()) {
            case INVALID -> {
                return WindowDecision.error("INVALID_DATE", question.message());
            }
            case AMBIGUOUS -> {
                return WindowDecision.error("DATE_AMBIGUOUS", question.message());
            }
            default -> {
                // 继续往下判断页面范围
            }
        }
        DateRange page = pageRange(intent);
        if (question.resolved()) {
            DateRange asked = new DateRange(question.window().start(), question.window().end());
            // ③ 页面显式锁定的 from/to 是用户本轮选择，优先于问句里的相对时间（最近7天/本周）；
            // 只有问句给出「具体某天/某段」与页面冲突时才要求确认。
            if (!question.absolute() && intent.rangeLocked() && page != null) {
                return validated(page.start(), page.end());
            }
            if (question.absolute() && intent.rangeLocked() && page != null && !page.equals(asked)) {
                return WindowDecision.error("SCOPE_CONFLICT", "问题里的日期是 " + asked.start() + " ~ "
                        + asked.end() + "，页面筛选是 " + page.start() + " ~ " + page.end()
                        + "。请确认按哪个范围查询（回复日期或清空页面筛选）");
            }
            return validated(asked.start(), asked.end());
        }
        if (page != null) {
            return validated(page.start(), page.end());
        }
        if (!allowDefault) {
            return WindowDecision.ok(null);
        }
        LocalDate end = today.get().minusDays(1);
        return validated(end.minusDays(6), end);
    }

    /** 分析类问题需要明确时间范围；问句里的「最近7天」等可解析时间不在此列。 */
    private static boolean requiresExplicitRange(String question) {
        if (question == null || question.isBlank()) {
            return false;
        }
        return question.contains("趋势") || question.contains("对比") || question.contains("原因")
                || question.contains("为什么") || question.contains("异常") || question.contains("风险")
                || question.contains("排行") || question.contains("证据");
    }

    /** 问的是具体商品指标/分析，而不是「整体/全盘」时，缺商品必须补问。 */
    private static boolean requiresExplicitProduct(String question) {
        if (question == null || question.isBlank()) {
            return false;
        }
        String q = question;
        boolean metricSpecific = q.contains("差评率") || q.contains("好评率") || q.contains("负面率")
                || q.contains("评论量") || q.contains("多少条") || q.contains("原因")
                || q.contains("为什么") || q.contains("趋势") || q.contains("原话")
                || q.contains("证据") || q.contains("排行") || q.contains("对比")
                || q.contains("风险") || q.contains("异常") || q.contains("反馈")
                || q.contains("评价") || q.contains("口碑") || q.contains("表现") || q.contains("情况");
        boolean wholeDataset = q.contains("整体") || q.contains("全盘") || q.contains("所有商品")
                || q.contains("全部商品") || q.contains("大盘");
        return metricSpecific && !wholeDataset;
    }

    /** 页面带来的范围：from/to 视为用户明确锁定；只有单日 date 时按「截至该日的默认窗」解释。 */
    private DateRange pageRange(AiV2Models.RouteIntent intent) {
        if (intent.startDate() != null && intent.endDate() != null) {
            return new DateRange(intent.startDate(), intent.endDate());
        }
        if (intent.startDate() == null && intent.endDate() == null) {
            return null;
        }
        LocalDate end = intent.endDate() != null ? intent.endDate() : today.get().minusDays(1);
        LocalDate start = intent.startDate() != null ? intent.startDate() : end.minusDays(6);
        return new DateRange(start, end);
    }

    private WindowDecision validated(LocalDate start, LocalDate end) {
        if (start == null || end == null) {
            return WindowDecision.ok(null);
        }
        if (start.isAfter(end)) {
            return WindowDecision.error("INVALID_DATE", "开始日期不能晚于结束日期：" + start + " ~ " + end);
        }
        if (ChronoUnit.DAYS.between(start, end) + 1 > maxRangeDays) {
            return WindowDecision.error("RANGE_TOO_LARGE",
                    "查询范围 " + (ChronoUnit.DAYS.between(start, end) + 1) + " 天超过上限 " + maxRangeDays + " 天");
        }
        return WindowDecision.ok(new DateRange(start, end));
    }

    private String fingerprint(String datasetKey, List<String> skus, AiV2Models.RouteIntent intent,
                               QueryContext context) {
        return datasetKey + "|" + skus + "|" + intent.task() + "|" + intent.startDate() + "|"
                + intent.endDate() + "|" + intent.platforms() + "|"
                + (context == null ? "no-context" : context.searchView().toString());
    }
}
