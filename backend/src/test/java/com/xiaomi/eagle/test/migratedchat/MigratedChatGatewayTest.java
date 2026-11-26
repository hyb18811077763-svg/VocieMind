package com.xiaomi.eagle.test.migratedchat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiDemoModels;
import com.xiaomi.eagle.ai.AiEvidenceAssembler;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.migratedchat.MigratedAnalysisService;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatAgent;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatGateway;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatProperties;
import com.xiaomi.eagle.ai.migratedchat.MigratedConditionEvaluator;
import com.xiaomi.eagle.ai.migratedchat.MigratedClarificationService;
import com.xiaomi.eagle.ai.migratedchat.MigratedResultGateService;
import com.xiaomi.eagle.ai.migratedchat.MigratedRoutePlanBuilder;
import com.xiaomi.eagle.ai.migratedchat.MigratedRouter;
import com.xiaomi.eagle.ai.migratedchat.MigratedToolGate;
import com.xiaomi.eagle.ai.migratedchat.MigratedToolResultStore;
import com.xiaomi.eagle.ai.migratedchat.MigratedToolSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 网关编排：开关、回落、成功组装三条主路径。
 *
 * <p>「回落」是迁移最关键的承诺——开关关、模型没配、问法不支持时都必须返回空，
 * 让控制器走原引擎。这里用 mock 把这条路钉死，避免以后有人「顺手」在网关里
 * 造一个兜底答案，把两条链路的回答风格混在一起。
 */
class MigratedChatGatewayTest {

    private MigratedChatProperties properties;
    private MigratedChatAgent agent;
    private MigratedRouter router;
    private MigratedRoutePlanBuilder planBuilder;
    private MigratedClarificationService clarification;
    private MigratedAnalysisService analysisService;
    private AiEvidenceAssembler evidenceAssembler;
    private MigratedChatGateway gateway;

    private MigratedChatModels.RoutePlan plan() {
        MigratedChatModels.QueryScope scope = new MigratedChatModels.QueryScope(
                "演示护肤精华A", "演示护肤精华A", 1L, "护肤精华", 1L, null, -1,
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 7), null, null, "day");
        return new MigratedChatModels.RoutePlan("plan-1", "session-1", "req-1",
                MigratedChatModels.Template.STAT_SUMMARY, scope, List.of(), List.of(),
                Set.of(MigratedChatModels.ToolName.SUMMARIZE_METRICS, MigratedChatModels.ToolName.FINALIZE_ANSWER),
                Set.of("metrics"), new MigratedChatModels.ToolBudget(4, 6, 4000L, 16000L), Map.of(), "v1");
    }

    private static Map<String, Object> metrics() {
        Map<String, Object> metrics = new java.util.LinkedHashMap<>();
        metrics.put("totalComments", 100L);
        metrics.put("badCount", 12L);
        metrics.put("badRate", 12.0d);
        metrics.put("psi", 8.0d);
        return metrics;
    }

    private MigratedToolSession session(MigratedChatModels.RoutePlan plan) {
        AiRunContext ctx = new AiRunContext("req-1", "owner", "session-1", System.currentTimeMillis(),
                20000L, 6, 4, event -> {
        });
        MigratedChatProperties props = new MigratedChatProperties();
        MigratedToolSession session = new MigratedToolSession(plan, ctx,
                new MigratedToolGate(props), new MigratedToolResultStore(),
                new ObjectMapper(), props, new MigratedConditionEvaluator(props));
        session.store().putMetrics(metrics(), Map.of("totalComments", 100L));
        session.store().finalize(Map.of("answer", "本期评论 100 条，差评率 12.00%。",
                "key_findings", List.of("差评集中在包装"), "limitations", List.of(),
                "evidence_review_ids", List.of(), "status", "OK"));
        return session;
    }

    @BeforeEach
    void setUp() {
        properties = new MigratedChatProperties();
        properties.setEnabled(true);
        agent = mock(MigratedChatAgent.class);
        router = mock(MigratedRouter.class);
        planBuilder = mock(MigratedRoutePlanBuilder.class);
        clarification = mock(MigratedClarificationService.class);
        analysisService = mock(MigratedAnalysisService.class);
        evidenceAssembler = mock(AiEvidenceAssembler.class);
        gateway = new MigratedChatGateway(properties, agent, router, planBuilder, clarification,
                analysisService, new MigratedResultGateService(), evidenceAssembler);
        when(agent.ready()).thenReturn(true);
        when(clarification.pending(anyString())).thenReturn(Optional.empty());
        when(evidenceAssembler.build(anyString(), any(), any(), any(), any(), any(), any()))
                .thenReturn(AiDemoModels.EvidenceBlock.builder().build());
    }

    private AiRunContext ctx() {
        return new AiRunContext("req-1", "owner", "session-1", System.currentTimeMillis(),
                20000L, 6, 4, event -> {
        });
    }

    @Test
    void returnsEmptyWhenSwitchOff() {
        properties.setEnabled(false);
        assertTrue(gateway.execute("最近7天差评率是多少", null, null, "", ctx(), "session-1").isEmpty());
    }

    @Test
    void returnsEmptyWhenModelNotConfigured() {
        when(agent.ready()).thenReturn(false);
        assertTrue(gateway.execute("最近7天差评率是多少", null, null, "", ctx(), "session-1").isEmpty());
    }

    @Test
    void returnsEmptyForUnsupportedQuestion() {
        when(router.route(anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(new MigratedChatModels.RouteDraft(MigratedChatModels.Intent.NEW_QUESTION,
                        MigratedChatModels.Template.UNKNOWN, Map.of(), List.of(), null, 0.1d));
        assertTrue(gateway.execute("帮我写一首诗", null, null, "", ctx(), "session-1").isEmpty());
    }

    @Test
    void returnsClarificationWithoutCallingTools() {
        when(router.route(anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(new MigratedChatModels.RouteDraft(MigratedChatModels.Intent.NEW_QUESTION,
                        MigratedChatModels.Template.COMPARISON, Map.of("days", 7), List.of("product"),
                        "要看哪个商品？", 0.6d));
        when(planBuilder.build(any(), any(), anyString(), anyString(), anyString(), any(), any(), any(), any()))
                .thenReturn(new MigratedRoutePlanBuilder.Outcome(null, "要看哪个商品？"));
        Map<String, Object> encoded = new java.util.LinkedHashMap<>();
        encoded.put("kind", MigratedChatModels.PendingDraft.KIND);
        when(clarification.encode(any(), anyString(), any())).thenReturn(encoded);

        AiDemoModels.NlResponse response = gateway.execute("最近7天差评率比前7天高吗", null, null, "", ctx(),
                "session-1").orElseThrow();

        assertEquals("NEED_CLARIFICATION", response.getStatus());
        assertEquals("要看哪个商品？", response.getHeadline());
        assertTrue(response.getPendingRoute() != null);
    }

    @Test
    void assemblesResponseFromVerifiedFacts() {
        MigratedChatModels.RoutePlan plan = plan();
        when(router.route(anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(new MigratedChatModels.RouteDraft(MigratedChatModels.Intent.NEW_QUESTION,
                        MigratedChatModels.Template.STAT_SUMMARY,
                        Map.of("product", "演示护肤精华A", "days", 7), List.of(), null, 0.9d));
        when(planBuilder.build(any(), any(), anyString(), anyString(), anyString(), any(), any(), any(), any()))
                .thenReturn(new MigratedRoutePlanBuilder.Outcome(plan, null));
        MigratedToolSession session = session(plan);
        when(analysisService.analyze(any(), anyString(), anyString(), any()))
                .thenReturn(new MigratedAnalysisService.Outcome(session, new MigratedChatModels.AnalysisResult(
                        MigratedChatModels.Status.OK, metrics(),
                        new java.util.LinkedHashMap<String, Object>(), List.of(), List.of(), List.of(),
                        List.of(), List.of(), "", "test")));

        AiDemoModels.NlResponse response = gateway.execute("演示护肤精华A最近7天差评率是多少", null, null,
                "", ctx(), "session-1").orElseThrow();

        assertEquals("OK", response.getStatus());
        assertEquals("migrated-chat", response.getProvider());
        assertEquals("本期评论 100 条，差评率 12.00%。", response.getAnswerText());
        assertEquals("high", response.getRiskLevel());
        assertEquals(100L, ((Number) response.getMetrics().get("totalComments")).longValue());
        assertFalse(response.getEvidencePoints().isEmpty());
        assertEquals("演示护肤精华A", response.getSkuName());
        assertTrue(response.getWindowStart().startsWith("2026-11-01"));
    }

    @Test
    void fallsBackWhenAnalysisFailsWithoutFacts() {
        MigratedChatModels.RoutePlan plan = plan();
        when(router.route(anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(new MigratedChatModels.RouteDraft(MigratedChatModels.Intent.NEW_QUESTION,
                        MigratedChatModels.Template.STAT_SUMMARY, Map.of(), List.of(), null, 0.9d));
        when(planBuilder.build(any(), any(), anyString(), anyString(), anyString(), any(), any(), any(), any()))
                .thenReturn(new MigratedRoutePlanBuilder.Outcome(plan, null));
        when(analysisService.analyze(any(), anyString(), anyString(), any()))
                .thenReturn(new MigratedAnalysisService.Outcome(session(plan),
                        new MigratedChatModels.AnalysisResult(MigratedChatModels.Status.FAILED, Map.of(),
                                Map.of(), List.of(), List.of(), List.of(), List.of(), List.of(), "", "test")));

        assertTrue(gateway.execute("演示护肤精华A最近7天差评率是多少", null, null, "", ctx(), "session-1").isEmpty());
    }
}
