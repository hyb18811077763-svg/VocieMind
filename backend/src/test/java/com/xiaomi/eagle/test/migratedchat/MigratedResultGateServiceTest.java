package com.xiaomi.eagle.test.migratedchat;

import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.AnalysisResult;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.QueryScope;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RoutePlan;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Status;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Template;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ToolBudget;
import com.xiaomi.eagle.ai.migratedchat.MigratedResultGateService;
import com.xiaomi.eagle.ai.migratedchat.MigratedToolResultStore;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 结果门禁：方向一致性、比率重算、证据裁剪、必交付项降级。
 *
 * <p>这些用例对应验收里最容易翻车的三类错误：数字自相矛盾、结论方向说反、
 * 引用了没查过的评论。门禁必须自己改对，而不是把判断交给模型。
 */
class MigratedResultGateServiceTest {

    private final MigratedResultGateService gate = new MigratedResultGateService();

    private RoutePlan plan(Set<String> required) {
        QueryScope scope = new QueryScope("精华A", "beauty-demo-0-a", 1L, "护肤精华", 10L,
                null, -1, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 7),
                LocalDate.of(2026, 10, 25), LocalDate.of(2026, 10, 31), "day");
        return new RoutePlan("plan-1", "session-1", "req-1", Template.COMPARISON, scope,
                List.of(), List.of(), Set.of(), required, new ToolBudget(5, 6, 4000L, 16000L),
                Map.of("compareWindowAvailable", true), "v1");
    }

    private AnalysisResult result(Map<String, Object> metrics) {
        return new AnalysisResult(Status.OK, metrics, Map.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), "", "test");
    }

    @Test
    void marksConditionalReasonSkippedWithoutFailingTheAnswer() {
        MigratedToolResultStore store = new MigratedToolResultStore();
        store.putChart(Map.of("type", "trend", "series",
                List.of(Map.of("period", "11-13", "badRate", 10.0d)), "granularity", "day"));
        store.reasonCondition(new com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Condition(
                "bad_rate_worsened",
                com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ConditionVerdict.FALSE,
                "本期没有恶化"));
        store.putMetrics(Map.of("totalComments", 100L, "badCount", 10L, "badRate", 10.0d, "psi", 5.0d), Map.of());
        store.finalize(Map.of("answer", "最近 7 天差评率 10%。", "key_findings", List.of(),
                "limitations", List.of(), "evidence_review_ids", List.of(), "status", "OK"));
        QueryScope scope = new QueryScope("精华A", "beauty-demo-0-a", 1L, "护肤精华", 10L, null, -1,
                LocalDate.of(2026, 11, 13), LocalDate.of(2026, 11, 19),
                LocalDate.of(2026, 11, 6), LocalDate.of(2026, 11, 12), "day");
        RoutePlan plan = new RoutePlan("plan-1", "session-1", "req-1",
                Template.TREND_THEN_REASONS, scope, List.of(), List.of(), Set.of(),
                Set.of("chart", "tags"), new ToolBudget(5, 6, 4000L, 16000L),
                Map.of("reasonMode", "CONDITIONAL"), "v1");

        MigratedResultGateService.Gated gated = gate.check(
                result(Map.of("totalComments", 100L, "badCount", 10L, "badRate", 10.0d, "psi", 5.0d)),
                plan, store);

        Map<String, Object> tags = gated.deliverables().stream()
                .filter(d -> "tags".equals(d.get("name"))).findFirst().orElseThrow();
        assertEquals("SKIPPED", tags.get("status"));
        assertEquals(Status.OK, gated.status());
    }

    @Test
    void dropsEvidenceOutsidePlanWindow() {
        MigratedToolResultStore store = new MigratedToolResultStore();
        store.putMetrics(Map.of("totalComments", 10L, "badCount", 1L, "badRate", 10.0d, "psi", 5.0d), Map.of());
        store.addEvidence(List.of(
                Map.of("id", 1, "content", "窗内", "publishTime", "2026-11-03 10:00:00"),
                Map.of("id", 2, "content", "窗外", "publishTime", "2026-10-01 10:00:00")), List.of("1", "2"));
        store.finalize(Map.of("answer", "有两条证据。", "key_findings", List.of(), "limitations", List.of(),
                "evidence_review_ids", List.of("1", "2"), "status", "OK"));

        MigratedResultGateService.Gated gated = gate.check(
                result(Map.of("totalComments", 10L, "badCount", 1L, "badRate", 10.0d, "psi", 5.0d)),
                plan(Set.of("metrics")), store);

        assertEquals(1, gated.evidenceRows().size());
        assertTrue(gated.limitations().stream().anyMatch(l -> l.contains("不在计划时间窗内")));
    }

    @Test
    void recomputesBadRateWhenAnswerContradictsCounts() {
        MigratedToolResultStore store = new MigratedToolResultStore();
        store.putMetrics(Map.of("totalComments", 100L, "badCount", 10L, "badRate", 22.0d, "psi", 10.0d), Map.of());
        store.finalize(Map.of("answer", "本期差评率 22%。", "key_findings", List.of(), "limitations", List.of(),
                "evidence_review_ids", List.of(), "status", "OK"));

        MigratedResultGateService.Gated gated = gate.check(
                result(Map.of("totalComments", 100L, "badCount", 10L, "badRate", 22.0d, "psi", 10.0d)),
                plan(Set.of("metrics")), store);

        assertEquals(10.0d, ((Number) gated.metrics().get("badRate")).doubleValue(), 0.01d);
        assertTrue(gated.limitations().stream().anyMatch(l -> l.contains("重算")));
        assertEquals(Status.PARTIAL, gated.status());
    }

    @Test
    void fixesDirectionWhenBadRateRoseButAnswerSaysImproved() {
        MigratedToolResultStore store = new MigratedToolResultStore();
        store.putMetrics(Map.of("totalComments", 100L, "badCount", 10L, "badRate", 10.0d, "psi", 5.0d), Map.of());
        store.addComparison(Map.of("badRateDelta", 4.5d));
        store.finalize(Map.of("answer", "最近 7 天差评率下降，情况改善。", "key_findings", List.of(),
                "limitations", List.of(), "evidence_review_ids", List.of(), "status", "OK"));

        MigratedResultGateService.Gated gated = gate.check(
                result(Map.of("totalComments", 100L, "badCount", 10L, "badRate", 10.0d, "psi", 5.0d)),
                plan(Set.of("metrics")), store);

        assertTrue(gated.answer().contains("差评率上升"), gated.answer());
        assertFalse(gated.answer().contains("有所改善"));
    }

    @Test
    void dropsEvidenceThatWasNeverQueried() {
        MigratedToolResultStore store = new MigratedToolResultStore();
        store.putMetrics(Map.of("totalComments", 50L, "badCount", 5L, "badRate", 10.0d, "psi", 0.0d), Map.of());
        store.addEvidence(List.of(Map.of("id", 1L, "content", "包装破损", "sentimentLabel", "差评")),
                List.of("1"));
        store.finalize(Map.of("answer", "有 2 条差评提到包装。", "key_findings", List.of(),
                "limitations", List.of(), "evidence_review_ids", List.of("1", "99"), "status", "OK"));

        MigratedResultGateService.Gated gated = gate.check(
                result(Map.of("totalComments", 50L, "badCount", 5L, "badRate", 10.0d, "psi", 0.0d)),
                plan(Set.of("metrics")), store);

        assertEquals(List.of("1"), gated.evidenceIds());
        assertTrue(gated.limitations().stream().anyMatch(l -> l.contains("未能对上")));
    }

    @Test
    void returnsNoDataWhenNothingWasFetched() {
        MigratedToolResultStore store = new MigratedToolResultStore();
        MigratedResultGateService.Gated gated = gate.check(result(Map.of()), plan(Set.of("metrics")), store);
        assertEquals(Status.NO_DATA, gated.status());
    }

    @Test
    void marksPartialWhenRequiredOutputMissing() {
        MigratedToolResultStore store = new MigratedToolResultStore();
        store.putMetrics(Map.of("totalComments", 10L, "badCount", 1L, "badRate", 10.0d, "psi", 0.0d), Map.of());
        store.finalize(Map.of("answer", "本期差评率 10%。", "key_findings", List.of("差评 1 条"),
                "limitations", List.of(), "evidence_review_ids", List.of(), "status", "OK"));

        MigratedResultGateService.Gated gated = gate.check(
                result(Map.of("totalComments", 10L, "badCount", 1L, "badRate", 10.0d, "psi", 0.0d)),
                plan(Set.of("metrics", "comparison")), store);

        assertEquals(Status.PARTIAL, gated.status());
        assertTrue(gated.limitations().stream().anyMatch(l -> l.contains("对比期")));
    }
}
