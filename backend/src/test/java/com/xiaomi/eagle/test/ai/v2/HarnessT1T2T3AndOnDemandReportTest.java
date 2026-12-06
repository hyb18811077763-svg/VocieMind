package com.xiaomi.eagle.test.ai.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.ConditionalTriggerGate;
import com.xiaomi.eagle.ai.v2.harness.AnalysisSnapshotStore;
import com.xiaomi.eagle.ai.v2.harness.ExecutionBudget;
import com.xiaomi.eagle.ai.v2.harness.ExecutionMode;
import com.xiaomi.eagle.ai.v2.harness.ExpertRole;
import com.xiaomi.eagle.ai.v2.harness.G3ToolSecurityMiddleware;
import com.xiaomi.eagle.ai.v2.harness.HarnessAnswerEngine;
import com.xiaomi.eagle.ai.v2.harness.OnDemandReportPort;
import com.xiaomi.eagle.ai.v2.harness.ResultRegistry;
import com.xiaomi.eagle.ai.v2.harness.RoutePlan;
import com.xiaomi.eagle.ai.v2.harness.RoutePlanPlanner;
import com.xiaomi.eagle.ai.v2.spring.LegacyAiAnswerEngine;
import com.xiaomi.eagle.ai.v2.spring.V2ReActAnswerEngine;
import com.xiaomi.eagle.ai.v2.spring.V2ToolSession;
import com.xiaomi.eagle.common.Metrics;
import com.xiaomi.eagle.contract.api.ReportContractDtos;
import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricModels;
import com.xiaomi.eagle.metrics.MetricPolicy;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.metrics.MetricsProperties;
import com.xiaomi.eagle.query.EvidenceCriteria;
import com.xiaomi.eagle.query.EvidenceService;
import com.xiaomi.eagle.query.QueryBudget;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryDataStatus;
import com.xiaomi.eagle.query.QueryScope;
import com.xiaomi.eagle.query.QueryTimeRange;
import com.xiaomi.eagle.query.SearchView;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

class HarnessT1T2T3AndOnDemandReportTest {

    private static final LocalDate FROM = LocalDate.of(2026, 11, 18);
    private static final LocalDate TO = LocalDate.of(2026, 11, 24);

    @Test
    void t1DirectRunsWithSingleToolCallAndZeroSubagentCalls() {
        MetricService metricService = mockMetricService(100, 90, 20, 10);
        EvidenceService evidenceService = Mockito.mock(EvidenceService.class);
        HarnessAnswerEngine engine = buildEngine(metricService, evidenceService, null, null);

        AiV2Models.PinnedRoute pinned = pinnedRoute("OVERVIEW", "昨天 SKU-1 表现怎么样", false);
        AiRunContext ctx = new AiRunContext("req-t1", "owner", "s-t1",
                System.currentTimeMillis(), 20_000L, 25_000L, 4, 4, null);
        AiExecutionState state = new AiExecutionState(ctx);
        AiV2Models.EngineRequest req = new AiV2Models.EngineRequest(
                "req-t1", "owner", "s-t1", "昨天 SKU-1 表现怎么样",
                TO, "", "", FROM, TO, List.of(), pinned);

        AiV2Models.EngineAnswer ans = engine.answer(req, ctx, state);

        assertEquals("harness-t1_direct", ans.provider());
        assertEquals(1, ctx.toolCalls(), "T1 直查应只消耗 1 次工具调用（无 G3 双重扣减）");
        assertEquals(0, ctx.modelCalls(), "T1 直查不应启动 Subagent 模型调用");
        assertEquals(100L, ((Number) ans.metrics().get("T")).longValue());
        assertEquals(20L, ((Number) ans.metrics().get("N")).longValue());
    }

    @Test
    void t3MultiExpertSharesResultRegistryAndRespectsConditionalTrigger() {
        MetricService metricService = mockMetricService(120, 100, 40, 10);
        EvidenceService evidenceService = mockEvidenceService();
        HarnessAnswerEngine engine = buildEngine(metricService, evidenceService, null, null);

        AiV2Models.PinnedRoute pinned = pinnedRoute("TREND_THEN_REASONS",
                "最近7天负面趋势，如果明显上涨再查质量原因和风险", true);
        AiRunContext ctx = new AiRunContext("req-t3", "owner", "s-t3",
                System.currentTimeMillis(), 20_000L, 25_000L, 5, 4, null);
        AiExecutionState state = new AiExecutionState(ctx);
        AiV2Models.EngineRequest req = new AiV2Models.EngineRequest(
                "req-t3", "owner", "s-t3", pinned.intent().question(),
                TO, "", "", FROM, TO, List.of(), pinned);

        AiV2Models.EngineAnswer ans = engine.answer(req, ctx, state);

        assertEquals("harness-t3_multi_expert", ans.provider());
        assertEquals("T3_MULTI_EXPERT", ans.answer().get("executionMode"));
        assertTrue(ctx.toolCalls() >= 2 && ctx.toolCalls() <= 3);
        assertFalse(ans.evidenceIds().isEmpty());
        assertTrue(ans.taskIds().contains("TREND_THEN_REASONS"));
    }

    @Test
    void g3SecurityMiddlewareBlocksUnauthorizedToolAndUnauthorizedWrite() {
        AiV2Models.PinnedRoute pinned = pinnedRoute("OVERVIEW", "查概览", false);
        AiRunContext ctx = new AiRunContext("req-g3", "owner", "s-g3",
                System.currentTimeMillis(), 20_000L, 25_000L, 3, 3, null);
        AiExecutionState state = new AiExecutionState(ctx);
        ExecutionBudget budget = new ExecutionBudget(ctx, 2, 2);
        RoutePlan readOnlyPlan = new RoutePlan(1, ExecutionMode.T1_DIRECT, Set.of(ExpertRole.DATA_AGENT),
                Set.of("summarize_metrics"), false, false, pinned, budget, "TEST");

        V2ToolSession session = new V2ToolSession(pinned, ctx, state, new ObjectMapper());
        G3ToolSecurityMiddleware g3 = new G3ToolSecurityMiddleware(
                readOnlyPlan, session, new ResultRegistry(), new ObjectMapper());

        String deniedExpert = g3.invoke(ExpertRole.ACTION_AGENT, "summarize_metrics", "v", Map.of(), Map::of);
        assertTrue(deniedExpert.contains("EXPERT_NOT_AUTHORIZED"));

        String deniedTool = g3.invoke(ExpertRole.DATA_AGENT, "get_negative_reasons", "v", Map.of(), Map::of);
        assertTrue(deniedTool.contains("TOOL_NOT_WHITELISTED"));
    }

    @Test
    void onDemandReportBranchComposesAndPersistsViaActionAgent() {
        MetricService metricService = mockMetricService(80, 75, 18, 5);
        EvidenceService evidenceService = mockEvidenceService();
        AtomicReference<ReportContractDtos.OnDemandReportRequest> captured = new AtomicReference<>();
        OnDemandReportPort reportPort = req -> {
            captured.set(req);
            return new ReportContractDtos.OnDemandReportResponse(
                    11L, 22L, 1, "DAILY", TO, "ds:美妆:demo|sku:SKU-1", "FULL", "digest-1", true);
        };
        HarnessAnswerEngine engine = buildEngine(metricService, evidenceService, null, reportPort);

        AiV2Models.PinnedRoute pinned = pinnedRoute("OVERVIEW", "请根据这次分析生成日报", false);
        AiRunContext ctx = new AiRunContext("req-odr", "owner", "s-odr",
                System.currentTimeMillis(), 20_000L, 25_000L, 5, 4, null);
        AiExecutionState state = new AiExecutionState(ctx);
        AiV2Models.EngineRequest req = new AiV2Models.EngineRequest(
                "req-odr", "owner", "s-odr", "请根据这次分析生成日报",
                TO, "", "", FROM, TO, List.of(), pinned);

        AiV2Models.EngineAnswer ans = engine.answer(req, ctx, state);

        assertEquals("harness-on-demand-report", ans.provider());
        assertNotNull(captured.get());
        assertTrue(captured.get().idempotencyKey().startsWith("ondemand:s-odr:req-odr"));
        assertTrue(ans.answer().get("generatedReport") instanceof Map<?, ?>);
        assertEquals(22L, ((Map<?, ?>) ans.answer().get("generatedReport")).get("versionId"));
    }

    private static HarnessAnswerEngine buildEngine(MetricService metricService,
                                                   EvidenceService evidenceService,
                                                   AnalysisSnapshotStore snapshotStore,
                                                   OnDemandReportPort reportPort) {
        MetricsProperties mp = new MetricsProperties();
        mp.setMinSample(20);
        mp.setMinDelta(2.0);
        mp.setCoverageThreshold(0.5);
        MetricPolicy policy = new MetricPolicy(mp);
        LegacyAiAnswerEngine legacy = Mockito.mock(LegacyAiAnswerEngine.class);
        V2ReActAnswerEngine react = Mockito.mock(V2ReActAnswerEngine.class);
        return new HarnessAnswerEngine(null, metricService, policy, evidenceService,
                new ConditionalTriggerGate(), legacy, react, snapshotStore, reportPort,
                new ObjectMapper(), 5000L, true);
    }

    private static AiV2Models.PinnedRoute pinnedRoute(String task, String question, boolean conditional) {
        QueryScope scope = new QueryScope("ds:美妆:demo", List.of("SKU-1"), List.of(),
                new QueryTimeRange(FROM.atStartOfDay(), TO.plusDays(1).atStartOfDay()));
        SearchView view = new SearchView("eagle", "eagle", false, List.of(), List.of("eagle"), List.of());
        QueryContext qctx = new QueryContext("req-1", scope, MetricContract.VERSION, "metric-policy-v1",
                new QueryBudget(92, 50, 4, 2, 1000, 500, "1m"), view, LocalDateTime.now());
        AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent(
                question, task, "SKU-1", null, "ds:美妆:demo", FROM, TO, conditional, List.of(), true);
        return new AiV2Models.PinnedRoute("req-1", intent, List.of("SKU-1"), qctx, "fp-1");
    }

    private static MetricService mockMetricService(long total, long confirmed, long negative, long prevNegative) {
        MetricService svc = Mockito.mock(MetricService.class);
        MetricModels.MetricComputation cur = comp(total, confirmed, negative, "rv-cur");
        MetricModels.MetricComputation prev = comp(total, confirmed, prevNegative, "rv-prev");
        when(svc.compute(any(), any())).thenReturn(cur);
        when(svc.previous(any(), any())).thenReturn(prev);
        return svc;
    }

    private static MetricModels.MetricComputation comp(long total, long confirmed, long negative, String rv) {
        long positive = Math.max(0, confirmed - negative);
        MetricModels.MetricSnapshot snap = new MetricModels.MetricSnapshot(
                total, confirmed, negative, 0L, 0L, 10L, 1000L, QueryDataStatus.OK, List.of(), rv);
        Double nt = Metrics.rate(negative, total);
        Double nc = Metrics.rate(negative, confirmed);
        Double pc = Metrics.rate(positive, confirmed);
        Double psi = Metrics.psi(positive, negative);
        List<MetricModels.MetricValue> values = List.of(
                new MetricModels.MetricValue(MetricContract.MetricId.T, (double) total, total,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, null, null, null),
                new MetricModels.MetricValue(MetricContract.MetricId.C, (double) confirmed, confirmed,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, null, null, null),
                new MetricModels.MetricValue(MetricContract.MetricId.N, (double) negative, negative,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, null, null, null),
                new MetricModels.MetricValue(MetricContract.MetricId.POSITIVE, (double) positive, positive,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, null, null, null),
                new MetricModels.MetricValue(MetricContract.MetricId.NEUTRAL, 0.0, 0L,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, null, null, null),
                new MetricModels.MetricValue(MetricContract.MetricId.NEGATIVE, (double) negative, negative,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, null, null, null),
                new MetricModels.MetricValue(MetricContract.MetricId.UNCONFIRMED, (double) (total - confirmed), total - confirmed,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, null, null, null),
                new MetricModels.MetricValue(MetricContract.MetricId.RATIO_N_T, nt, null,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, negative, total, null),
                new MetricModels.MetricValue(MetricContract.MetricId.RATIO_N_C, nc, null,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, negative, confirmed, null),
                new MetricModels.MetricValue(MetricContract.MetricId.RATIO_P_C, pc, null,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, positive, confirmed, null),
                new MetricModels.MetricValue(MetricContract.MetricId.PSI, psi, null,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, positive - negative, positive + negative, null)
        );
        return new MetricModels.MetricComputation(
                null, snap, List.of(), values,
                List.of(new MetricModels.DayPoint(FROM, total, confirmed, negative)),
                List.of(),
                List.of(new MetricModels.TagBucket(1L, "漏液", "包装/漏液", negative, negative)),
                List.of(new MetricModels.SkuBucket("SKU-1", total, negative)),
                QueryDataStatus.OK, List.of());
    }

    private static EvidenceService mockEvidenceService() {
        EvidenceService ev = Mockito.mock(EvidenceService.class);
        EvidenceService.EvidencePage page = new EvidenceService.EvidencePage(
                List.of(new EvidenceService.EvidenceItem(
                        9001L, "off-9001", 1L, "SKU-1", "京东", "负面", -1,
                        LocalDateTime.of(2026, 11, 20, 10, 0), "瓶口漏液严重", List.of(), List.of(1L))),
                1L, 1, 5, QueryDataStatus.OK, List.of(), "rv-cur");
        when(ev.find(any(), any(EvidenceCriteria.class), any())).thenReturn(page);
        return ev;
    }
}
