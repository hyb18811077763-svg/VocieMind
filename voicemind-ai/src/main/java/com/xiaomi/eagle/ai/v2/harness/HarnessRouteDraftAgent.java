package com.xiaomi.eagle.ai.v2.harness;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.AiV2Models.RouteProposal;
import com.xiaomi.eagle.ai.v2.AiV2Router;
import com.xiaomi.eagle.ai.v2.spring.V2RouterAgent;

/**
 * Harness 阶段一（需求理解与 RouteDraft 输出）：
 * <ul>
 *   <li>严格隔离：不注册任何业务工具、不委派任何 Subagent，保证 toolCalls 零增长；</li>
 *   <li>产出受限的 {@link RouteProposal} 草案，由确定性的 G2（RouteScopeGate）校验权限、解析范围后签发 {@code RoutePlan}；</li>
 *   <li>支持通过 {@code eagle.ai.v2.harness-router-enabled=false} 一键回退原 {@link V2RouterAgent}。</li>
 * </ul>
 */
public class HarnessRouteDraftAgent implements AiV2Router {

    private final V2RouterAgent delegate;

    public HarnessRouteDraftAgent(V2RouterAgent delegate) {
        this.delegate = delegate;
    }

    @Override
    public RouteProposal route(String question, String history, AiV2Models.RouteIntent baseIntent,
                               AiV2Models.ClarificationDraft pendingDraft,
                               AiRunContext context, AiExecutionState state) {
        int toolsBefore = context == null ? 0 : context.toolCalls();
        int attemptsBefore = state == null ? 0 : state.attempts().size();
        RouteProposal raw = delegate.route(question, history, baseIntent, pendingDraft, context, state);
        if (context != null && context.toolCalls() != toolsBefore) {
            throw new IllegalStateException("Harness 阶段一禁止调用业务工具 toolCallsBefore="
                    + toolsBefore + " after=" + context.toolCalls());
        }
        if (state != null && state.attempts().size() != attemptsBefore) {
            throw new IllegalStateException("Harness 阶段一禁止发起工具或专家委派 attemptsBefore="
                    + attemptsBefore + " after=" + state.attempts().size());
        }
        if (raw == null) {
            return null;
        }
        String stageSource = "HARNESS_DRAFT_" + raw.source();
        return new RouteProposal(
                raw.action(),
                raw.task(),
                raw.conditional(),
                raw.candidateSku(),
                raw.candidateCategory(),
                raw.candidateKeyword(),
                raw.startDate(),
                raw.endDate(),
                raw.days(),
                raw.missingFields(),
                raw.clarificationQuestion(),
                stageSource
        );
    }
}
