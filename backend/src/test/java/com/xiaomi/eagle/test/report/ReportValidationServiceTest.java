package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportProperties;
import com.xiaomi.eagle.report.ReportValidationService;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 四类校验验收：错误的差评率、方向矛盾、快照外证据、样本不足都不能出完整版。
 *
 * <p>断言的是错误码而不是文案——文案会改，错误码是发布决策的依据。
 */
class ReportValidationServiceTest {

    private final ReportValidationService service = new ReportValidationService(new ReportProperties());

    @Test
    void acceptsConsistentAnalysis() {
        ReportModels.ValidationResult result = service.validate(analysis("本期评论 100 条，差评 30 条，差评率 30.00%。",
                "差评率较对比期上升 5 个百分点，主要问题集中在包装。", 11L), snapshot(100, 30, 30.0, 5.0));

        assertTrue(result.ok(), () -> "应当通过：" + result.errors());
    }

    @Test
    void rejectsWrongBadRate() {
        ReportModels.ValidationResult result = service.validate(analysis("本期评论 100 条，差评率 42.00%。",
                "差评率上升 5 个百分点。", 11L), snapshot(100, 30, 30.0, 5.0));

        assertFalse(result.ok());
        assertTrue(result.errors().stream().anyMatch(e -> e.startsWith("RATE_MISMATCH")), result.errors().toString());
    }

    @Test
    void rejectsOppositeDirection() {
        ReportModels.ValidationResult result = service.validate(analysis("本期评论 100 条，差评率 30.00%。",
                "差评率明显下降，说明质量改善。", 11L), snapshot(100, 30, 30.0, 5.0));

        assertFalse(result.ok());
        assertTrue(result.errors().contains("DIRECTION_OPPOSITE:5.0"), result.errors().toString());
    }

    @Test
    void rejectsEvidenceOutsideSnapshot() {
        ReportModels.ValidationResult result = service.validate(analysis("本期评论 100 条，差评率 30.00%。",
                "差评率上升 5 个百分点。", 999L), snapshot(100, 30, 30.0, 5.0));

        assertFalse(result.ok());
        assertTrue(result.errors().contains("EVIDENCE_OUT_OF_SNAPSHOT:999"), result.errors().toString());
    }

    @Test
    void rejectsStrongClaimOnSmallSample() {
        ReportModels.ValidationResult result = service.validate(analysis("本期评论 8 条，差评率 30.00%。",
                "差评率明显恶化。", 11L), snapshot(8, 3, 37.5, 5.0));

        assertFalse(result.ok());
        assertTrue(result.errors().stream().anyMatch(e -> e.startsWith("SAMPLE_TOO_SMALL")), result.errors().toString());
    }

    @Test
    void rejectsComparisonWordingWithoutBaseline() {
        Map<String, Object> snapshot = snapshot(100, 30, 30.0, null);
        Map<String, Object> comparison = map(snapshot.get("comparison"));
        comparison.put("available", false);

        ReportModels.ValidationResult result = service.validate(analysis("本期评论 100 条，差评率 30.00%。",
                "差评率较上期持平。", 11L), snapshot);

        assertFalse(result.ok());
        assertTrue(result.errors().contains("COMPARISON_UNAVAILABLE"), result.errors().toString());
    }

    /** 两期比率互换：数字都在快照里，但挂错了窗口——必须拦。 */
    @Test
    void rejectsSwappedWindowRates() {
        Map<String, Object> snapshot = snapshot(100, 30, 30.0, 5.0);
        ReportModels.ValidationResult result = service.validate(
                analysis("本期评论 100 条，差评率 25.00%。", "差评率较对比期上升 5 个百分点。", 11L), snapshot);

        assertFalse(result.ok());
        assertTrue(result.errors().stream().anyMatch(e -> e.startsWith("WINDOW_SWAP")),
                result.errors().toString());
    }

    /** 引用快照里存在、但不在本期窗口的评论，也不能当本期论据。 */
    @Test
    void rejectsEvidenceOutsideCurrentWindow() {
        Map<String, Object> snapshot = snapshot(100, 30, 30.0, 5.0);
        @SuppressWarnings("unchecked")
        Map<String, Object> evidence = (Map<String, Object>) ((List<?>) snapshot.get("evidence")).get(0);
        evidence.put("commentDate", "2026-11-01");

        ReportModels.ValidationResult result = service.validate(
                analysis("本期评论 100 条，差评率 30.00%。", "差评率较对比期上升 5 个百分点。", 11L), snapshot);

        assertFalse(result.ok());
        assertTrue(result.errors().stream().anyMatch(e -> e.startsWith("EVIDENCE_OUT_OF_RANGE")),
                result.errors().toString());
    }

    /** 阈值来自冻结配置：把持平区间放大后，5pp 的变化必须写「基本持平」。 */
    @Test
    void honoursFrozenThresholds() {
        Map<String, Object> snapshot = snapshot(100, 30, 30.0, 5.0);
        com.xiaomi.eagle.report.ReportConfig config = new com.xiaomi.eagle.report.ReportConfig(
                "cfg-test", "report-analysis-v1", "LOCAL", "deepseek-chat", 0d, 2048, 30000L, 3, 20, 7,
                10d, 0.6d, "prompt", "runtime-local");

        ReportModels.ValidationResult result = service.validate(
                analysis("本期评论 100 条，差评率 30.00%。", "差评率较对比期上升 5 个百分点。", 11L),
                snapshot, config);

        assertFalse(result.ok());
        assertTrue(result.errors().stream().anyMatch(e -> e.startsWith("DIRECTION_FLAT_BUT_ASSERTED")),
                result.errors().toString());
    }

    private ReportModels.ReportAnalysis analysis(String summary, String trend, Long evidenceId) {
        return new ReportModels.ReportAnalysis(summary, trend,
                List.of(new ReportModels.Risk("包装问题", "负面集中在包装破损，占全部负面评论 20.00%", "high")),
                List.of(evidenceId), List.of("加强包装质检"));
    }

    private Map<String, Object> snapshot(long total, long bad, double badRate, Double delta) {
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("totalComments", total);
        metrics.put("goodCount", total - bad);
        metrics.put("midCount", 0);
        metrics.put("badCount", bad);
        metrics.put("badRate", badRate);
        metrics.put("goodRate", 100d - badRate);
        metrics.put("psi", 60d);

        Map<String, Object> previous = new LinkedHashMap<>();
        previous.put("totalComments", total);
        previous.put("badCount", Math.max(0, bad - 5));
        previous.put("badRate", delta == null ? null : badRate - delta);

        Map<String, Object> comparison = new LinkedHashMap<>();
        comparison.put("available", true);
        comparison.put("badRateDelta", delta);
        comparison.put("previous", previous);

        Map<String, Object> range = new LinkedHashMap<>();
        range.put("start", "2026-11-13");
        range.put("end", "2026-11-13");
        range.put("days", 1);

        Map<String, Object> tag = new LinkedHashMap<>();
        tag.put("tagName", "包装");
        tag.put("negativeCount", 6);
        tag.put("negativeTotal", 30);
        tag.put("tagTotal", 6);
        tag.put("sharePct", 20d);
        tag.put("tagBadRate", 100d);

        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("id", 11L);
        evidence.put("sku", "演示护肤精华A");
        evidence.put("sentimentLabel", "差评");
        evidence.put("content", "包装破损");
        evidence.put("commentDate", "2026-11-13");
        evidence.put("tagName", "包装");

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("metrics", metrics);
        snapshot.put("comparison", comparison);
        snapshot.put("range", range);
        snapshot.put("tags", List.of(tag));
        snapshot.put("evidence", List.of(evidence));
        snapshot.put("skus", List.of());
        snapshot.put("trend", List.of());
        return snapshot;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }
}
