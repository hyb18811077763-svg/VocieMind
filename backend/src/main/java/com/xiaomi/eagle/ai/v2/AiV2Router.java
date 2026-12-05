package com.xiaomi.eagle.ai.v2;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;

/**
 * 阶段 I 路由端口：在 G2 审批前识别自然语言意图、补参/取消/新问题信号与候选范围。
 *
 * <p>路由不查询 ES、不授予权限，其产出 {@link AiV2Models.RouteProposal} 是不可信候选，
 * 必须交由 {@link RouteScopeGate}（G2 + L6 ProductService）审批与冻结。
 */
public interface AiV2Router {

    AiV2Models.RouteProposal route(String question, String history,
                                   AiV2Models.RouteIntent baseIntent,
                                   AiV2Models.ClarificationDraft pendingDraft,
                                   AiRunContext context, AiExecutionState state);
}
