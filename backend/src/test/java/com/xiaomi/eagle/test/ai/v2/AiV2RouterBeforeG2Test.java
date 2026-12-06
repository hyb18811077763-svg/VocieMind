package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatAgent;
import com.xiaomi.eagle.ai.v2.AiExecutionKernel;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiRequestRecord;
import com.xiaomi.eagle.ai.v2.AiRequestService;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.AiV2Router;
import com.xiaomi.eagle.ai.v2.AnswerGate;
import com.xiaomi.eagle.ai.v2.spring.V2RouterAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 阶段 I & II 验证：路由在 G2 之前运行、结构化入口旁路、自然语言补参 / 新问题作废 / 取消 / 追问上限。
 */
class AiV2RouterBeforeG2Test {

    private final List<AiV2Harness> harnesses = new ArrayList<>();

    @AfterEach
    void tearDown() {
        harnesses.forEach(AiV2Harness::shutdown);
    }

    @Test
    void structuredInputBypassesRouterModelWithZeroModelCalls() {
        MigratedChatAgent mockAgent = Mockito.mock(MigratedChatAgent.class);
        Mockito.when(mockAgent.ready()).thenReturn(true);
        V2RouterAgent router = new V2RouterAgent(mockAgent, 4000L);

        AiV2Models.RouteIntent structured = new AiV2Models.RouteIntent(
                "查看趋势", "TREND", "SKU-1", null, "demo",
                LocalDate.of(2026, 11, 18), LocalDate.of(2026, 11, 24), false, List.of(), true);
        AiRunContext ctx = new AiRunContext("req-struct", "owner", "s-1",
                System.currentTimeMillis(), 20_000L, 25_000L, 3, 4, null);
        AiExecutionState state = new AiExecutionState(ctx);

        AiV2Models.RouteProposal proposal = router.route("查看趋势", "", structured, null, ctx, state);

        assertEquals("STRUCTURED", proposal.source());
        assertEquals("TREND", proposal.task());
        assertEquals("SKU-1", proposal.candidateSku());
        verify(mockAgent, never()).callJson(anyString(), anyString(), anyString(), any(), anyLong());
    }

    @Test
    void routerRunsBeforeG2AndForwardsPinnedRouteIntoEngine() {
        AtomicBoolean engineSawPinnedConditional = new AtomicBoolean(false);
        AiV2Harness base = new AiV2Harness();
        harnesses.add(base);
        AiV2Router router = new V2RouterAgent(null, 4000L);
        AiRequestService service = new AiRequestService(base.store, base.journal, base.sessionGate, base.routeGate,
                base.drafts, base.pinner, base.sink, base.registry, Instant::now, true);
        com.xiaomi.eagle.ai.v2.AiAnswerEngine spyEngine = (req, ctx, st) -> {
            if (req.pinnedRoute() != null && req.pinnedRoute().intent() != null
                    && "TREND_THEN_REASONS".equals(req.pinnedRoute().intent().task())
                    && req.pinnedRoute().intent().conditional()) {
                engineSawPinnedConditional.set(true);
            }
            return base.engine.answer(req, ctx, st);
        };
        AiExecutionKernel kernel = new AiExecutionKernel(base.store, base.journal, base.sink, spyEngine, base.facts,
                base.routeGate, new AnswerGate(), base.drafts, base.pinner, base.registry, Instant::now,
                Duration.ofMinutes(15), 1, router, null, 3);
        var executor = new com.xiaomi.eagle.ai.v2.AiRequestExecutor(
                base.store, kernel, base.journal, base.sessionGate, base.workers);
        service.setDispatcher(executor::run);

        service.submit(AiV2Harness.OWNER, new AiV2Models.SubmitCommand(
                "s-route-1", "req-route-001", "最近7天负面趋势，如果明显上涨再查质量问题",
                "zh-CN", AiV2Harness.BUSINESS_DATE, "SKU-1", null, "", null, null));

        assertTrue(engineSawPinnedConditional.get(), "路由必须在 G2 前识别出条件任务并随 PinnedRoute 传给 G3");
        List<String> events = AiV2Harness.events(base.journal,
                service.require(AiV2Harness.OWNER, "req-route-001").getId());
        assertTrue(events.indexOf("route_started") >= 0);
        assertTrue(events.indexOf("route_resolved") > events.indexOf("route_started"),
                "必须先 route_started 再 route_resolved");
    }

    @Test
    void naturalLanguageSupplementNewQuestionAndCancelWithDraftStore() {
        AiV2Harness base = new AiV2Harness();
        harnesses.add(base);
        AiV2Router router = new V2RouterAgent(null, 4000L);
        AiRequestService service = new AiRequestService(base.store, base.journal, base.sessionGate, base.routeGate,
                base.drafts, base.pinner, base.sink, base.registry, Instant::now, true);
        AiExecutionKernel kernel = new AiExecutionKernel(base.store, base.journal, base.sink, base.engine, base.facts,
                base.routeGate, new AnswerGate(), base.drafts, base.pinner, base.registry, Instant::now,
                Duration.ofMinutes(15), 1, router, null, 2);
        var executor = new com.xiaomi.eagle.ai.v2.AiRequestExecutor(
                base.store, kernel, base.journal, base.sessionGate, base.workers);
        service.setDispatcher(executor::run);

        // 1. 首轮未知商品 -> 生成草案并结束本轮
        service.submit(AiV2Harness.OWNER, new AiV2Models.SubmitCommand(
                "s-sup", "req-sup-001", "帮我看看 NOPE 怎么样", "zh-CN", AiV2Harness.BUSINESS_DATE,
                "NOPE", null, "", null, null));
        assertTrue(base.drafts.peek("s-sup").isPresent());
        assertEquals("NEEDS_CLARIFICATION", service.require(AiV2Harness.OWNER, "req-sup-001").getReason());

        // 2. 不传 draftId，直接自然语言回复候选 SKU-1 -> 路由识别为 SUPPLEMENT 并原子领取
        service.submit(AiV2Harness.OWNER, new AiV2Models.SubmitCommand(
                "s-sup", "req-sup-002", "SKU-1", "zh-CN", AiV2Harness.BUSINESS_DATE,
                null, null, "", null, null));
        AiRequestRecord supRec = service.require(AiV2Harness.OWNER, "req-sup-002");
        assertEquals("SUCCEEDED", supRec.getStatus());
        assertFalse(base.drafts.peek("s-sup").isPresent(), "补参成功后草案应被原子消费");

        // 3. 再次缺参，用户回复「取消」-> 清草案并正常结束
        service.submit(AiV2Harness.OWNER, new AiV2Models.SubmitCommand(
                "s-sup", "req-sup-003", "查一下 NOPE", "zh-CN", AiV2Harness.BUSINESS_DATE,
                "NOPE", null, "", null, null));
        assertTrue(base.drafts.peek("s-sup").isPresent());
        service.submit(AiV2Harness.OWNER, new AiV2Models.SubmitCommand(
                "s-sup", "req-sup-004", "取消", "zh-CN", AiV2Harness.BUSINESS_DATE,
                null, null, "", null, null));
        assertFalse(base.drafts.peek("s-sup").isPresent(), "取消后旧草案必须被清理");
        assertEquals("ROUTE_CANCELLED", service.require(AiV2Harness.OWNER, "req-sup-004").getReason());
    }

    @Test
    void newQuestionDiscardsPreviousDraft() {
        AiV2Harness base = new AiV2Harness();
        harnesses.add(base);
        AiV2Router router = new V2RouterAgent(null, 4000L);
        AiRequestService service = new AiRequestService(base.store, base.journal, base.sessionGate, base.routeGate,
                base.drafts, base.pinner, base.sink, base.registry, Instant::now, true);
        AiExecutionKernel kernel = new AiExecutionKernel(base.store, base.journal, base.sink, base.engine, base.facts,
                base.routeGate, new AnswerGate(), base.drafts, base.pinner, base.registry, Instant::now,
                Duration.ofMinutes(15), 1, router, null, 3);
        var executor = new com.xiaomi.eagle.ai.v2.AiRequestExecutor(
                base.store, kernel, base.journal, base.sessionGate, base.workers);
        service.setDispatcher(executor::run);

        service.submit(AiV2Harness.OWNER, new AiV2Models.SubmitCommand(
                "s-new", "req-new-001", "查一下 NOPE", "zh-CN", AiV2Harness.BUSINESS_DATE,
                "NOPE", null, "", null, null));
        assertTrue(base.drafts.peek("s-new").isPresent());

        service.submit(AiV2Harness.OWNER, new AiV2Models.SubmitCommand(
                "s-new", "req-new-002", "算了换成帮我看一下 SKU-2 最近7天的差评趋势", "zh-CN",
                AiV2Harness.BUSINESS_DATE, "SKU-2", null, "", null, null));
        assertFalse(base.drafts.peek("s-new").isPresent(), "提出新问题必须作废旧草案");
        assertEquals("SUCCEEDED", service.require(AiV2Harness.OWNER, "req-new-002").getStatus());
    }

    @Test
    void clarificationFollowUpsAreBoundedByMaxRounds() {
        AiV2Harness base = new AiV2Harness();
        harnesses.add(base);
        AiV2Router alwaysSupplement = (q, h, b, p, c, s) -> new AiV2Models.RouteProposal(
                p == null ? AiV2Models.RouteProposal.Action.NEW_QUESTION : AiV2Models.RouteProposal.Action.SUPPLEMENT,
                "OVERVIEW", false, "NOPE", null, null, null, null, null, List.of("sku"), null, "TEST");
        AiRequestService service = new AiRequestService(base.store, base.journal, base.sessionGate, base.routeGate,
                base.drafts, base.pinner, base.sink, base.registry, Instant::now, true);
        AiExecutionKernel kernel = new AiExecutionKernel(base.store, base.journal, base.sink, base.engine, base.facts,
                base.routeGate, new AnswerGate(), base.drafts, base.pinner, base.registry, Instant::now,
                Duration.ofMinutes(15), 1, alwaysSupplement, null, 1);
        var executor = new com.xiaomi.eagle.ai.v2.AiRequestExecutor(
                base.store, kernel, base.journal, base.sessionGate, base.workers);
        service.setDispatcher(executor::run);

        // 第 1 次追问（followUps 0 -> 1）
        service.submit(AiV2Harness.OWNER, new AiV2Models.SubmitCommand(
                "s-cap", "req-cap-001", "查 NOPE", "zh-CN", AiV2Harness.BUSINESS_DATE,
                "NOPE", null, "", null, null));
        assertNotNull(base.drafts.peek("s-cap").orElse(null));

        // 第 2 次仍缺参，超过 maxClarificationRounds=1 -> 终止追问并清草案
        service.submit(AiV2Harness.OWNER, new AiV2Models.SubmitCommand(
                "s-cap", "req-cap-002", "还是 NOPE", "zh-CN", AiV2Harness.BUSINESS_DATE,
                null, null, "", null, null));
        AiRequestRecord second = service.require(AiV2Harness.OWNER, "req-cap-002");
        assertEquals("FAILED", second.getStatus());
        assertEquals("CLARIFICATION_LIMIT_EXCEEDED", second.getErrorCode());
        assertFalse(base.drafts.peek("s-cap").isPresent());
    }

    @Test
    void llmRouteProposalWithNullDaysDoesNotAutoUnboxNpe() throws Exception {
        MigratedChatAgent mockAgent = Mockito.mock(MigratedChatAgent.class);
        Mockito.when(mockAgent.ready()).thenReturn(true);
        com.fasterxml.jackson.databind.JsonNode json = new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
                {"action":"NEW_QUESTION","task":"OVERVIEW","conditional":false,"candidateSku":"SKU-1","days":null}
                """);
        Mockito.when(mockAgent.callJson(anyString(), anyString(), anyString(), any(), anyLong())).thenReturn(json);

        V2RouterAgent router = new V2RouterAgent(mockAgent, 4000L);
        AiRunContext ctx = new AiRunContext("req-null-days", "owner", "s-null-days",
                System.currentTimeMillis(), 20_000L, 25_000L, 3, 4, null);
        AiExecutionState state = new AiExecutionState(ctx);

        AiV2Models.RouteProposal proposal = router.route("帮我看下精华A的整体表现", "", null, null, ctx, state);

        assertEquals("LLM", proposal.source());
        assertEquals("SKU-1", proposal.candidateSku());
        assertEquals(null, proposal.days());
    }
}
