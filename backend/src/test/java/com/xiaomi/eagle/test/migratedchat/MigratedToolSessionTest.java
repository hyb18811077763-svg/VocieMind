package com.xiaomi.eagle.test.migratedchat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Observation;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.QueryScope;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RoutePlan;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Template;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ToolBudget;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ToolName;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatProperties;
import com.xiaomi.eagle.ai.migratedchat.MigratedConditionEvaluator;
import com.xiaomi.eagle.ai.migratedchat.MigratedToolGate;
import com.xiaomi.eagle.ai.migratedchat.MigratedToolResultStore;
import com.xiaomi.eagle.ai.migratedchat.MigratedToolSession;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具会话：预算、审计、失败不抛给模型。
 *
 * <p>关键断言：参数错误/预算耗尽时返回结构化错误 JSON 且留下审计记录，
 * 模型不会因为异常文本而无限重试同一调用。
 */
class MigratedToolSessionTest {

    private static final LocalDate START = LocalDate.of(2026, 11, 1);
    private static final LocalDate END = LocalDate.of(2026, 11, 7);

    private RoutePlan plan() {
        QueryScope scope = new QueryScope("精华A", "beauty-demo-0-a", 1L, "护肤精华", 10L,
                null, null, START, END, null, null, "day");
        return new RoutePlan("plan-1", "session-1", "req-1", Template.STAT_SUMMARY, scope,
                List.of(), List.of(), Set.of(ToolName.SUMMARIZE_METRICS, ToolName.FINALIZE_ANSWER),
                Set.of("metrics"), new ToolBudget(4, 2, 4000L, 16000L), Map.of(), "v1");
    }

    private AiRunContext context(int maxToolCalls) {
        return new AiRunContext("req-1", "owner", "session-1", System.currentTimeMillis(),
                20000L, maxToolCalls, 4, event -> {
        });
    }

    private MigratedToolSession session(AiRunContext ctx, MigratedToolResultStore store) {
        MigratedChatProperties props = new MigratedChatProperties();
        return new MigratedToolSession(plan(), ctx, new MigratedToolGate(props),
                store, new ObjectMapper(), props, new MigratedConditionEvaluator(props));
    }

    @Test
    void blocksToolOutsideWhitelistAndRecordsAudit() {
        MigratedToolResultStore store = new MigratedToolResultStore();
        MigratedToolSession session = session(context(3), store);

        String result = session.execute(ToolName.PRODUCT_RANKING, Map.of(), args -> Map.of(), null);

        assertTrue(result.contains("TOOL_NOT_ALLOWED"), result);
        assertEquals(1, session.records().size());
        assertEquals("REJECTED", session.records().get(0).status());
        assertEquals("TOOL_NOT_ALLOWED", session.records().get(0).reason());
    }

    @Test
    void stopsWhenToolBudgetExhausted() {
        MigratedToolResultStore store = new MigratedToolResultStore();
        MigratedToolSession session = session(context(1), store);
        Map<String, Object> data = Map.of("totalComments", 10L);

        String first = session.execute(ToolName.SUMMARIZE_METRICS, Map.of(), args -> data, null);
        String second = session.execute(ToolName.SUMMARIZE_METRICS, Map.of(), args -> data, null);

        assertFalse(first.contains("TOOL_BUDGET_EXCEEDED"));
        assertTrue(second.contains("TOOL_BUDGET_EXCEEDED"), second);
        assertEquals("REJECTED", session.records().get(1).status());
    }

    @Test
    void recordsObservationAndFactsOnSuccess() {
        MigratedToolResultStore store = new MigratedToolResultStore();
        MigratedToolSession session = session(context(3), store);
        Map<String, Object> data = Map.of("totalComments", 10L, "badCount", 2L);

        String json = session.execute(ToolName.SUMMARIZE_METRICS, Map.of("startDate", "2026-11-01"),
                args -> data, payload -> new Observation(ToolName.SUMMARIZE_METRICS.wireName(),
                        "评论 10 条", List.of(), List.of("totalComments"), payload));

        assertTrue(json.contains("评论 10 条"), json);
        assertEquals(1, store.observations().size());
        assertTrue(session.records().get(0).status().equals("OK"));
        assertEquals("OK", session.records().get(0).status());
    }

    @Test
    void convertsToolExceptionToErrorJsonInsteadOfThrowing() {
        MigratedToolResultStore store = new MigratedToolResultStore();
        MigratedToolSession session = session(context(3), store);

        String json = session.execute(ToolName.SUMMARIZE_METRICS, Map.of(), args -> {
            throw new IllegalStateException("db down");
        }, null);

        assertTrue(json.contains("TOOL_FAILED"), json);
        assertEquals("FAILED", session.records().get(0).status());
    }

    @Test
    void reportsTimeoutAndRollsBackLateResult() {
        MigratedChatProperties props = new MigratedChatProperties();
        props.setMinToolSliceMs(10);
        MigratedToolResultStore store = new MigratedToolResultStore();
        RoutePlan plan = new RoutePlan("plan-1", "session-1", "req-1", Template.STAT_SUMMARY,
                new QueryScope("精华A", "beauty-demo-0-a", 1L, "护肤精华", 10L, null, null,
                        START, END, null, null, "day"),
                List.of(), List.of(), Set.of(ToolName.SUMMARIZE_METRICS),
                Set.of("metrics"), new ToolBudget(4, 2, 30L, 16000L), Map.of(), "v1");
        MigratedToolSession session = new MigratedToolSession(plan, context(3),
                new MigratedToolGate(props), store, new ObjectMapper(), props,
                new MigratedConditionEvaluator(props));

        String json = session.execute(ToolName.SUMMARIZE_METRICS, Map.of(), args -> {
            // 工具把结果写了进来，但已经超过 30ms 截止时间
            store.putMetrics(Map.of("badRate", 99.0d), Map.of());
            try {
                Thread.sleep(80L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Map.of("rows", List.of(1, 2, 3));
        }, null);

        assertTrue(json.contains("TOOL_TIMEOUT"), json);
        assertEquals("TIMEOUT", session.records().get(0).status());
        // 迟到结果必须回滚：否则页面会展示一个「已判超时」的答案。
        assertTrue(store.metrics().isEmpty(), "超时结果不应留在结果仓库");
        assertFalse(store.toolsCalled().contains(ToolName.SUMMARIZE_METRICS.wireName()));
    }

    @Test
    void skipsReasonToolWhenConditionIsFalse() {
        MigratedChatProperties props = new MigratedChatProperties();
        MigratedToolResultStore store = new MigratedToolResultStore();
        RoutePlan plan = new RoutePlan("plan-1", "session-1", "req-1", Template.TREND_THEN_REASONS,
                new QueryScope("精华A", "beauty-demo-0-a", 1L, "护肤精华", 10L, null, null,
                        START, END, START.minusDays(7), START.minusDays(1), "day"),
                List.of(), List.of(), Set.of(ToolName.TAG_BREAKDOWN),
                Set.of("tags"), new ToolBudget(4, 4, 4000L, 16000L),
                Map.of("reasonMode", "CONDITIONAL"), "v1");
        store.putMetrics(Map.of("badRate", 10.0d), Map.of("comparison", Map.of(
                "badRateDelta", -2.0d,
                "current", Map.of("totalComments", 100L),
                "baseline", Map.of("totalComments", 100L))));
        MigratedToolSession session = new MigratedToolSession(plan, context(3),
                new MigratedToolGate(props), store, new ObjectMapper(), props,
                new MigratedConditionEvaluator(props));

        String json = session.execute(ToolName.TAG_BREAKDOWN, Map.of(),
                args -> Map.of("tags", List.of(Map.of("tagName", "包装"))), null);

        assertTrue(json.contains("REASON_NOT_TRIGGERED"), json);
        assertEquals("SKIPPED", session.records().get(0).status());
        assertTrue(store.tags().isEmpty(), "条件不成立时不应有标签产物");
        assertEquals("FALSE", store.reasonCondition().verdict().name());
    }

    @Test
    void finalizeIsAuditedAndNotCountedAsBusinessTool() {
        MigratedToolResultStore store = new MigratedToolResultStore();
        MigratedToolSession session = session(context(0), store);

        assertTrue(session.finalize(Map.of("answer", "结论", "status", "OK")));
        assertFalse(session.finalize(Map.of("answer", "另一个结论", "status", "OK")));
        assertTrue(store.finalized());
        assertEquals("结论", store.finalDraft().get("answer"));
        assertEquals(2, session.records().size());
    }
}
