package com.xiaomi.eagle.ai.v2;

import java.util.List;

/**
 * T002（条件触发）的唯一闸门。
 *
 * <p>三态语义不能合并：
 * <ul>
 *   <li>{@code TRIGGERED}：MetricPolicy 判 TRUE 且 G3 成功预占预算 —— 条件工具真的会执行；</li>
 *   <li>{@code NOT_TRIGGERED}：策略判 FALSE，或判 TRUE 但预算/取消/deadline 不放行；</li>
 *   <li>{@code UNDETERMINED}：数据不足/查询失败，策略本身给不出结论。</li>
 * </ul>
 * 把「预算没放行」写成 UNDETERMINED 会让用户以为数据有问题，所以这里必须区分。
 */
public final class ConditionalTriggerGate {

    /** 策略结论（与 L6 MetricPolicy.Verdict 同构，避免核心层依赖 metrics 包）。 */
    public enum Truth {
        TRUE, FALSE, UNDETERMINED
    }

    public AiV2Models.ConditionalOutcome decide(String ruleId, Truth truth, String policyVersion,
                                                List<String> policyReasons, AiExecutionState state,
                                                String dataView) {
        String reason = policyReasons == null || policyReasons.isEmpty()
                ? "" : String.join("；", policyReasons);
        if (truth == null) {
            return new AiV2Models.ConditionalOutcome(ruleId, AiV2Models.ConditionalOutcome.UNDETERMINED,
                    "缺少策略结论", policyVersion, List.of());
        }
        if (truth == Truth.UNDETERMINED) {
            return new AiV2Models.ConditionalOutcome(ruleId, AiV2Models.ConditionalOutcome.UNDETERMINED,
                    reason.isBlank() ? "数据不足，无法判定是否触发" : reason, policyVersion, policyReasons);
        }
        if (truth == Truth.FALSE) {
            return new AiV2Models.ConditionalOutcome(ruleId, AiV2Models.ConditionalOutcome.NOT_TRIGGERED,
                    reason.isBlank() ? "未达到触发阈值" : reason, policyVersion, policyReasons);
        }
        if (state == null) {
            return new AiV2Models.ConditionalOutcome(ruleId, AiV2Models.ConditionalOutcome.NOT_TRIGGERED,
                    "缺少执行状态，条件工具未执行", policyVersion, policyReasons);
        }
        if (!state.tryStartTool(ruleId, dataView)) {
            String blocked = state.blockReason();
            return new AiV2Models.ConditionalOutcome(ruleId, AiV2Models.ConditionalOutcome.NOT_TRIGGERED,
                    "条件成立但 G3 未放行：" + (blocked == null ? "TOOL_BUDGET_EXHAUSTED" : blocked),
                    policyVersion, policyReasons);
        }
        state.recordTool(ruleId, true, null, dataView);
        return new AiV2Models.ConditionalOutcome(ruleId, AiV2Models.ConditionalOutcome.TRIGGERED,
                reason.isBlank() ? "条件成立，已执行条件工具" : reason, policyVersion, policyReasons);
    }
}
