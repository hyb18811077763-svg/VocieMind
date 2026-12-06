package com.xiaomi.eagle.ai.v2.harness;

import com.xiaomi.eagle.ai.v2.AiV2Models;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * G2 审批签发的不可变执行计划 {@code RoutePlan v1/v2}。
 */
public record RoutePlan(
        int planVersion,
        ExecutionMode mode,
        Set<ExpertRole> allowedExperts,
        Set<String> allowedTools,
        boolean writeAuthorized,
        boolean onDemandReportIntent,
        AiV2Models.PinnedRoute pinnedRoute,
        ExecutionBudget budget,
        String reason
) {
    public RoutePlan {
        allowedExperts = allowedExperts == null ? Set.of() : Set.copyOf(allowedExperts);
        allowedTools = allowedTools == null ? Set.of() : Set.copyOf(allowedTools);
        reason = reason == null ? "G2_APPROVED" : reason;
    }

    public boolean allowsExpert(ExpertRole role) {
        return role != null && allowedExperts.contains(role);
    }

    public boolean allowsTool(String toolName) {
        return toolName != null && allowedTools.contains(toolName);
    }

    /** 增量授权升级（RoutePlan v1 -> v2）：仅允许由 G2 门禁追加只读/写权限与原因。 */
    public RoutePlan upgradeToV2(Set<ExpertRole> extraExperts, Set<String> extraTools,
                                 boolean grantWrite, String upgradeReason) {
        Set<ExpertRole> experts = new LinkedHashSet<>(allowedExperts);
        if (extraExperts != null) {
            experts.addAll(extraExperts);
        }
        Set<String> tools = new LinkedHashSet<>(allowedTools);
        if (extraTools != null) {
            tools.addAll(extraTools);
        }
        return new RoutePlan(planVersion + 1, mode, experts, tools,
                writeAuthorized || grantWrite, onDemandReportIntent,
                pinnedRoute, budget, upgradeReason == null ? "G2_INCREMENTAL_UPGRADE" : upgradeReason);
    }
}
