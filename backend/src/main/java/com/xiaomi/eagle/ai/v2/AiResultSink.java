package com.xiaomi.eagle.ai.v2;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;

import java.util.Map;

/**
 * 与既有会话/运行记录的桥：V2 不另建消息体系，成功仍写 ASSISTANT 消息与运行记录。
 *
 * <p>此端口存在的意义是让内核可离线单测：生产实现委托 {@code AiConversationService}，
 * 测试实现只记录「写了几次、终态是什么」。
 */
public interface AiResultSink {

    /** USER 消息必须先落库，断线后用户仍能在会话里看到自己问过什么。 */
    void appendUserMessage(AiRequestRecord record, AiConfigSnapshot snapshot);

    /** 滑动窗口历史（轮数/字符上限来自请求快照）。 */
    String history(String sessionId, AiRuntimeSettings settings);

    /** 带当前请求的上下文组装（默认退回会话级历史，测试实现无需改动）。 */
    default String history(AiRequestRecord record, AiRuntimeSettings settings) {
        return record == null ? "" : history(record.getSessionId(), settings);
    }

    /**
     * 成功收尾：写 ASSISTANT 消息 + 运行记录 SUCCEEDED。
     *
     * @return false 表示运行已被取消/删除抢占 —— 调用方不得再发 completed
     */
    boolean complete(AiRequestRecord record, Map<String, Object> answerPayload, String text,
                     Map<String, Object> extra);

    /** 失败/取消收尾：只写运行终态，不写成功消息。 */
    void finish(AiRequestRecord record, String state, String errorCode, String reason);
}
