package com.xiaomi.eagle.ai.prompt;

import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 提示词组装器：固定任务定义 → 远端业务措辞（role/guidance/examples）→ 固定协议。
 *
 * <p>顺序有意为之：先让模型知道自己在流程里的位置，再读可调的业务指导，最后读不可协商的协议。
 * 但这不构成「靠顺序防注入」的保证——真正的防线仍是 {@code AiOutputValidator} 与 Java 渲染。
 *
 * <p>不做模板引擎：远端文本原样拼进去，不解析 SpEL/Mustache，也不替换 {{e1:...}} 占位符；
 * 用户问题、工具结果、facts 仍由 Java 序列化后追加。
 */
@Component
public class AiPromptComposer {

    public String composeAgent(AiConfigSnapshot snapshot) {
        return compose(AiPromptProtocol.AGENT_TASK, snapshot, true) + AiPromptProtocol.AGENT;
    }

    public String composeAnalysis(AiConfigSnapshot snapshot) {
        return compose(AiPromptProtocol.ANALYSIS_TASK, snapshot, false) + AiPromptProtocol.ANALYSIS;
    }

    private String compose(String task, AiConfigSnapshot snapshot, boolean agent) {
        StringBuilder sb = new StringBuilder(task);
        AiPromptBundle bundle = snapshot == null ? null : snapshot.promptBundle();
        if (bundle == null) {
            return sb.toString();
        }
        String role = agent ? bundle.agentRole() : bundle.analysisRole();
        String guidance = agent ? bundle.agentGuidance() : bundle.analysisGuidance();
        String examples = agent ? bundle.agentExamples() : bundle.analysisExamples();
        sb.append("\n【业务角色】\n").append(safe(role)).append('\n');
        sb.append("\n【业务指导】\n").append(safe(guidance)).append('\n');
        if (StringUtils.hasText(examples)) {
            sb.append("\n【业务示例】\n").append(examples.trim()).append('\n');
        }
        return sb.toString();
    }

    private String safe(String text) {
        return text == null ? "" : text.trim();
    }
}
