package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.agentscope.ToolMessageProtocol;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 模型协议守卫：缺失的 tool 响应必须按原 tool_call_id 补齐。 */
class ToolMessageProtocolTest {

    @Test
    void missingToolResultIsSynthesizedWithSameId() {
        Msg assistant = Msg.builderForRole(MsgRole.ASSISTANT)
                .content(List.of(
                        new ToolUseBlock("call-1", "summarize_metrics", Map.of()),
                        new ToolUseBlock("call-2", "get_negative_reasons", Map.of())))
                .build();
        Msg toolOne = Msg.builderForRole(MsgRole.TOOL)
                .name("tool")
                .content(ToolResultBlock.error("call-1", "ok"))
                .build();

        List<Msg> repaired = ToolMessageProtocol.ensureToolResponses(List.of(assistant, toolOne));

        assertEquals(3, repaired.size());
        assertEquals(MsgRole.TOOL, repaired.get(2).getRole());
        List<ToolResultBlock> results = repaired.get(2).getContentBlocks(ToolResultBlock.class);
        assertTrue(results.stream().anyMatch(r -> "call-2".equals(r.getId())));
    }

    @Test
    void completeGroupIsUntouched() {
        Msg assistant = Msg.builderForRole(MsgRole.ASSISTANT)
                .content(new ToolUseBlock("call-1", "summarize_metrics", Map.of())).build();
        Msg tool = Msg.builderForRole(MsgRole.TOOL).name("tool")
                .content(ToolResultBlock.error("call-1", "ok")).build();
        List<Msg> repaired = ToolMessageProtocol.ensureToolResponses(List.of(assistant, tool));
        assertEquals(2, repaired.size());
    }
}
