package com.xiaomi.eagle.test.ai.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.ConditionalTriggerGate;
import com.xiaomi.eagle.ai.v2.spring.L6FactsAssembler;
import com.xiaomi.eagle.ai.v2.spring.V2L6Toolbox;
import com.xiaomi.eagle.ai.v2.spring.V2ToolSession;
import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricModels;
import com.xiaomi.eagle.metrics.MetricPolicy;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.metrics.MetricStatus;
import com.xiaomi.eagle.metrics.MetricsProperties;
import com.xiaomi.eagle.query.EvidenceService;
import com.xiaomi.eagle.query.QueryBudget;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryDataStatus;
import com.xiaomi.eagle.query.QueryProperties;
import com.xiaomi.eagle.query.QueryScope;
import com.xiaomi.eagle.query.QueryTimeRange;
import com.xiaomi.eagle.query.SearchView;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 阶段 III 验证：G3 7 个工具直连第六层 MetricService / MetricPolicy / EvidenceService，
 * T002 实时前置条件校验、同参缓存复用、以及 L6FactsAssembler 复用同一次聚合结果。
 */
class AiV2L6ToolboxAndConditionTest {

    private AiV2Models.PinnedRoute pinnedRoute(boolean conditional) {
        LocalDate start = LocalDate.of(2026, 11, 19);
        LocalDate end = LocalDate.of(2026, 11, 25);
        QueryProperties props = new QueryProperties();
        QueryScope scope = new QueryScope("ds:美妆:official", List.of("7002"), List.of(),
                new QueryTimeRange(start.atStartOfDay(), end.plusDays(1).atStartOfDay()));
        QueryContext qc = new QueryContext("req-l6", scope, MetricContract.VERSION, "policy-v1",
                QueryBudget.of(props),
                new SearchView("idx", "alias", true, List.of(), List.of("alias"), List.of()),
                LocalDateTime.now());
        AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent(
                "最近7天负面趋势，如果明显上涨再查质量问题",
                conditional ? "TREND_THEN_REASONS" : "NEGATIVE_REASON",
                "7002", null, "ds:美妆:official", start, end, conditional);
        return new AiV2Models.PinnedRoute("req-l6", intent, List.of("7002"), qc, "fp-1");
    }

    private MetricModels.MetricComputation computation(long total, long confirmed, long negative,
                                                      double ratioNC, List<MetricModels.TagBucket> tags) {
        MetricModels.MetricSnapshot snap = new MetricModels.MetricSnapshot(
                total, confirmed, negative, negative, 0, confirmed, null, QueryDataStatus.OK, List.of(), "rv-g3");
        long pos = Math.max(0, confirmed - negative);
        List<MetricModels.MetricValue> values = List.of(
                new MetricModels.MetricValue(MetricContract.MetricId.T, null, total, MetricStatus.OK, null, null, null),
                new MetricModels.MetricValue(MetricContract.MetricId.C, null, confirmed, MetricStatus.OK, null, null, null),
                new MetricModels.MetricValue(MetricContract.MetricId.N, null, negative, MetricStatus.OK, null, null, null),
                new MetricModels.MetricValue(MetricContract.MetricId.POSITIVE, null, pos, MetricStatus.OK, null, null, null),
                new MetricModels.MetricValue(MetricContract.MetricId.NEUTRAL, null, 0L, MetricStatus.ZERO, null, null, null),
                new MetricModels.MetricValue(MetricContract.MetricId.NEGATIVE, null, negative, MetricStatus.OK, null, null, null),
                new MetricModels.MetricValue(MetricContract.MetricId.UNCONFIRMED, null, total - confirmed, MetricStatus.ZERO, null, null, null),
                new MetricModels.MetricValue(MetricContract.MetricId.RATIO_N_T, ratioNC, null, MetricStatus.OK, negative, total, null),
                new MetricModels.MetricValue(MetricContract.MetricId.RATIO_N_C, ratioNC, null, MetricStatus.OK, negative, confirmed, null),
                new MetricModels.MetricValue(MetricContract.MetricId.RATIO_P_C, 100.0 - ratioNC, null, MetricStatus.OK, pos, confirmed, null),
                new MetricModels.MetricValue(MetricContract.MetricId.PSI, 20.0d, null, MetricStatus.OK, pos, negative, null)
        );
        return new MetricModels.MetricComputation(null, snap, MetricContract.defaults(), values,
                List.of(new MetricModels.DayPoint(LocalDate.of(2026, 11, 25), total, confirmed, negative)),
                List.of(), tags,
                List.of(new MetricModels.SkuBucket("7002", total, negative)),
                QueryDataStatus.OK, List.of());
    }

    @Test
    void t002BlocksBeforeT001AndBlocksWhenPolicyFalse() {
        MetricService metricService = Mockito.mock(MetricService.class);
        EvidenceService evidenceService = Mockito.mock(EvidenceService.class);
        MetricsProperties mp = new MetricsProperties();
        mp.setMinSample(20);
        mp.setCoverageThreshold(0.6);
        mp.setMinDelta(2.0);
        MetricPolicy policy = new MetricPolicy(mp);

        when(metricService.compute(any(), any())).thenReturn(computation(40, 40, 4, 10.0d, List.of()));
        when(metricService.previous(any(), any())).thenReturn(computation(40, 40, 4, 10.0d, List.of()));

        AiRunContext ctx = new AiRunContext("req-g3-1", "owner", "s-1",
                System.currentTimeMillis(), 20_000L, 25_000L, 4, 4, null);
        AiExecutionState state = new AiExecutionState(ctx);
        V2L6Toolbox toolbox = new V2L6Toolbox(new V2ToolSession(pinnedRoute(true), ctx, state, new ObjectMapper()),
                metricService, policy, evidenceService, new ConditionalTriggerGate());

        // 1. 未调 T001 直接申请 T002 -> 拦截 PRECONDITION_NOT_MET，不查 ES
        String pre = toolbox.getNegativeReasons(5);
        assertTrue(pre.contains("PRECONDITION_NOT_MET"));
        verify(evidenceService, never()).find(any(), any(), any());

        // 2. 调 T001（上升 0 个百分点 < 2.0 阈值）
        String trend = toolbox.getTrend("day");
        assertTrue(trend.contains("FALSE"));
        assertTrue(state.trendCompleted());

        // 3. 再申请 T002 -> 记录 NOT_TRIGGERED，不查 ES
        String reasons = toolbox.getNegativeReasons(5);
        assertTrue(reasons.contains("NOT_TRIGGERED"));
        assertEquals(AiV2Models.ConditionalOutcome.NOT_TRIGGERED,
                state.conditionals().get(0).verdict());
        verify(evidenceService, never()).find(any(), any(), any());
    }

    @Test
    void t002ExecutesWhenPolicyTrueAndReusesCacheAndL6FactsAssemblerDoesNotRequery() {
        MetricService metricService = Mockito.mock(MetricService.class);
        EvidenceService evidenceService = Mockito.mock(EvidenceService.class);
        MetricsProperties mp = new MetricsProperties();
        mp.setMinSample(20);
        mp.setCoverageThreshold(0.6);
        mp.setMinDelta(2.0);
        MetricPolicy policy = new MetricPolicy(mp);

        List<MetricModels.TagBucket> tags = List.of(
                new MetricModels.TagBucket(101L, "漏液", "包装/漏液", 25, 12));
        MetricModels.MetricComputation cur = computation(50, 50, 15, 30.0d, tags);
        MetricModels.MetricComputation prev = computation(50, 50, 5, 10.0d, List.of());
        when(metricService.compute(any(), any())).thenReturn(cur);
        when(metricService.previous(any(), any())).thenReturn(prev);
        when(evidenceService.find(any(), any(), any())).thenReturn(new EvidenceService.EvidencePage(
                List.of(new EvidenceService.EvidenceItem(9001L, "ok-1", 1L, "7002", "天猫",
                        "负面", -1, LocalDateTime.now(), "瓶口漏液严重", List.of(), List.of(101L))),
                1L, 1, 5, QueryDataStatus.OK, List.of(), "rv-g3"));

        AiRunContext ctx = new AiRunContext("req-g3-2", "owner", "s-1",
                System.currentTimeMillis(), 20_000L, 25_000L, 5, 4, null);
        AiExecutionState state = new AiExecutionState(ctx);
        AiV2Models.PinnedRoute route = pinnedRoute(true);
        V2L6Toolbox toolbox = new V2L6Toolbox(new V2ToolSession(route, ctx, state, new ObjectMapper()),
                metricService, policy, evidenceService, new ConditionalTriggerGate());

        assertTrue(toolbox.getTrend("day").contains("TRUE"));
        String reasons = toolbox.getNegativeReasons(5);
        assertTrue(reasons.contains("TRIGGERED"));
        assertTrue(reasons.contains("漏液"));
        assertTrue(state.evidenceIds().contains("9001"));

        // reviewDetail 只允许查已检索出的证据 ID
        assertTrue(toolbox.reviewDetail("99999").contains("REVIEW_OUT_OF_SCOPE"));
        assertTrue(toolbox.reviewDetail("9001").contains("瓶口漏液严重"));

        // 同参数再次调用 summarizeMetrics / getTrend：命中请求内缓存，不再新增 ES compute 调用
        int callsBeforeCache = Mockito.mockingDetails(metricService).getInvocations().size();
        toolbox.getTrend("day");
        int callsAfterCache = Mockito.mockingDetails(metricService).getInvocations().size();
        assertEquals(callsBeforeCache, callsAfterCache, "同参数重调应复用请求内缓存，不重查 ES");

        // L6FactsAssembler 复用 state.primaryComputation() 和 state.conditionals()，不再重复调 compute/previous
        L6FactsAssembler assembler = new L6FactsAssembler(metricService, policy, new ConditionalTriggerGate());
        AiV2Models.EngineAnswer fakeAnswer = new AiV2Models.EngineAnswer(
                AiV2Models.NarrativeDraft.of("30% 负面", "v2-react-l6"), "v2-react-l6", "OK",
                Map.of(), state.executedTasks(), state.evidenceIds(), state.trustedMetrics(),
                state.chartSeries(), com.xiaomi.eagle.ai.v2.AnswerGate.allowedOf(50, 15, 30),
                state.conditionals(), List.of(), route.metricContractVersion(), "rv-g3", null,
                route.startDate(), route.endDate());
        AiV2Models.TrustedFacts facts = assembler.assemble(route, fakeAnswer, state, ctx);

        assertEquals(callsAfterCache, Mockito.mockingDetails(metricService).getInvocations().size(),
                "L6FactsAssembler 应复用 G3 同一份 MetricComputation，不重复查询 ES");
        assertEquals(50L, facts.metrics().get("T"));
        assertFalse(facts.missingData().contains(com.xiaomi.eagle.ai.v2.AnswerGate.ENGINE_SCOPE_STALE));
        verify(metricService, times(1)).previous(any(), any());
    }
}
