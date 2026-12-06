package com.xiaomi.eagle.ai.v2.spring;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.v2.AiAnswerEngine;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.metrics.MetricContract;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 无有效授权上下文时的显式降级引擎（绝不伪造未验证统计口径）。
 */
@Component
public class LegacyAiAnswerEngine implements AiAnswerEngine {

    @Override
    public AiV2Models.EngineAnswer answer(AiV2Models.EngineRequest request,
                                          AiRunContext context,
                                          AiExecutionState state) {
        return new AiV2Models.EngineAnswer(
                null,
                "unpinned-degraded",
                "DEGRADED",
                Map.of("summary", "未锁定授权商品或数据集范围，无法基于 L6 权威口径回答，请补充具体商品或时间范围。"),
                Set.of(),
                List.of(),
                Map.of(),
                List.of(),
                Set.of(),
                List.of(),
                List.of("UNPINNED_CONTEXT"),
                MetricContract.VERSION,
                null,
                "UNPINNED_CONTEXT",
                null,
                null
        );
    }
}
