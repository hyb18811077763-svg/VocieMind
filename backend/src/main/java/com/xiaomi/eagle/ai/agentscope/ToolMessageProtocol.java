package com.xiaomi.eagle.ai.agentscope;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 模型消息协议守卫：每条带 tool_calls 的 assistant 消息后面，必须紧跟每个 tool_call_id 的 tool 响应。
 *
 * <p>真实模型曾因「insufficient tool messages following tool_calls message」返回 400。
 * 工具失败、超时、取消、上下文压缩或并发结果关联都可能让调用组不完整；这里在最终序列化前
 * 为缺失的 ID 补一条结构化失败 tool 响应，保证协议完整，同时保留原 ID 供模型关联。
 */
@Slf4j
public final class ToolMessageProtocol {

    private ToolMessageProtocol() {
    }

    public static List<Msg> ensureToolResponses(List<Msg> messages) {
        if (messages == null || messages.isEmpty()) {
            return messages;
        }
        List<Msg> out = new ArrayList<>(messages.size() + 2);
        int repaired = 0;
        for (int i = 0; i < messages.size(); i++) {
            Msg message = messages.get(i);
            out.add(message);
            if (message == null || message.getRole() != MsgRole.ASSISTANT) {
                continue;
            }
            List<ToolUseBlock> uses = message.getContentBlocks(ToolUseBlock.class);
            if (uses == null || uses.isEmpty()) {
                continue;
            }
            Set<String> expected = new LinkedHashSet<>();
            for (ToolUseBlock use : uses) {
                if (use != null && use.getId() != null && !use.getId().isBlank()) {
                    expected.add(use.getId());
                }
            }
            if (expected.isEmpty()) {
                continue;
            }
            Set<String> responded = new LinkedHashSet<>();
            int j = i + 1;
            while (j < messages.size()) {
                Msg next = messages.get(j);
                if (next == null || next.getRole() != MsgRole.TOOL) {
                    break;
                }
                out.add(next);
                List<ToolResultBlock> results = next.getContentBlocks(ToolResultBlock.class);
                if (results != null) {
                    for (ToolResultBlock result : results) {
                        if (result != null && result.getId() != null) {
                            responded.add(result.getId());
                        }
                    }
                }
                j++;
            }
            for (String id : expected) {
                if (!responded.contains(id)) {
                    // 工具没有结果（异常/超时/被裁剪）：补结构化失败响应，ID 必须与原调用一致。
                    out.add(Msg.builderForRole(MsgRole.TOOL)
                            .name("tool")
                            .content(ToolResultBlock.error(id, "TOOL_RESULT_MISSING: 工具未返回结果，本轮按缺失处理"))
                            .build());
                    repaired++;
                }
            }
            i = j - 1;
        }
        if (repaired > 0) {
            log.warn("ai.protocol repaired incomplete tool_calls={} messages={}->{}",
                    repaired, messages.size(), out.size());
        }
        return out;
    }
}
