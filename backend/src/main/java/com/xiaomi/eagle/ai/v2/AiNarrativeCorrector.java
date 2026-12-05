package com.xiaomi.eagle.ai.v2;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;

import java.util.Optional;

/**
 * 阶段 IV 有限模型纠正端口：G4 校验失败且仍有预算时，仅复用 {@link AiV2Models.TrustedFacts}
 * 重新生成符合门禁约束的文本，禁止再次调用工具或查询 ES。
 */
public interface AiNarrativeCorrector {

    Optional<AiV2Models.NarrativeDraft> correct(AiV2Models.PinnedRoute route,
                                                AiV2Models.TrustedFacts facts,
                                                AiV2Models.NarrativeDraft previous,
                                                AiV2Models.GateReport report,
                                                AiRunContext context, AiExecutionState state);
}
