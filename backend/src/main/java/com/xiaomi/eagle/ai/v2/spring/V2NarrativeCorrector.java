package com.xiaomi.eagle.ai.v2.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatAgent;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiNarrativeCorrector;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * V2 阶段 IV 有限模型纠正器：G4 验收未通过且仍有模型预算时，
 * 仅复用已固化的 {@link AiV2Models.TrustedFacts} 重调 DeepSeek（无工具、不重查 ES），
 * 生成严格符合五层门禁的新文本。
 */
@Slf4j
@Component
public class V2NarrativeCorrector implements AiNarrativeCorrector {

    private static final String CORRECT_PROMPT = """
            你是小米 VoiceMind 的问答文本纠偏器。上一版回答未通过 G4 可信门禁，请仅基于下方【可信事实】重写回答。
            严禁编造任何不在【允许数字】中的百分比或计数；严禁修改【条件结论】。

            【未通过门禁的原因】
            %MISSING%

            【可信指标】
            %METRICS%

            【允许出现在正文中的数字】
            %ALLOWED%

            【可核对证据 ID】
            %EVIDENCE_IDS%

            【条件判定（若有）】
            %CONDITIONALS%

            【原回答】
            %PREVIOUS%

            请严格输出合法 JSON（不加代码块围栏）：
            {
              "text": "修正后的完整回答正文（必须包含清晰结论，引用数字严格来自允许数字集合）",
              "conclusion": "一句话核心结论",
              "conditionClaim": "若存在 T002 条件，必须原样写 TRIGGERED / NOT_TRIGGERED / UNDETERMINED，否则 null",
              "citedNumbers": ["仅列出正文中引用的统计数字"]
            }
            """;

    private final MigratedChatAgent agent;
    private final long timeoutMs;

    @org.springframework.beans.factory.annotation.Autowired
    public V2NarrativeCorrector(MigratedChatAgent agent,
                                @Value("${eagle.ai.v2.router-timeout-ms:4000}") long timeoutMs) {
        this.agent = agent;
        this.timeoutMs = Math.max(1000L, timeoutMs);
    }

    @Override
    public Optional<AiV2Models.NarrativeDraft> correct(AiV2Models.PinnedRoute route,
                                                       AiV2Models.TrustedFacts facts,
                                                       AiV2Models.NarrativeDraft previous,
                                                       AiV2Models.GateReport report,
                                                       AiRunContext context, AiExecutionState state) {
        if (agent == null || !agent.ready() || !canInvoke(context, state)) {
            return Optional.empty();
        }
        String prompt = CORRECT_PROMPT
                .replace("%MISSING%", report == null ? "[]" : String.valueOf(report.missingItems()))
                .replace("%METRICS%", facts == null ? "{}" : String.valueOf(facts.metrics()))
                .replace("%ALLOWED%", facts == null ? "[]" : String.valueOf(facts.allowedNumbers()))
                .replace("%EVIDENCE_IDS%", facts == null ? "[]" : String.valueOf(facts.evidenceIds()))
                .replace("%CONDITIONALS%", facts == null ? "[]" : String.valueOf(facts.conditionals()))
                .replace("%PREVIOUS%", previous == null ? "" : previous.text());

        JsonNode node = agent.callJson("eagle-v2-corrector", prompt,
                "请仅基于可信事实输出修正后的 JSON 回答。", context,
                Math.min(timeoutMs, Math.max(500L, context.modelRemainingMillis())));
        if (node == null || !node.isObject()) {
            return Optional.empty();
        }
        String text = node.path("text").asText("").trim();
        if (text.isBlank()) {
            return Optional.empty();
        }
        String conclusion = node.path("conclusion").asText("").trim();
        JsonNode claimNode = node.path("conditionClaim");
        String conditionClaim = claimNode.isMissingNode() || claimNode.isNull()
                || "null".equalsIgnoreCase(claimNode.asText()) || claimNode.asText().isBlank()
                ? null : claimNode.asText().trim();

        Set<String> cited = new LinkedHashSet<>();
        JsonNode citedNode = node.path("citedNumbers");
        if (citedNode.isArray()) {
            citedNode.forEach(item -> {
                String v = item == null ? "" : item.asText("").trim();
                if (!v.isBlank()) {
                    cited.add(v);
                }
            });
        }
        return Optional.of(new AiV2Models.NarrativeDraft(
                text,
                conclusion,
                previous == null ? "v2-corrected" : previous.provider(),
                cited,
                previous == null ? Set.of() : previous.taskIds(),
                conditionClaim,
                previous == null ? List.of() : previous.actions()));
    }

    private boolean canInvoke(AiRunContext context, AiExecutionState state) {
        if (context == null || (state != null && !state.usable())) {
            return false;
        }
        return !context.cancelled()
                && context.modelRemainingMillis() > 0
                && context.requestRemainingMillis() > 0
                && context.modelCalls() < context.maxModelCalls();
    }
}
