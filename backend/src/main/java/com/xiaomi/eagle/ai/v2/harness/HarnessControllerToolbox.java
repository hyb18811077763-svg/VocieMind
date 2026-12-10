package com.xiaomi.eagle.ai.v2.harness;

import com.xiaomi.eagle.ai.v2.spring.V2L6Toolbox;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

/**
 * 原生 {@code HarnessAgent} 阶段二主控专用收口工具集：
 * 仅允许主控在收集完子专家登记到 {@link ResultRegistry} 的事实引用后调用一次 {@code finalize_answer}，
 * 叶子专家不挂载该工具，防止单个子专家提前锁定整次请求结论。
 */
public class HarnessControllerToolbox {

    private final V2L6Toolbox delegate;

    public HarnessControllerToolbox(V2L6Toolbox delegate) {
        this.delegate = delegate;
    }

    @Tool(name = "finalize_answer", description = "汇总已委派专家在 ResultRegistry 登记的事实后，提交最终结构化分析草稿")
    public String finalizeAnswer(
            @ToolParam(name = "answer", required = true, description = "整合全部权威指标与证据后的分析正文") String answer,
            @ToolParam(name = "conclusion", required = false, description = "一句话核心结论") String conclusion,
            @ToolParam(name = "evidence_ids", required = false, description = "引用的真实评论证据ID，逗号分隔") String evidenceIds,
            @ToolParam(name = "condition_claim", required = false, description = "条件规则T002状态（如 TRIGGERED/NOT_TRIGGERED/UNDETERMINED）") String conditionClaim,
            @ToolParam(name = "status", required = false, description = "OK 或 PARTIAL") String status) {
        return delegate.finalizeAnswer(answer, conclusion, evidenceIds, conditionClaim, status);
    }
}
