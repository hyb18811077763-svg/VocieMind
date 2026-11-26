package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportNarrativeService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 叙述层门禁：headline / 结论句只认权威指标，模型写错就改，改了什么要留痕。
 *
 * <p>真机现象是「日报写差评率 无、看板写 100%」——同一份数据两个结论。
 * 这里把差数字的纠正和「不可用不等于 0」两条规则钉住。
 */
class ReportNarrativeServiceTest {

    private final ReportNarrativeService narrative = new ReportNarrativeService();

    @Test
    @DisplayName("模型沿用旧口径（1 条 / 0%）→ 改成权威值 10 条 / 30%，并记录纠正")
    void correctsModelNumbersToAuthoritative() {
        ReportNarrativeService.Facts facts = narrative.factsOf(snapshot(10L, 3L, 30.0, "OK", "OK", null));
        ReportModels.ReportAnalysis analysis = analysis(
                "本期评论 1 条，负面 1 条，差评率 0.00%。包装问题集中在面霜。",
                "差评率较对比期上升 3.00 个百分点。");

        ReportNarrativeService.Corrected corrected = narrative.correct(analysis, facts);

        assertEquals("本期评论 10 条，负面 3 条，差评率 30.00%。包装问题集中在面霜。",
                corrected.analysis().summary());
        assertEquals("差评率较对比期上升 10.00 个百分点。", corrected.analysis().trend());
        List<String> reasons = corrected.corrections().stream()
                .map(ReportNarrativeService.Correction::reason).toList();
        assertTrue(reasons.contains("TOTAL_CORRECTED"));
        assertTrue(reasons.contains("BAD_CORRECTED"));
        assertTrue(reasons.contains("RATE_CORRECTED"));
        assertTrue(reasons.contains("DELTA_CORRECTED"));
        assertTrue(corrected.corrected());
    }

    @Test
    @DisplayName("指标口径不可用时：模型写的 0 条 / 0.00% 改成「未知（状态）」，绝不留 0")
    void unavailableIsNotZero() {
        ReportNarrativeService.Facts facts = narrative.factsOf(
                snapshot(null, null, null, "UNKNOWN", "N/A", "索引缺失：...-202610"));
        ReportModels.ReportAnalysis analysis = analysis(
                "本期评论 0 条，负面 0 条，差评率 0.00%。本期没有值得关注的问题。", "");

        ReportNarrativeService.Corrected corrected = narrative.correct(analysis, facts);

        String summary = corrected.analysis().summary();
        assertTrue(summary.contains("未知（UNKNOWN：索引缺失"), summary);
        assertTrue(summary.contains("N/A"), "分母缺失的比率统一写 N/A：" + summary);
        assertFalse(summary.contains("0 条"), "查不到不等于 0 条：" + summary);
        assertFalse(summary.contains("0.00%"), "查不到不等于 0%：" + summary);
    }

    @Test
    @DisplayName("本期确为 0：计数写 0，差评率写 N/A，不写成「无」也不写成 0%")
    void legalZeroKeepsZeroAndNaRate() {
        ReportNarrativeService.Facts facts = narrative.factsOf(snapshot(0L, 0L, null, "ZERO", "N/A", null));

        assertEquals("本期评论 0 条，负面 0 条，差评率 N/A。", facts.factsSentence());
        assertTrue(facts.headline().contains("0 条"));
        assertFalse(facts.headline().contains("0.00%"));
    }

    @Test
    @DisplayName("模型数字本来就对：只补权威事实句，不产生纠正记录")
    void consistentNumbersAreNotCorrected() {
        ReportNarrativeService.Facts facts = narrative.factsOf(snapshot(10L, 3L, 30.0, "OK", "OK", null));
        ReportModels.ReportAnalysis analysis = analysis(facts.factsSentence() + "面霜问题最集中。", "");

        ReportNarrativeService.Corrected corrected = narrative.correct(analysis, facts);

        assertEquals(facts.factsSentence() + "面霜问题最集中。", corrected.analysis().summary());
        assertFalse(corrected.corrected());
    }

    @Test
    @DisplayName("模型没写权威事实句：补在最前面并记录 FACTS_SENTENCE_PREFIXED")
    void missingFactsSentenceIsPrefixed() {
        ReportNarrativeService.Facts facts = narrative.factsOf(snapshot(10L, 3L, 30.0, "OK", "OK", null));
        ReportModels.ReportAnalysis analysis = analysis("包装问题突出。", "");

        ReportNarrativeService.Corrected corrected = narrative.correct(analysis, facts);

        assertTrue(corrected.analysis().summary().startsWith(facts.factsSentence()));
        assertTrue(corrected.corrections().stream()
                .anyMatch(c -> "FACTS_SENTENCE_PREFIXED".equals(c.reason())));
    }

    @Test
    @DisplayName("headline 带商品与权威数字，不出现 null/无")
    void headlineCarriesAuthoritativeNumbers() {
        ReportNarrativeService.Facts facts = narrative.factsOf(snapshot(10L, 3L, 30.0, "OK", "OK", null));

        assertTrue(facts.headline().contains("7002"));
        assertTrue(facts.headline().contains("10 条"));
        assertTrue(facts.headline().contains("30.00%"));
        assertFalse(facts.headline().contains("null"));
        assertTrue(facts.conclusion().contains("30.00%"));
    }

    // ------------------------------------------------------------------ 夹具

    private static ReportModels.ReportAnalysis analysis(String summary, String trend) {
        return new ReportModels.ReportAnalysis(summary, trend, List.of(), List.of(), List.of());
    }

    private static Map<String, Object> snapshot(Long total, Long bad, Double rate, String countStatus,
                                                String rateStatus, String note) {
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("totalComments", total);
        metrics.put("badCount", bad);
        metrics.put("badRate", rate);
        metrics.put("T", total);
        metrics.put("N", bad);

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("T", countStatus);
        status.put("totalComments", countStatus);
        status.put("N", countStatus);
        status.put("badCount", countStatus);
        status.put("N/T", rateStatus);
        status.put("badRate", rateStatus);

        Map<String, Object> notes = note == null ? Map.of() : Map.of("T", note);
        Map<String, Object> comparison = new LinkedHashMap<>();
        comparison.put("available", true);
        comparison.put("badRateDelta", 10.0d);
        comparison.put("totalDelta", 5L);
        comparison.put("previous", Map.of("badRate", 20.0d));

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("metrics", metrics);
        snapshot.put("metricStatus", status);
        snapshot.put("metricNotes", notes);
        snapshot.put("comparison", comparison);
        snapshot.put("range", Map.of("start", "2026-11-25", "end", "2026-11-25"));
        snapshot.put("bizDate", "2026-11-25");
        snapshot.put("scope", Map.of("datasetKey", "ds:美妆:demo", "sku", "7002", "wholeDataset", false));
        return snapshot;
    }
}
