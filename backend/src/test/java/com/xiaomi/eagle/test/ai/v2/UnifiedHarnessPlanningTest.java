package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.harness.ExecutionBudget;
import com.xiaomi.eagle.ai.v2.harness.ExecutionMode;
import com.xiaomi.eagle.ai.v2.harness.HarnessRouteDraftAgent;
import com.xiaomi.eagle.ai.v2.harness.HarnessRuntimeFactory;
import com.xiaomi.eagle.ai.v2.harness.ExpertRole;
import com.xiaomi.eagle.ai.v2.harness.RoutePlan;
import com.xiaomi.eagle.ai.v2.harness.RoutePlanPlanner;
import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.query.QueryBudget;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryScope;
import com.xiaomi.eagle.query.QueryTimeRange;
import com.xiaomi.eagle.query.SearchView;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0 编排验收：Java 只判定确定性 T1，其余统一 HARNESS；历史 T2/T3 标签只作读取兼容。
 */
class UnifiedHarnessPlanningTest {

    private static final LocalDate FROM = LocalDate.of(2026, 11, 18);
    private static final LocalDate TO = LocalDate.of(2026, 11, 24);

    @Test
    void deterministicDirectStaysT1() {
        RoutePlan plan = RoutePlanPlanner.plan(pinned("OVERVIEW", "7001 最近7天差评率是多少？"),
                budget(), false);
        assertEquals(ExecutionMode.T1_DIRECT, plan.mode());
        assertEquals(1, plan.allowedExperts().size());
        assertTrue(plan.allowsExpert(ExpertRole.DATA_AGENT));
        assertFalse(plan.writeAuthorized());
    }

    @Test
    void analysisQuestionsGoToUnifiedHarness() {
        for (String question : List.of(
                "差评为什么涨了",
                "最近7天负面趋势如何",
                "帮我看下负面原话和诉求",
                "对比上周风险",
                "商品排行怎么样")) {
            RoutePlan plan = RoutePlanPlanner.plan(pinned("OVERVIEW", question), budget(), false);
            assertEquals(ExecutionMode.HARNESS, plan.mode(), () -> "question=" + question);
            assertTrue(plan.allowsExpert(ExpertRole.DATA_AGENT));
            assertTrue(plan.allowsExpert(ExpertRole.EVIDENCE_AGENT));
            assertTrue(plan.allowsExpert(ExpertRole.INSPECTION_AGENT));
            assertTrue(plan.allowedTools().contains("finalize_answer"));
        }
    }

    @Test
    void missingParamsNeverBecomeDirect() {
        AiV2Models.PinnedRoute noSku = new AiV2Models.PinnedRoute("r-1",
                new AiV2Models.RouteIntent("查一下概览", "OVERVIEW", null, null, "ds:美妆:demo",
                        FROM, TO, false, List.of(), true),
                List.of(), context(), "fp-1");
        assertEquals(ExecutionMode.HARNESS, RoutePlanPlanner.plan(noSku, budget(), false).mode());

        RoutePlan report = RoutePlanPlanner.plan(pinned("OVERVIEW", "生成日报"), budget(), true);
        assertEquals(ExecutionMode.HARNESS, report.mode());
        assertTrue(report.onDemandReportIntent());
        assertTrue(report.allowsExpert(ExpertRole.ACTION_AGENT));
        assertFalse(report.writeAuthorized(), "报告写入权限只能在 G4 验收后由 G2 追加");
    }

    @Test
    void legacyPlanningCanBeRestoredBySwitchOnlyForRollback() {
        assertEquals(ExecutionMode.T2_SINGLE_EXPERT,
                RoutePlanPlanner.plan(pinned("NEGATIVE_REASON", "差评原因"), budget(), false, true).mode());
        assertEquals(ExecutionMode.T3_MULTI_EXPERT,
                RoutePlanPlanner.plan(pinned("TREND_THEN_REASONS", "差评为什么涨了"), budget(), false, true).mode());
        // 默认仍走统一 Harness。
        assertEquals(ExecutionMode.HARNESS,
                RoutePlanPlanner.plan(pinned("NEGATIVE_REASON", "差评原因"), budget(), false, false).mode());
    }

    @Test
    void explicitT1SkipsStageOneModel() {
        CountingFactory factory = new CountingFactory();
        HarnessRouteDraftAgent agent = new HarnessRouteDraftAgent(factory, 1000);
        AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent(
                "7001 最近7天差评率是多少", "OVERVIEW", "7001", null, "ds:美妆:demo",
                FROM, TO, false, List.of(), true);
        com.xiaomi.eagle.ai.agentscope.AiRunContext ctx = new com.xiaomi.eagle.ai.agentscope.AiRunContext(
                "r-t1", "owner", "s-t1", System.currentTimeMillis(), 20_000L, 25_000L, 4, 4, null);
        var proposal = agent.route(intent.question(), history(), intent, null, ctx,
                new com.xiaomi.eagle.ai.v2.AiExecutionState(ctx));
        assertEquals(0, factory.calls, "显式 SKU+日期+指标问题不得调用阶段一模型");
        assertEquals("HARNESS_DRAFT_T1_FAST", proposal.source());
        assertEquals("OVERVIEW", proposal.task());
    }

    @Test
    void analysisQuestionStillUsesStageOneModel() {
        CountingFactory factory = new CountingFactory();
        HarnessRouteDraftAgent agent = new HarnessRouteDraftAgent(factory, 1000);
        AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent(
                "7001 最近7天差评为什么涨了", "OVERVIEW", "7001", null, "ds:美妆:demo",
                FROM, TO, false, List.of(), true);
        com.xiaomi.eagle.ai.agentscope.AiRunContext ctx = new com.xiaomi.eagle.ai.agentscope.AiRunContext(
                "r-t2", "owner", "s-t2", System.currentTimeMillis(), 20_000L, 25_000L, 4, 4, null);
        agent.route(intent.question(), history(), intent, null, ctx,
                new com.xiaomi.eagle.ai.v2.AiExecutionState(ctx));
        assertEquals(1, factory.calls, "需要推理的问题仍走阶段一模型");
    }

    private static String history() {
        return "[当前请求] x";
    }

    private static final class CountingFactory extends HarnessRuntimeFactory {
        private int calls;

        CountingFactory() {
            super(null, null, new ObjectMapper());
        }

        @Override
        public boolean modelReady(com.xiaomi.eagle.ai.agentscope.AiRunContext ctx) {
            return true;
        }

        @Override
        public JsonNode callStage1Draft(String systemPrompt, String userInput,
                                        com.xiaomi.eagle.ai.agentscope.AiRunContext ctx,
                                        com.xiaomi.eagle.ai.v2.AiExecutionState state, long timeoutMs) {
            calls++;
            return null;
        }
    }

    @Test
    void budgetReserveLeavesRoomForEvidenceAndSummary() {
        com.xiaomi.eagle.ai.agentscope.AiRunContext ctx = new com.xiaomi.eagle.ai.agentscope.AiRunContext(
                "r-budget", "owner", "s-budget", System.currentTimeMillis(), 20_000L, 25_000L, 3, 4, null);
        com.xiaomi.eagle.ai.v2.harness.ExecutionBudget budget =
                new com.xiaomi.eagle.ai.v2.harness.ExecutionBudget(ctx, 2, 3, 1, 1);
        assertFalse(budget.toolBudgetAtReserve());
        assertFalse(budget.modelBudgetAtReserve());

        ctx.tryStartToolCall();
        ctx.tryStartToolCall();
        ctx.tryStartModelCall();
        ctx.tryStartModelCall();
        ctx.tryStartModelCall();
        assertTrue(budget.toolBudgetAtReserve(), "剩余 1 次工具额度应保留给证据/收口");
        assertTrue(budget.modelBudgetAtReserve(), "剩余 1 次模型额度应保留给最终汇总");
    }

    @Test
    void historicalModesRemainReadableAndRouteToHarness() {
        // 旧记录反序列化仍得到枚举值，且执行路径统一进入 Harness。
        assertEquals(ExecutionMode.T2_SINGLE_EXPERT, ExecutionMode.valueOf("T2_SINGLE_EXPERT"));
        assertEquals(ExecutionMode.T3_MULTI_EXPERT, ExecutionMode.valueOf("T3_MULTI_EXPERT"));
        assertTrue(ExecutionMode.T2_SINGLE_EXPERT.isHarness());
        assertTrue(ExecutionMode.T3_MULTI_EXPERT.isHarness());
        assertTrue(ExecutionMode.HARNESS.isHarness());
        assertFalse(ExecutionMode.T1_DIRECT.isHarness());
    }

    private static ExecutionBudget budget() {
        AiRunContext ctx = new AiRunContext("r-1", "owner", "s-1",
                System.currentTimeMillis(), 20_000L, 25_000L, 8, 8, null);
        return new ExecutionBudget(ctx, 2, 3);
    }

    private static AiV2Models.PinnedRoute pinned(String task, String question) {
        AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent(
                question, task, "7001", null, "ds:美妆:demo", FROM, TO, false, List.of(), true);
        return new AiV2Models.PinnedRoute("r-1", intent, List.of("7001"), context(), "fp-1");
    }

    private static QueryContext context() {
        QueryScope scope = new QueryScope("ds:美妆:demo", List.of("7001"), List.of(),
                new QueryTimeRange(FROM.atStartOfDay(), TO.plusDays(1).atStartOfDay()));
        return new QueryContext("r-1", scope, MetricContract.VERSION, "metric-policy-v1",
                new QueryBudget(92, 50, 4, 2, 1000, 500, "1m"),
                new SearchView("eagle", "eagle", false, List.of(), List.of("eagle"), List.of()),
                LocalDateTime.now());
    }
}
