package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiRouteDraftStore;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.ConditionalTriggerGate;
import com.xiaomi.eagle.ai.v2.DegradingRouteDraftStore;
import com.xiaomi.eagle.ai.v2.InMemoryAiRouteDraftStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * G3/G4 与配置快照：预算、取消、deadline、T002 三态、降级存储、文字纠正。
 */
class AiV2GatesTest {

    private final List<AiV2Harness> harnesses = new ArrayList<>();
    private final ConditionalTriggerGate gate = new ConditionalTriggerGate();

    private AiV2Harness harness() {
        AiV2Harness harness = new AiV2Harness();
        harness.service.setDispatcher(harness.executor::run);
        harnesses.add(harness);
        return harness;
    }

    @AfterEach
    void tearDown() {
        harnesses.forEach(AiV2Harness::shutdown);
    }

    private AiExecutionState state(int maxTools, long requestBudgetMs, long startedAgoMs) {
        AiRunContext context = new AiRunContext("req", "owner", "session",
                System.currentTimeMillis() - startedAgoMs, 5_000L, requestBudgetMs, maxTools, 4, null);
        return new AiExecutionState(context);
    }

    @Test
    void conditionalGateKeepsThreeDistinctStates() {
        AiV2Models.ConditionalOutcome triggered = gate.decide("T002", ConditionalTriggerGate.Truth.TRUE,
                "policy-1", List.of("环比上升 30%"), state(3, 20_000, 0), "view");
        assertEquals(AiV2Models.ConditionalOutcome.TRIGGERED, triggered.verdict());

        AiV2Models.ConditionalOutcome notTriggered = gate.decide("T002", ConditionalTriggerGate.Truth.FALSE,
                "policy-1", List.of("未达阈值"), state(3, 20_000, 0), "view");
        assertEquals(AiV2Models.ConditionalOutcome.NOT_TRIGGERED, notTriggered.verdict());

        AiV2Models.ConditionalOutcome undetermined = gate.decide("T002",
                ConditionalTriggerGate.Truth.UNDETERMINED, "policy-1", List.of("样本不足"),
                state(3, 20_000, 0), "view");
        assertEquals(AiV2Models.ConditionalOutcome.UNDETERMINED, undetermined.verdict());
        assertTrue(undetermined.reason().contains("样本不足"));
    }

    @Test
    void trueVerdictWithoutBudgetIsNotTriggeredNotUndetermined() {
        AiV2Models.ConditionalOutcome outcome = gate.decide("T002", ConditionalTriggerGate.Truth.TRUE,
                "policy-1", List.of("条件成立"), state(0, 20_000, 0), "view");
        assertEquals(AiV2Models.ConditionalOutcome.NOT_TRIGGERED, outcome.verdict(),
                "预算没放行不能写成 UNDETERMINED");
        assertTrue(outcome.reason().contains("G3 未放行"));
        assertTrue(outcome.reason().contains("TOOL_BUDGET_EXHAUSTED"));
    }

    @Test
    void toolBudgetExhaustionBlocksFurtherCallsButKeepsAccounting() {
        AiExecutionState state = state(1, 20_000, 0);
        assertTrue(state.tryStartTool("T001", "view-1"));
        state.recordTool("T001", true, null, "view-1");
        assertFalse(state.tryStartTool("T002", "view-2"), "超出工具上限必须拒绝");
        assertEquals(2, state.attempts().size(), "成功与被拒绝的尝试都要记账");
        assertEquals("TOOL_BUDGET_EXHAUSTED", state.attempts().get(1).errorCode());
    }

    @Test
    void deadlineAndCancelStopNewToolCalls() throws Exception {
        // AiRunContext 的截止时间从构造时刻起算，最短兜底 1s：这里用最小预算 + 真实等待验证到期。
        AiRunContext tight = new AiRunContext("req", "owner", "session", System.currentTimeMillis(),
                1L, 1L, 3, 4, null);
        AiExecutionState expired = new AiExecutionState(tight);
        Thread.sleep(1_100L);
        assertTrue(tight.requestRemainingMillis() <= 0L);
        assertFalse(expired.usable());
        assertEquals("DEADLINE_EXCEEDED", expired.blockReason());
        assertFalse(expired.tryStartTool("T001", "view"));

        AiRunContext context = new AiRunContext("req", "owner", "session", System.currentTimeMillis(),
                5_000L, 20_000L, 3, 4, null);
        AiExecutionState cancelled = new AiExecutionState(context);
        context.cancel();
        assertFalse(cancelled.tryStartTool("T001", "view"));
        assertEquals("CANCELLED", cancelled.blockReason());
        assertEquals("CANCELLED", cancelled.attempts().get(0).errorCode());
    }

    @Test
    void configSnapshotIsPinnedPerRequestAndOldVersionStillResolves() {
        AiV2Harness h = harness();
        h.submit("s-1", "req-00000021", "整体最近的负向反馈怎么样");
        assertEquals("cfg-1", h.record("req-00000021").getSnapshotVersion());

        h.switchConfig("cfg-2", 2, 2);
        h.submit("s-2", "req-00000022", "整体最近的负向反馈怎么样");
        assertEquals("cfg-2", h.record("req-00000022").getSnapshotVersion(),
                "新请求应固定当前配置版本");

        // 旧请求按记录版本回查，不会混用热更新后的提示词/预算。
        assertEquals("cfg-1", h.pinner.resolve("cfg-1").effectiveConfigVersion());
        assertEquals(3, h.pinner.resolve("cfg-1").runtimeSettings().maxToolCalls());
        assertEquals(2, h.pinner.resolve("cfg-2").runtimeSettings().maxToolCalls());
    }

    @Test
    void degradedDraftStoreFallsBackToMysqlAndReportsDegradation() {
        AiRouteDraftStore broken = new AiRouteDraftStore() {
            @Override
            public AiV2Models.ClarificationDraft save(AiV2Models.ClarificationDraft draft) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public AiV2Models.DraftClaim claim(String sessionId, String draftId, Long expectedVersion,
                                               Instant now) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public void discard(String sessionId) {
                throw new IllegalStateException("redis down");
            }
        };
        InMemoryAiRouteDraftStore fallback = new InMemoryAiRouteDraftStore();
        DegradingRouteDraftStore store = new DegradingRouteDraftStore(broken, fallback);

        AiV2Models.ClarificationDraft saved = store.save(new AiV2Models.ClarificationDraft("d-9", "s-9", 1L,
                "查一下这个商品", new AiV2Models.RouteIntent("查一下这个商品", "OVERVIEW", "SKU-1", null, null,
                null, null, false), List.of("sku"), List.of("SKU-1"), 0, Instant.now(),
                Instant.now().plusSeconds(600)));
        AiV2Models.DraftClaim claim = store.claim("s-9", saved.draftId(), saved.version(), Instant.now());

        assertTrue(claim.claimed());
        assertTrue(claim.degraded(), "降级事实必须透出，不能静默换存储");
        assertNotNull(store.lastDegradeReason());
        assertTrue(store.lastDegradeReason().contains("IllegalStateException"));
    }

    @Test
    void narrativeWithUnverifiedNumberIsDegradedAndMarked() {
        AiV2Harness h = harness();
        h.engine.text = "87% 的用户对物流不满意，主要集中在配送时效";
        h.engine.conclusion = "结论：物流是主要问题";
        h.submit("s-1", "req-00000023", "整体最近的负向反馈怎么样");

        AiV2Models.RequestView view = h.service.view(h.record("req-00000023"));
        assertEquals("SUCCEEDED", view.state(), "校验不通过仍要给用户可读结果，不能整单失败");
        assertEquals(Boolean.TRUE, view.answer().get("degraded"));
        assertTrue(h.sink.completedText.contains("按统计结果更正"), "应在预算内用统计结果纠正正文");
        assertTrue(AiV2Harness.events(h.journal, h.record("req-00000023").getId()).contains("gate_failed"));
    }

    @Test
    void undeterminedConditionMustBeSpelledOutAfterCorrection() {
        AiV2Harness h = harness();
        h.facts.conditionals = AiV2Harness.outcome(AiV2Models.ConditionalOutcome.UNDETERMINED);
        h.submit("s-1", "req-00000024", "整体最近的负向反馈怎么样");

        AiV2Models.RequestView view = h.service.view(h.record("req-00000024"));
        assertEquals("SUCCEEDED", view.state());
        assertTrue(h.sink.completedText.contains("UNDETERMINED"), "无法判定必须说出来，不能装没看见");
        assertTrue(AiV2Harness.events(h.journal, h.record("req-00000024").getId()).contains("completed"),
                "成功路径必须有 completed 事件");
    }

    @Test
    void cancelledRunDoesNotCompleteEvenWhenSinkWouldAllowIt() throws Exception {
        AiV2Harness h = new AiV2Harness();
        harnesses.add(h);
        h.engine.block.set(true);
        h.submit("s-1", "req-00000025", "整体最近的负向反馈怎么样");
        assertTrue(h.engine.started.await(3, java.util.concurrent.TimeUnit.SECONDS));

        h.service.cancel(AiV2Harness.OWNER, "req-00000025", "USER_CANCELLED");
        h.engine.release.countDown();
        h.awaitUntil(() -> h.sink.finished.stream().anyMatch(s -> s.contains(":CANCELLED:")), 5_000);

        assertTrue(h.sink.completedText == null, "取消后不得写成功消息");
    }
}
