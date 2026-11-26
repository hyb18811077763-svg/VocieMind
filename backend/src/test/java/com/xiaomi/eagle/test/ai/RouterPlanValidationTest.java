package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.routing.RouteDraftParser;
import com.xiaomi.eagle.ai.routing.RouteModels;
import com.xiaomi.eagle.ai.routing.RoutePlanValidator;
import com.xiaomi.eagle.ai.routing.RouterPromptProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R1：任务单的解析与校验（全部离线，不访问模型）。
 *
 * <p>这里盯的不是"能跑通"，而是几个容易骗过验收的点：任务顺序是否保留、品类会不会被
 * 悄悄扩成全盘、两个商品会不会只取第一个、两个日期会不会只取首个、系统今天没数据时
 * 会不会把数据集最后一天伪装成今天。
 */
class RouterPlanValidationTest {

    private static final String SKU_A = "演示护肤精华A";
    private static final String SKU_B = "演示护肤口红B";
    private static final LocalDate BASIS = LocalDate.of(2026, 11, 12);
    private static final LocalDate DATASET_START = LocalDate.of(2026, 10, 14);
    private static final LocalDate DATASET_END = LocalDate.of(2026, 11, 13);

    private final RouterPromptProvider promptProvider = new RouterPromptProvider();
    private final RouteDraftParser parser = new RouteDraftParser();
    private final RoutePlanValidator validator = new RoutePlanValidator(promptProvider);

    private RouteModels.RouteInput input(String text) {
        return new RouteModels.RouteInput(text, BASIS, "REQUEST", DATASET_START, DATASET_END,
                DATASET_END,
                List.of(new RouteModels.ProductRef(1L, SKU_A, "护肤精华", List.of("精华A")),
                        new RouteModels.ProductRef(2L, SKU_B, "护肤彩妆", List.of("口红A"))),
                List.of("护肤精华", "护肤彩妆"), null, null);
    }

    private RouteModels.RouteDraft draft(RouteModels.TaskType... tasks) {
        return new RouteModels.RouteDraft(RouteModels.Decision.READY, List.of(tasks),
                RouteModels.ScopeKind.SKU, "精华A", null,
                new RouteModels.TimeSpec(RouteModels.TimeKind.LAST_7_DAYS, null, null), List.of(), null);
    }

    @BeforeEach
    void promptLoaded() {
        assertTrue(promptProvider.prompt().contains("eagle-router"), "路由提示词必须从类路径加载");
        assertNotNull(promptProvider.promptHash());
    }

    @Test
    void threeTasksKeepOrderAndGetStableIds() {
        RouteModels.RoutePlan plan = validator.validate(
                draft(RouteModels.TaskType.TREND, RouteModels.TaskType.NEGATIVE_REASON,
                        RouteModels.TaskType.ACTION_ADVICE), input("精华A最近7天差评为什么涨，怎么处理"));

        assertEquals(RouteModels.Decision.READY, plan.decision());
        assertEquals(List.of("t1", "t2", "t3"), plan.tasks().stream().map(RouteModels.RouteTask::id).toList());
        assertEquals(List.of(RouteModels.TaskType.TREND, RouteModels.TaskType.NEGATIVE_REASON,
                RouteModels.TaskType.ACTION_ADVICE), plan.types());
        assertEquals(RouteModels.TaskType.TREND, plan.primaryType(), "主意图取首任务");
        assertEquals(SKU_A, plan.scope().canonicalSku(), "别名必须规范化到目录里的商品名");
    }

    @Test
    void duplicateTasksAreDeduplicated() {
        RouteModels.RoutePlan plan = validator.validate(draft(RouteModels.TaskType.TREND,
                RouteModels.TaskType.TREND, RouteModels.TaskType.NEGATIVE_REASON),
                input("精华A趋势和差评原因"));
        assertEquals(List.of(RouteModels.TaskType.TREND, RouteModels.TaskType.NEGATIVE_REASON), plan.types());
    }

    @Test
    void unknownFieldIsRejectedByStrictParser() {
        String json = """
                {"schemaVersion":1,"decision":"READY","tasks":["TREND"],"scopeKind":"SKU",
                 "skuRef":"精华A","categoryRef":null,"time":{"kind":"LAST_7_DAYS","startDate":null,"endDate":null},
                 "missingFields":[],"clarificationQuestion":null,"injected":"' or 1=1 --"}
                """;
        assertThrows(RouteDraftParser.RouteParseException.class, () -> parser.parse(json));
    }

    @Test
    void fencedJsonAndTrailingProseAreRejected() {
        String fenced = "```json\n{\"schemaVersion\":1,\"decision\":\"READY\",\"tasks\":[\"TREND\"],"
                + "\"scopeKind\":\"ALL\",\"time\":{\"kind\":\"TODAY\"},\"missingFields\":[]}\n```";
        assertThrows(RouteDraftParser.RouteParseException.class, () -> parser.parse(fenced),
                "宽容剥离代码围栏等于让解析失败也能驱动业务查询");

        String trailing = "{\"schemaVersion\":1,\"decision\":\"READY\",\"tasks\":[\"TREND\"],"
                + "\"scopeKind\":\"ALL\",\"time\":{\"kind\":\"TODAY\"},\"missingFields\":[]} 以上是任务单";
        assertThrows(RouteDraftParser.RouteParseException.class, () -> parser.parse(trailing));
    }

    @Test
    void twoProductsAreUnsupportedInsteadOfSilentlyPickingFirst() {
        RouteModels.RoutePlan plan = validator.validate(draft(RouteModels.TaskType.TREND),
                input("精华A和口红A最近7天趋势对比一下"));
        assertEquals(RouteModels.Decision.UNSUPPORTED, plan.decision());
        assertEquals("COMPARISON_UNSUPPORTED", plan.reasonCode());
        assertTrue(plan.tasks().isEmpty(), "不支持时必须没有可执行任务");
    }

    @Test
    void unknownSkuAsksForClarification() {
        RouteModels.RouteDraft unknown = new RouteModels.RouteDraft(RouteModels.Decision.READY,
                List.of(RouteModels.TaskType.TREND), RouteModels.ScopeKind.SKU, "不存在的商品B", null,
                new RouteModels.TimeSpec(RouteModels.TimeKind.LAST_7_DAYS, null, null), List.of(), null);
        RouteModels.RoutePlan plan = validator.validate(unknown, input("不存在的商品B最近7天趋势"));
        assertEquals(RouteModels.Decision.NEEDS_CLARIFICATION, plan.decision());
        assertTrue(plan.missingFields().contains(RouteModels.MissingField.SKU));
        assertEquals(RouteModels.ScopeKind.UNRESOLVED, plan.scope().scopeKind());
    }

    @Test
    void categoryQuestionIsNotExpandedToAll() {
        RouteModels.RouteDraft categoryDraft = new RouteModels.RouteDraft(RouteModels.Decision.READY,
                List.of(RouteModels.TaskType.NEGATIVE_REASON), RouteModels.ScopeKind.ALL, null, null,
                new RouteModels.TimeSpec(RouteModels.TimeKind.LAST_7_DAYS, null, null), List.of(), null);
        RouteModels.RoutePlan plan = validator.validate(categoryDraft,
                input("护肤精华品类最近7天差评原因"));
        assertEquals("护肤精华", plan.scope().canonicalCategory());
        assertEquals(RouteModels.ScopeKind.CATEGORY, plan.scope().scopeKind(), "品类问题不能扩成全盘");
        assertNull(plan.scope().canonicalSku());
    }

    @Test
    void twoIsoDatesBecomeOneConsecutiveRange() {
        RouteModels.RoutePlan plan = validator.validate(draft(RouteModels.TaskType.TREND),
                input("精华A 2026-11-05 到 2026-11-08 的趋势"));
        assertEquals(RouteModels.Decision.READY, plan.decision());
        assertEquals(LocalDate.of(2026, 11, 5), plan.scope().startDate());
        assertEquals(LocalDate.of(2026, 11, 8), plan.scope().endDate(), "区间两端都要保留，不能只取首日");
        assertEquals("EXPLICIT", plan.scope().dateBasis());
    }

    @Test
    void threeDatesAreAmbiguous() {
        RouteModels.RoutePlan plan = validator.validate(draft(RouteModels.TaskType.TREND),
                input("精华A 2026-11-05、2026-11-08、2026-11-11 的趋势"));
        assertEquals(RouteModels.Decision.NEEDS_CLARIFICATION, plan.decision());
        assertEquals("DATE_AMBIGUOUS", plan.reasonCode());
    }

    @Test
    void explicitRangeIsKeptAndThisWeekStartsMonday() {
        RouteModels.RoutePlan range = validator.validate(draft(RouteModels.TaskType.TREND),
                input("精华A 2026-11-01 到 2026-11-07 的趋势"));
        assertEquals(LocalDate.of(2026, 11, 1), range.scope().startDate());
        assertEquals(LocalDate.of(2026, 11, 7), range.scope().endDate());
        assertEquals("EXPLICIT", range.scope().dateBasis());

        RouteModels.RoutePlan week = validator.validate(draft(RouteModels.TaskType.TREND),
                input("精华A本周趋势"));
        assertEquals(LocalDate.of(2026, 11, 9), week.scope().startDate(), "本周从周一开始");
        assertEquals(BASIS, week.scope().endDate(), "到业务基准日结束");

        RouteModels.RoutePlan seven = validator.validate(draft(RouteModels.TaskType.TREND),
                input("精华A最近7天趋势"));
        assertEquals(LocalDate.of(2026, 11, 6), seven.scope().startDate(), "最近7天=基准日前6天起");
        assertEquals(BASIS, seven.scope().endDate());
    }

    @Test
    void todayOutsideDatasetIsExplainedNotReplaced() {
        // 系统当前日（2026-11-15）晚于数据集最后一天（2026-11-13）：必须明确告知，不能偷偷改成 11-13。
        RouteModels.RoutePlan plan = validator.validate(draft(RouteModels.TaskType.OVERVIEW),
                input("今天整体情况怎么样"));
        assertEquals(RouteModels.Decision.NEEDS_CLARIFICATION, plan.decision());
        assertNotNull(plan.clarificationQuestion());
        assertTrue(plan.clarificationQuestion().contains("2026-11-13"),
                "追问里要给出可用日期：" + plan.clarificationQuestion());
    }

    @Test
    void textProductOverridesModelCandidate() {
        // 文本说口红A，模型候选说精华A：以用户明确对象为准，不能信模型。
        RouteModels.RoutePlan plan = validator.validate(draft(RouteModels.TaskType.TREND),
                input("口红A最近7天趋势怎么样"));
        assertEquals(SKU_B, plan.scope().canonicalSku());
    }

    @Test
    void rankingOnSkuScopeIsRefused() {
        RouteModels.RoutePlan plan = validator.validate(draft(RouteModels.TaskType.RANKING),
                input("精华A的排行"));
        assertEquals(RouteModels.Decision.UNSUPPORTED, plan.decision());
        assertEquals("RANKING_REQUIRES_BROADER_SCOPE", plan.reasonCode());
    }

    @Test
    void businessActionIsRefusedExplicitly() {
        RouteModels.RoutePlan plan = validator.validate(draft(RouteModels.TaskType.ACTION_ADVICE),
                input("把这个商品下架，并给客户退款"));
        assertEquals(RouteModels.Decision.UNSUPPORTED, plan.decision());
        assertEquals("BUSINESS_ACTION_UNSUPPORTED", plan.reasonCode());
    }

    @Test
    void ruleResolverProducesSameShapeAndNeverGuesses() {
        com.xiaomi.eagle.ai.routing.RuleRouteResolver rules =
                new com.xiaomi.eagle.ai.routing.RuleRouteResolver(validator);
        RouteModels.RoutePlan simple = rules.resolve(input("精华A最近7天趋势"));
        assertEquals(RouteModels.Decision.READY, simple.decision());
        assertEquals(RouteModels.RouteSource.RULE, simple.routeSource());
        assertEquals(List.of(RouteModels.TaskType.TREND), simple.types());

        RouteModels.RoutePlan unclear = rules.resolve(input("帮我看看这个事儿"));
        assertEquals(RouteModels.Decision.NEEDS_CLARIFICATION, unclear.decision(),
                "规则说不清时必须追问，不能猜一个任务");
    }
}
