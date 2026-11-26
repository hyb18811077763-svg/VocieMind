package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.AiOutputValidator;
import com.xiaomi.eagle.ai.agentscope.AnswerDraft;
import com.xiaomi.eagle.ai.agentscope.EvidenceBundle;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 逐句证据校验回归：覆盖商品、日期、风险、路径、动作与无引用文字。
 * 这些断言直接来自缺陷审查的反例，防止校验器再次整体放行。
 */
class EvidenceScopeRegressionTest {

    private static final String SKU_A = "演示护肤精华A";
    private static final String SKU_B = "演示护肤口红B";

    private EvidenceBundle bundleWithA() {
        EvidenceBundle bundle = new EvidenceBundle();
        Map<String, Object> today = new LinkedHashMap<>();
        today.put("total", 30);
        today.put("badCount", 18);
        today.put("badRate", 60.0);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sku", SKU_A);
        data.put("startDate", "2026-11-12");
        data.put("endDate", "2026-11-12");
        data.put("today", today);
        data.put("negativeTags", List.of(Map.of("tag", "保湿体验")));
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("sku", SKU_A);
        scope.put("startDate", "2026-11-12");
        scope.put("endDate", "2026-11-12");
        bundle.add("get_sku_status", Map.of("sku", SKU_A), scope, data);
        return bundle;
    }

    private AiOutputValidator.ValidationScope scope(String minRisk) {
        Map<String, String> aliases = new LinkedHashMap<>();
        aliases.put(SKU_A, SKU_A);
        aliases.put("精华A", SKU_A);
        aliases.put(SKU_B, SKU_B);
        aliases.put("口红B", SKU_B);
        return AiOutputValidator.ValidationScope.of(aliases, Set.of("2026-11-12"), minRisk);
    }

    private AnswerDraft.Claim claim(String text, String... evidenceIds) {
        return new AnswerDraft.Claim(text, List.of(evidenceIds), new ArrayList<>());
    }

    private AnswerDraft draft(String risk, AnswerDraft.Claim conclusion, AnswerDraft.Claim... evidence) {
        AnswerDraft draft = new AnswerDraft();
        draft.setStatus("OK");
        draft.setIntent("SKU_STATUS");
        draft.setRiskLevel(risk);
        draft.setConclusion(conclusion);
        List<AnswerDraft.Claim> rows = new ArrayList<>();
        rows.add(claim("当轮差评 {{e1:/today/badCount}} 条。", "e1"));
        rows.addAll(List.of(evidence));
        draft.setEvidence(rows);
        draft.setImpact(claim("差评集中在保湿体验。", "e1"));
        return draft;
    }

    @Test
    void acceptsLegalSkuClaim() {
        AiOutputValidator.ValidationResult r = new AiOutputValidator().validate(
                draft("high", claim("精华A差评率{{e1:/today/badRate}}%。", "e1")),
                bundleWithA(), scope("high"), Set.of());
        assertTrue(r.valid(), r.reasonCode());
        assertTrue(r.rendered().conclusion().contains("60%"));
    }

    @Test
    void rejectsForeignSkuEvenWhenSkuIsInCatalog() {
        AiOutputValidator.ValidationResult r = new AiOutputValidator().validate(
                draft("high", claim("口红B差评率{{e1:/today/badRate}}%。", "e1")),
                bundleWithA(), scope("high"), Set.of());
        assertFalse(r.valid());
        assertEquals("SKU_MISMATCH", r.reasonCode());
    }

    @Test
    void rejectsSkuAbsentFromBundle() {
        AnswerDraft.Claim c = claim("口红B差评率较高。", "e1");
        c.setSubjectSku(SKU_B);
        AiOutputValidator.ValidationResult r = new AiOutputValidator().validate(
                draft("high", c), bundleWithA(), scope("high"), Set.of());
        assertFalse(r.valid());
        assertEquals("SKU_MISMATCH", r.reasonCode());
    }

    @Test
    void rejectsFutureDate() {
        AiOutputValidator.ValidationResult r = new AiOutputValidator().validate(
                draft("high", claim("2030-01-01差评率{{e1:/today/badRate}}%。", "e1")),
                bundleWithA(), scope("high"), Set.of());
        assertFalse(r.valid());
        assertEquals("DATE_MISMATCH", r.reasonCode());
    }

    @Test
    void acceptsDateInsideEvidence() {
        AiOutputValidator.ValidationResult r = new AiOutputValidator().validate(
                draft("high", claim("2026-11-12精华A差评率{{e1:/today/badRate}}%。", "e1")),
                bundleWithA(), scope("high"), Set.of());
        assertTrue(r.valid(), r.reasonCode());
    }

    @Test
    void rejectsDateRangeNotCoveredByEvidence() {
        AnswerDraft.Claim c = claim("精华A近七天差评率{{e1:/today/badRate}}%。", "e1");
        c.setStartDate("2026-11-06");
        c.setEndDate("2026-11-12");
        AiOutputValidator.ValidationResult r = new AiOutputValidator().validate(
                draft("high", c), bundleWithA(), scope("high"), Set.of());
        assertFalse(r.valid());
        assertEquals("DATE_MISMATCH", r.reasonCode());
    }

    @Test
    void rejectsClaimWithoutEvidenceLink() {
        AiOutputValidator.ValidationResult r = new AiOutputValidator().validate(
                draft("high", claim("该商品存在严重的过敏风险。")),
                bundleWithA(), scope("high"), Set.of());
        assertFalse(r.valid());
        assertEquals("NO_EVIDENCE_LINK", r.reasonCode());
    }

    @Test
    void rejectsSafetyClaimWhenEvidenceHasNoSuchTag() {
        AiOutputValidator.ValidationResult r = new AiOutputValidator().validate(
                draft("high", claim("精华A出现严重过敏。", "e1")),
                bundleWithA(), scope("high"), Set.of());
        assertFalse(r.valid());
        assertEquals("UNSUPPORTED_CLAIM", r.reasonCode());
    }

    @Test
    void allowsSafetyClaimWhenEvidenceContainsTag() {
        EvidenceBundle bundle = new EvidenceBundle();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sku", SKU_A);
        data.put("startDate", "2026-11-12");
        data.put("negativeTags", List.of(Map.of("tag", "使用刺痛")));
        data.put("today", Map.of("badRate", 60.0, "badCount", 18));
        bundle.add("get_sku_status", Map.of("sku", SKU_A), Map.of("sku", SKU_A, "startDate", "2026-11-12"), data);
        AiOutputValidator.ValidationResult r = new AiOutputValidator().validate(
                draft("high", claim("精华A存在使用刺痛{{e1:/today/badRate}}%的反馈。", "e1")),
                bundle, scope("high"), Set.of());
        assertTrue(r.valid(), r.reasonCode());
    }

    @Test
    void rejectsRiskBelowBusinessFloor() {
        AiOutputValidator.ValidationResult r = new AiOutputValidator().validate(
                draft("low", claim("精华A差评率{{e1:/today/badRate}}%。", "e1")),
                bundleWithA(), scope("high"), Set.of());
        assertFalse(r.valid());
        assertEquals("RISK_DOWNGRADE", r.reasonCode());
    }

    @Test
    void rejectsUnknownMetricPathWithoutSuffixGuessing() {
        AiOutputValidator.ValidationResult r = new AiOutputValidator().validate(
                draft("high", claim("精华A差评率{{e1:/badRate}}%。", "e1")),
                bundleWithA(), scope("high"), Set.of());
        assertFalse(r.valid());
        assertEquals("UNKNOWN_METRIC", r.reasonCode());
    }

    @Test
    void rejectsUnknownEvidenceIdAndAction() {
        AnswerDraft badRef = draft("high", claim("精华A差评率{{e9:/today/badRate}}%。", "e9"));
        assertEquals("UNKNOWN_EVIDENCE", new AiOutputValidator()
                .validate(badRef, bundleWithA(), scope("high"), Set.of()).reasonCode());

        AnswerDraft badAction = draft("high", claim("精华A差评率{{e1:/today/badRate}}%。", "e1"));
        badAction.setActionIds(List.of("not-exists"));
        assertEquals("UNKNOWN_ACTION", new AiOutputValidator()
                .validate(badAction, bundleWithA(), scope("high"), Set.of("tolerance-cs-callback-24h")).reasonCode());
    }
}
