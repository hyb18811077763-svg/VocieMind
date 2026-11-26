package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.ai.v2.AiProductScopePort;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.QuestionScope;
import com.xiaomi.eagle.ai.v2.RouteScopeGate;
import com.xiaomi.eagle.ai.v2.spring.L6FactsAssembler;
import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.query.QueryBudget;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryProperties;
import com.xiaomi.eagle.query.QueryScope;
import com.xiaomi.eagle.query.QueryTimeRange;
import com.xiaomi.eagle.query.SearchView;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 范围与证据一致性回归（《AI问答范围、证据与补参修复实施文档》第一、二节）。
 *
 * <p>真机事故：问「9601 在 2026-11-24 怎么样」，问句里有完整日期，旧实现只认相对时间，
 * 静默回落 7 天窗 —— 首页同一天 8 条、问答却是 26 条，PSI 一个 50% 一个 53.85%。
 * 这里把四件事钉死：
 * <ol>
 *   <li>绝对日期必须解析，单日就是单日；</li>
 *   <li>写错/歧义/冲突要报明确错误，不许回落默认窗；</li>
 *   <li>闭区间自然日转 ES 左闭右开只做一次（to = end + 1）；</li>
 *   <li>引擎声明的窗口与冻结窗口不一致时，图表和证据不许进可信交付。</li>
 * </ol>
 */
class AiV2ScopeEvidenceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 26);
    private static final String DATASET = "ds:美妆:official";

    // ------------------------------------------------------------------ 问句日期解析

    @Test
    void parsesIsoSingleDay() {
        QuestionScope.Result result = QuestionScope.parse("9601 在 2026-11-24 表现怎么样", TODAY);

        assertEquals(QuestionScope.Status.OK, result.status());
        assertEquals(LocalDate.of(2026, 11, 24), result.window().start());
        assertEquals(LocalDate.of(2026, 11, 24), result.window().end(), "单日就是那一天，不能扩成 7 天");
        assertTrue(result.absolute(), "绝对日期要标记出来，才和页面锁定范围做冲突检查");
    }

    @Test
    void parsesChineseRangeWithExplicitYears() {
        QuestionScope.Result result = QuestionScope.parse("看一下2026年11月20日至2026年11月24日的数据", TODAY);

        assertEquals(QuestionScope.Status.OK, result.status());
        assertEquals(LocalDate.of(2026, 11, 20), result.window().start());
        assertEquals(LocalDate.of(2026, 11, 24), result.window().end());
        assertEquals(5, result.window().days());
    }

    @Test
    void rejectsInvalidCalendarDateInsteadOfFallingBack() {
        QuestionScope.Result result = QuestionScope.parse("2026-02-30 的差评有多少", TODAY);

        assertEquals(QuestionScope.Status.INVALID, result.status());
        assertNull(result.window());
        assertTrue(result.message().contains("不是有效日期"), result.message());
    }

    @Test
    void asksBackWhenYearIsMissing() {
        QuestionScope.Result result = QuestionScope.parse("11月24日的差评怎么样", TODAY);

        assertEquals(QuestionScope.Status.AMBIGUOUS, result.status());
        assertTrue(result.message().contains("缺少年份"), result.message());
    }

    @Test
    void absoluteDateWinsOverRelativeWords() {
        QuestionScope.Result result = QuestionScope.parse("最近一周里 2026-11-24 那天怎么样", TODAY);

        assertEquals(QuestionScope.Status.OK, result.status());
        assertEquals(LocalDate.of(2026, 11, 24), result.window().start());
        assertEquals(LocalDate.of(2026, 11, 24), result.window().end());
    }

    // ------------------------------------------------------------------ G2 范围决议

    @Test
    void questionDateBeatsPageDefaultDate() {
        ScriptedScope port = new ScriptedScope();
        // 页面默认窗是 7 天（date=11-26 推导），问句点名 11-24：必须按问句算
        AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent("9601 在 2026-11-24 怎么样", "SKU_STATUS",
                "9601", null, DATASET, LocalDate.of(2026, 11, 20), LocalDate.of(2026, 11, 26), false,
                List.of(), false);

        AiV2Models.RouteGateResult result = new RouteScopeGate(port, () -> TODAY, 92).pin(intent, "req-scope-1");

        assertTrue(result.ok(), () -> "应冻结范围，实际：" + result.rejection());
        assertEquals(LocalDate.of(2026, 11, 24), result.route().intent().startDate());
        assertEquals(LocalDate.of(2026, 11, 24), result.route().intent().endDate());
    }

    @Test
    void lockedPageRangeConflictsWithQuestionDate() {
        ScriptedScope port = new ScriptedScope();
        AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent("9601 在 2026-11-24 怎么样", "SKU_STATUS",
                "9601", null, DATASET, LocalDate.of(2026, 11, 20), LocalDate.of(2026, 11, 26), false,
                List.of(), true);

        AiV2Models.RouteGateResult result = new RouteScopeGate(port, () -> TODAY, 92).pin(intent, "req-scope-2");

        assertFalse(result.ok(), "锁定范围与问句日期冲突时必须先确认，不能自己选一边");
        assertTrue(result.clarification());
        assertEquals("SCOPE_CONFLICT", result.rejection().code());
        assertTrue(result.rejection().message().contains("2026-11-24"));
    }

    @Test
    void invalidQuestionDateIsClarificationNotDefaultWindow() {
        ScriptedScope port = new ScriptedScope();
        AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent("9601 在 2026-13-01 怎么样", "SKU_STATUS",
                "9601", null, DATASET, null, null, false);

        AiV2Models.RouteGateResult result = new RouteScopeGate(port, () -> TODAY, 92).pin(intent, "req-scope-3");

        assertFalse(result.ok());
        assertEquals("INVALID_DATE", result.rejection().code());
        assertTrue(port.opened.isEmpty(), "日期非法时绝不能去查 L6");
    }

    @Test
    void rangeOverLimitIsRejectedExplicitly() {
        ScriptedScope port = new ScriptedScope();
        AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent("看 2025-01-01 至 2026-11-24 的数据", "OVERVIEW",
                "9601", null, DATASET, null, null, false);

        AiV2Models.RouteGateResult result = new RouteScopeGate(port, () -> TODAY, 92).pin(intent, "req-scope-4");

        assertFalse(result.ok());
        assertEquals("RANGE_TOO_LARGE", result.rejection().code());
    }

    @Test
    void noDateInfoUsesLastSevenFullDays() {
        ScriptedScope port = new ScriptedScope();
        AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent("9601 整体怎么样", "OVERVIEW", "9601", null,
                DATASET, null, null, false);

        AiV2Models.RouteGateResult result = new RouteScopeGate(port, () -> TODAY, 92).pin(intent, "req-scope-5");

        assertTrue(result.ok());
        assertEquals(LocalDate.of(2026, 11, 19), result.route().intent().startDate());
        assertEquals(LocalDate.of(2026, 11, 25), result.route().intent().endDate(), "默认窗不含今天");
    }

    /** 闭区间自然日 → 左闭右开只转换一次：endDate=11-24 时 ES 的 to 必须是 11-25。 */
    @Test
    void inclusiveDayIsConvertedToExclusiveUpperBoundOnce() {
        ScriptedScope port = new ScriptedScope();
        AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent("9601 在 2026-11-24 怎么样", "SKU_STATUS",
                "9601", null, DATASET, null, null, false);

        AiV2Models.RouteGateResult result = new RouteScopeGate(port, () -> TODAY, 92).pin(intent, "req-scope-6");
        assertTrue(result.ok());

        assertEquals(1, port.opened.size());
        Opened opened = port.opened.get(0);
        assertEquals(LocalDate.of(2026, 11, 24), opened.start());
        assertEquals(LocalDate.of(2026, 11, 25), opened.endExclusive(), "少加一天就会丢掉 11-24 当天的数据");
        assertEquals(LocalDate.of(2026, 11, 24), opened.context().scope().range().fromInclusive().toLocalDate(),
                "下界就是用户选的那天 00:00");
        assertEquals(LocalDate.of(2026, 11, 25), opened.context().scope().range().toExclusive().toLocalDate());
    }

    @Test
    void platformsFromFiltersReachTheContext() {
        ScriptedScope port = new ScriptedScope();
        AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent("9601 最近 7 天怎么样", "TREND", "9601", null,
                DATASET, null, null, false, List.of("http"), false);

        AiV2Models.RouteGateResult result = new RouteScopeGate(port, () -> TODAY, 92).pin(intent, "req-scope-7");

        assertTrue(result.ok());
        assertEquals(List.of("http"), port.opened.get(0).platforms(), "页面筛了平台就必须进 QueryContext");
        assertEquals(List.of("http"), result.route().intent().platforms());
    }

    // ------------------------------------------------------------------ G4 证据一致性

    @Test
    void chartsAndEvidenceAreDroppedWhenEngineScopeDiffers() {
        AiV2Models.PinnedRoute route = route(LocalDate.of(2026, 11, 24), LocalDate.of(2026, 11, 24));
        AiV2Models.EngineAnswer answer = answer(LocalDate.of(2026, 11, 19), LocalDate.of(2026, 11, 25));

        AiV2Models.TrustedFacts facts = new L6FactsAssembler(new MetricService(null, null), null, null)
                .assemble(route, answer, null, null);

        assertTrue(facts.chartSeries().isEmpty(), "别的窗口的图表不许进可信交付");
        assertTrue(facts.evidenceIds().isEmpty(), "别的窗口的证据不许进可信交付");
        assertTrue(facts.missingData().contains(L6FactsAssembler.SCOPE_MISMATCH_NOTE),
                () -> "必须点名为什么没有图表：" + facts.missingData());
    }

    @Test
    void chartsAndEvidenceSurviveWhenEngineScopeMatches() {
        AiV2Models.PinnedRoute route = route(LocalDate.of(2026, 11, 24), LocalDate.of(2026, 11, 24));
        AiV2Models.EngineAnswer answer = answer(LocalDate.of(2026, 11, 24), LocalDate.of(2026, 11, 24));

        AiV2Models.TrustedFacts facts = new L6FactsAssembler(new MetricService(null, null), null, null)
                .assemble(route, answer, null, null);

        assertEquals(1, facts.chartSeries().size());
        assertEquals(List.of("cmt-1"), facts.evidenceIds());
        assertFalse(facts.missingData().contains(L6FactsAssembler.SCOPE_MISMATCH_NOTE));
    }

    // ------------------------------------------------------------------ 夹具

    private AiV2Models.PinnedRoute route(LocalDate start, LocalDate end) {
        AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent("9601 在 2026-11-24 怎么样", "SKU_STATUS",
                "9601", null, DATASET, start, end, false);
        return new AiV2Models.PinnedRoute("req-g4", intent, List.of("9601"), null, "fp-g4");
    }

    private AiV2Models.EngineAnswer answer(LocalDate scopeFrom, LocalDate scopeTo) {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("metrics", Map.of("T", 8));
        Map<String, Object> chart = new LinkedHashMap<>();
        chart.put("type", "line");
        return new AiV2Models.EngineAnswer(AiV2Models.NarrativeDraft.of("11-24 共 8 条评论", "rule"), "rule",
                "OK", raw, new java.util.LinkedHashSet<>(List.of("SKU_STATUS")), List.of("cmt-1"),
                Map.of("T", 8), List.of(chart), java.util.Set.of("8"), List.of(), List.of(), null, null,
                null, scopeFrom, scopeTo);
    }

    private record Opened(LocalDate start, LocalDate endExclusive, List<String> platforms, QueryContext context) {
    }

    /** 假商品端口：记录 G2 传下去的范围与平台，并按 L6 的「闭区间→左闭右开」规则造上下文。 */
    private static final class ScriptedScope implements AiProductScopePort {

        final List<Opened> opened = new ArrayList<>();

        @Override
        public String authorize(String datasetKey) {
            return datasetKey == null ? DATASET : datasetKey;
        }

        @Override
        public Resolution resolveSku(String sku) {
            return "9601".equals(sku) ? Resolution.found(List.of("9601"), null)
                    : Resolution.missing(List.of("9601"), "未找到该商品");
        }

        @Override
        public Optional<Resolution> resolveMentioned(String question) {
            return question != null && question.contains("9601")
                    ? Optional.of(Resolution.found("SKU", "9601", List.of("9601"), null))
                    : Optional.empty();
        }

        @Override
        public Optional<QueryContext> openContext(String requestId, String datasetKey, String sku,
                                                  LocalDate startDate, LocalDate endDate) {
            return openContext(requestId, datasetKey, ProductTarget.ofSku(sku), startDate, endDate, List.of());
        }

        @Override
        public Optional<QueryContext> openContext(String requestId, String datasetKey, ProductTarget target,
                                                  LocalDate startDate, LocalDate endDate) {
            return openContext(requestId, datasetKey, target, startDate, endDate, List.of());
        }

        @Override
        public Optional<QueryContext> openContext(String requestId, String datasetKey, ProductTarget target,
                                                  LocalDate startDate, LocalDate endDate, List<String> platforms) {
            // 与 L6ProductScopePort 一致：endDate 是含首尾的自然日，这里 +1 天变左闭右开
            LocalDate endExclusive = endDate == null ? null : endDate.plusDays(1);
            opened.add(new Opened(startDate, endExclusive, platforms, null));
            QueryScope scope = new QueryScope(datasetKey, target.skus(), platforms,
                    new QueryTimeRange(startDate.atStartOfDay(), endExclusive.atStartOfDay()));
            QueryContext context = new QueryContext(requestId, scope, MetricContract.VERSION, "policy-1",
                    QueryBudget.of(new QueryProperties()),
                    new SearchView("eagle-mvp-reviews-official-v2", "eagle-mvp-reviews-official", true,
                            List.of(), List.of("alias:test"), List.of()),
                    LocalDateTime.now());
            opened.set(opened.size() - 1, new Opened(startDate, endExclusive, platforms, context));
            return Optional.of(context);
        }
    }
}
