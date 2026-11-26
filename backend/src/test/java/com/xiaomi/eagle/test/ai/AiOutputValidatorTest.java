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

/** 证据绑定与数字归属：宁可整条拒绝，也不猜「最接近的数字」。 */
class AiOutputValidatorTest {

    private final AiOutputValidator validator = new AiOutputValidator();

    private EvidenceBundle bundleWith(String sku, double badRate) {
        EvidenceBundle bundle = new EvidenceBundle();
        Map<String, Object> today = new LinkedHashMap<>();
        today.put("badRate", badRate);
        today.put("badCount", 18);
        today.put("totalComments", 30);
        Map<String, Object> data = new LinkedHashMap<>(today);
        data.put("sku", sku);
        data.put("startDate", "2026-11-12");
        bundle.add("get_sku_status", Map.of("sku", sku),
                Map.of("sku", sku, "startDate", "2026-11-12"), data);
        return bundle;
    }

    private AiOutputValidator.ValidationScope scope(String... skus) {
        Map<String, String> aliases = new LinkedHashMap<>();
        for (String sku : skus) {
            aliases.put(sku, sku);
        }
        return AiOutputValidator.ValidationScope.of(aliases, Set.of("2026-11-12"), null);
    }

    private AnswerDraft.Claim claim(String text, String evidenceId) {
        return new AnswerDraft.Claim(text, List.of(evidenceId), new ArrayList<>());
    }

    private AnswerDraft draft(String text) {
        AnswerDraft draft = new AnswerDraft();
        draft.setStatus("OK");
        draft.setRiskLevel("high");
        draft.setConclusion(claim(text, "e1"));
        draft.setEvidence(List.of(claim("差评 {{e1:/badCount}} 条", "e1")));
        draft.setImpact(claim("影响当日口碑。", "e1"));
        return draft;
    }

    @Test
    void rendersWhitelistedPlaceholder() {
        AiOutputValidator.ValidationResult result = validator.validate(
                draft("{{e1:/sku}} 差评率 {{e1:/badRate}}%"), bundleWith("精华A", 60.0), scope("精华A"), Set.of());
        assertTrue(result.valid(), result.reasonCode());
        assertEquals("精华A 差评率 60%", result.rendered().conclusion());
    }

    @Test
    void rejectsSelfInventedNumber() {
        AiOutputValidator.ValidationResult result = validator.validate(
                draft("精华A 差评率 73%"), bundleWith("精华A", 60.0), scope("精华A"), Set.of());
        assertFalse(result.valid());
        assertEquals("FABRICATED_NUMBER", result.reasonCode());
    }

    @Test
    void rejectsUnknownEvidenceId() {
        AiOutputValidator.ValidationResult result = validator.validate(
                draft("{{e9:/badRate}}%"), bundleWith("精华A", 60.0), scope("精华A"), Set.of());
        assertFalse(result.valid());
        assertEquals("UNKNOWN_EVIDENCE", result.reasonCode());
    }

    @Test
    void rejectsCrossSkuReference() {
        // 真实风险长这样：模型查了两个商品，却把 e1（精华A）的数字说成口红A
        EvidenceBundle bundle = bundleWith("精华A", 60.0);
        Map<String, Object> other = new LinkedHashMap<>();
        other.put("sku", "口红A");
        other.put("badRate", 24.14);
        other.put("startDate", "2026-11-12");
        bundle.add("get_sku_status", Map.of("sku", "口红A"), Map.of("sku", "口红A"), other);

        AnswerDraft d = draft("口红A 差评率 {{e1:/badRate}}%");
        AiOutputValidator.ValidationResult result = validator.validate(d, bundle, scope("精华A", "口红A"), Set.of());
        assertFalse(result.valid(), "A 商品的证据不能拿去说 B");
        assertEquals("SKU_MISMATCH", result.reasonCode());
    }

    @Test
    void rejectsActionOutsidePlaybook() {
        AnswerDraft d = draft("精华A 差评率 {{e1:/badRate}}%");
        d.setActionIds(List.of("made-up-action"));
        AiOutputValidator.ValidationResult result = validator.validate(d, bundleWith("精华A", 60.0),
                scope("精华A"), Set.of("tolerance-cs-callback-24h"));
        assertFalse(result.valid(), "未知动作必须整条拒绝，不能静默丢掉后标 OK");
        assertEquals("UNKNOWN_ACTION", result.reasonCode());
    }

    @Test
    void unsupportedNeedsNoEvidence() {
        AnswerDraft d = new AnswerDraft();
        d.setStatus("UNSUPPORTED");
        AiOutputValidator.ValidationResult result = validator.validate(d, new EvidenceBundle(),
                AiOutputValidator.ValidationScope.empty(), Set.of());
        assertTrue(result.valid());
        assertEquals("UNSUPPORTED", result.rendered().status());
    }

    @Test
    void okWithoutEvidenceRejected() {
        AnswerDraft d = new AnswerDraft();
        d.setStatus("OK");
        d.setRiskLevel("high");
        d.setConclusion(claim("整体还行", "e1"));
        assertFalse(validator.validate(d, new EvidenceBundle(),
                AiOutputValidator.ValidationScope.empty(), Set.of()).valid());
    }
}
