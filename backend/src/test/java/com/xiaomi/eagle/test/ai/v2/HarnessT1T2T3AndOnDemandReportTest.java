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
import com.xiaomi.eagle.ai.v2.harness.HarnessRuntimeFactory;
import com.xiaomi.eagle.ai.v2.harness.OnDemandReportPort;
import com.xiaomi.eagle.ai.v2.harness.ResultRegistry;
import com.xiaomi.eagle.ai.v2.harness.RoutePlan;
import com.xiaomi.eagle.ai.v2.harness.RoutePlanPlanner;
import com.xiaomi.eagle.ai.v2.spring.V2L6Toolbox;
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

/**
 * 单体 Harness 验收：T1 直查、T3 多专家收口、G3 白名单与按需报告候选拼装。
 * 原生 HarnessAgent 的模型循环由 {@link FakeHarnessController} 替代，避免单测依赖真实模型。
 */
class HarnessT1T2T3AndOnDemandReportTest {

    private static final LocalDate FROM = LocalDate.of(2026, 11, 18);
    private static final LocalDate TO = LocalDate.of(2026, 11, 24);

    @Test
    void t1DirectRunsWithSingleToolCallAndZeroSubagentCalls() {
        MetricService metricService = mockMetricService(100, 90, 20, 10);
        EvidenceService evidenceService = Mockito.mock(EvidenceService.class);
        HarnessAnswerEngine engine = buildEngine(metricService, evidenceService, null, null,
                new FakeHarnessController());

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
    void harnessSelectsExpertsSharesResultRegistryAndRespectsConditionalTrigger() {
        MetricService metricService = mockMetricService(120, 100, 40, 10);
        EvidenceService evidenceService = mockEvidenceService();
        HarnessAnswerEngine engine = buildEngine(metricService, evidenceService, null, null,
                new FakeHarnessController());

        AiV2Models.PinnedRoute pinned = pinnedRoute("TREND_THEN_REASONS",
                "最近7天负面趋势，如果明显上涨再查质量原因和风险", true);
        AiRunContext ctx = new AiRunContext("req-t3", "owner", "s-t3",
                System.currentTimeMillis(), 20_000L, 25_000L, 5, 4, null);
        AiExecutionState state = new AiExecutionState(ctx);
        AiV2Models.EngineRequest req = new AiV2Models.EngineRequest(
                "req-t3", "owner", "s-t3", pinned.intent().question(),
                TO, "", "", FROM, TO, List.of(), pinned);

        AiV2Models.EngineAnswer ans = engine.answer(req, ctx, state);

        assertEquals("harness", ans.provider());
        assertEquals("HARNESS", ans.answer().get("executionMode"));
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
    void onDemandReportBranchReturnsCandidateForKernelPersistence() {
        MetricService metricService = mockMetricService(80, 75, 18, 5);
        EvidenceService evidenceService = mockEvidenceService();
        AtomicReference<ReportContractDtos.OnDemandReportRequest> captured = new AtomicReference<>();
        OnDemandReportPort reportPort = req -> {
            captured.set(req);
            return new ReportContractDtos.OnDemandReportResponse(
                    11L, 22L, 1, "DAILY", TO, "ds:美妆:demo|sku:SKU-1", "FULL", "digest-1", true);
        };
        HarnessAnswerEngine engine = buildEngine(metricService, evidenceService, null, reportPort,
                new FakeHarnessController());

        AiV2Models.PinnedRoute pinned = pinnedRoute("OVERVIEW", "请根据这次分析生成日报", false);
        AiRunContext ctx = new AiRunContext("req-odr", "owner", "s-odr",
                System.currentTimeMillis(), 20_000L, 25_000L, 5, 4, null);
        AiExecutionState state = new AiExecutionState(ctx);
        AiV2Models.EngineRequest req = new AiV2Models.EngineRequest(
                "req-odr", "owner", "s-odr", "请根据这次分析生成日报",
                TO, "", "", FROM, TO, List.of(), pinned);

        AiV2Models.EngineAnswer ans = engine.answer(req, ctx, state);

        assertEquals("harness-on-demand-report", ans.provider());
        assertNotNull(ans.pendingOnDemandReport());
        assertTrue(ans.pendingOnDemandReport().idempotencyKey().startsWith("ondemand:s-odr:req-odr"));
        assertFalse(ans.pendingOnDemandReport().metrics().isEmpty());
        // 单体装配里正式落库由 AiExecutionKernel 在 G4 验收后调用 LocalOnDemandReportPort 完成。
    }

    @Test
    void harnessWithVerifiedFactsButNoDraftReturnsPartialDelivery() {
        MetricService metricService = mockMetricService(120, 100, 40, 10);
        EvidenceService evidenceService = mockEvidenceService();
        HarnessAnswerEngine engine = buildEngine(metricService, evidenceService, null, null,
                new FakeHarnessController(false));

        AiV2Models.PinnedRoute pinned = pinnedRoute("TREND_THEN_REASONS",
                "最近7天负面趋势和原因", true);
        AiRunContext ctx = new AiRunContext("req-partial", "owner", "s-partial",
                System.currentTimeMillis(), 20_000L, 25_000L, 6, 6, null);
        AiExecutionState state = new AiExecutionState(ctx);
        AiV2Models.EngineRequest req = new AiV2Models.EngineRequest(
                "req-partial", "owner", "s-partial", pinned.intent().question(),
                TO, "", "", FROM, TO, List.of(), pinned);

        AiV2Models.EngineAnswer ans = engine.answer(req, ctx, state);

        assertEquals("harness-partial", ans.provider());
        assertEquals("PARTIAL", ans.status());
        assertEquals(120L, ((Number) ans.metrics().get("T")).longValue());
        assertTrue(ans.missingData().stream().anyMatch(m -> m.contains("HARNESS_PARTIAL_DELIVERY")));
    }

    // ------------------------------------------------------------------ helpers

    /** 用确定性的工具调用替代原生 AgentScope 模型循环，覆盖 Harness 的分流与收口契约。 */
    private static final class FakeHarnessController extends HarnessRuntimeFactory {

        private final boolean finalize;

        FakeHarnessController() {
            this(true);
        }

        FakeHarnessController(boolean finalize) {
            super(null, null, new ObjectMapper());
            this.finalize = finalize;
        }

        @Override
        public boolean modelReady(AiRunContext ctx) {
            return true;
        }

        @Override
        public boolean runStage2Controller(String controllerPrompt,
                                           String userInput,
                                           AiV2Models.PinnedRoute route,
                                           RoutePlan plan,
                                           G3ToolSecurityMiddleware g3,
                                           V2L6Toolbox rawToolbox,
                                           OnDemandReportPort reportPort,
                                           ResultRegistry registry,
                                           AiRunContext ctx,
                                           AiExecutionState state,
                                           long timeoutMs) {
            if (plan.mode() == ExecutionMode.HARNESS) {
                rawToolbox.getTrend("day");
                rawToolbox.getNegativeReasons(5);
            } else {
                rawToolbox.summarizeMetrics();
            }
            if (finalize) {
                state.finalizeOnce(Map.of(
                        "answer", "已依据授权范围内的权威指标完成分析。",
                        "conclusion", "结论：指标与证据一致。",
                        "evidenceIds", List.copyOf(state.evidenceIds())));
            }
            return true;
        }
    }

    private static HarnessAnswerEngine buildEngine(MetricService metricService,
                                                   EvidenceService evidenceService,
                                                   AnalysisSnapshotStore snapshotStore,
                                                   OnDemandReportPort reportPort,
                                                   HarnessRuntimeFactory runtimeFactory) {
        MetricsProperties mp = new MetricsProperties();
        mp.setMinSample(20);
        mp.setMinDelta(2.0);
        mp.setCoverageThreshold(0.5);
        MetricPolicy policy = new MetricPolicy(mp);
        return new HarnessAnswerEngine(runtimeFactory, metricService, policy, evidenceService,
                new ConditionalTriggerGate(), snapshotStore, reportPort, null,
                new ObjectMapper(), 5000L, true, true);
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
                total, confirmed, negative, 0L, 0L, 10L, 1000L, QueryDataStatus.OK, List.of(), rv,
                "sdv-" + rv);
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
                new MetricModels.MetricValue(MetricContract.MetricId.UNCONFIRMED, 0.0, 0L,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, null, null, null),
                new MetricModels.MetricValue(MetricContract.MetricId.PSI, psi, null,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, positive, negative, null),
                new MetricModels.MetricValue(MetricContract.MetricId.RATIO_N_T, nt, null,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, negative, total, null),
                new MetricModels.MetricValue(MetricContract.MetricId.RATIO_N_C, nc, null,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, negative, confirmed, null),
                new MetricModels.MetricValue(MetricContract.MetricId.RATIO_P_C, pc, null,
                        com.xiaomi.eagle.metrics.MetricStatus.OK, positive, confirmed, null));
        List<MetricModels.DayPoint> points = List.of(
                new MetricModels.DayPoint(FROM, total, confirmed, negative));
        return new MetricModels.MetricComputation(
                new QueryContext("req-1", new QueryScope("ds:美妆:demo", List.of("SKU-1"), List.of(),
                        new QueryTimeRange(FROM.atStartOfDay(), TO.plusDays(1).atStartOfDay())),
                        MetricContract.VERSION, "metric-policy-v1",
                        new QueryBudget(92, 50, 4, 2, 1000, 500, "1m"),
                        new SearchView("eagle", "eagle", false, List.of(), List.of("eagle"), List.of()),
                        LocalDateTime.now()),
                snap,
                List.of(MetricContract.MetricId.T, MetricContract.MetricId.C, MetricContract.MetricId.N),
                values, points, List.of(), List.of(), List.of(), QueryDataStatus.OK, List.of());
    }

    private static EvidenceService mockEvidenceService() {
        EvidenceService svc = Mockito.mock(EvidenceService.class);
        when(svc.find(any(), any(), any())).thenReturn(
                new EvidenceService.EvidencePage(List.of(
                        new EvidenceService.EvidenceItem(1L, "official-1", 2L, "SKU-1",
                                "模拟商城A", "差评", -1, LocalDateTime.of(2026, 11, 20, 10, 0),
                                "物流太慢，体验不好", List.of(), List.of(59L))),
                        1L, 1, 5, QueryDataStatus.OK, List.of(), "rv-cur"));
        return svc;
    }
}
