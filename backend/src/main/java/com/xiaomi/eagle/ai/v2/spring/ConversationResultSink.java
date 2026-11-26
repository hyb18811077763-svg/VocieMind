package com.xiaomi.eagle.ai.v2.spring;

import com.xiaomi.eagle.ai.conversation.AiConversationService;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import com.xiaomi.eagle.ai.v2.AiRequestRecord;
import com.xiaomi.eagle.ai.v2.AiResultSink;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 与既有会话/运行表的桥：V2 仍写原来的 AiConversationMessage 与 AiAgentRun。
 *
 * <p>不新建消息表的原因：断线重连、历史窗口、运行详情页已经有一套经过验证的读写路径，
 * 复制一份只会让「同一个请求有两种历史」。
 */
@Slf4j
@Component
public class ConversationResultSink implements AiResultSink {

    private final AiConversationService conversations;

    public ConversationResultSink(AiConversationService conversations) {
        this.conversations = conversations;
    }

    @Override
    public void appendUserMessage(AiRequestRecord record, AiConfigSnapshot snapshot) {
        try {
            if (conversations.findRun(record.getOwnerHash(), record.getRequestId()).isEmpty()) {
                conversations.startRun(record.getOwnerHash(), record.getSessionId(), record.getRequestId(),
                        record.getDigest(), snapshot);
            }
        } catch (RuntimeException e) {
            // 并发重启可能重复建运行：唯一约束已经保证只有一条，这里不影响执行。
            log.info("ai.v2 startRun skipped requestId={} type={}", record.getRequestId(),
                    e.getClass().getSimpleName());
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("text", record.getQuestion());
            payload.put("date", record.getBusinessDate());
            conversations.appendMessage(record.getSessionId(), record.getRequestId(), "USER", payload);
        } catch (IllegalStateException e) {
            log.info("ai.v2 duplicate user message requestId={}", record.getRequestId());
        }
    }

    @Override
    public String history(String sessionId, AiRuntimeSettings settings) {
        return conversations.history(sessionId, settings);
    }

    @Override
    public boolean complete(AiRequestRecord record, Map<String, Object> answerPayload, String text,
                            Map<String, Object> extra) {
        Object fallback = answerPayload == null ? null : answerPayload.get("fallbackReason");
        return conversations.completeSuccess(record.getOwnerHash(), record.getSessionId(),
                record.getRequestId(), answerPayload, text, extra,
                fallback == null ? null : String.valueOf(fallback));
    }

    @Override
    public void finish(AiRequestRecord record, String state, String errorCode, String reason) {
        if (conversations.findRun(record.getOwnerHash(), record.getRequestId()).isEmpty()) {
            return;
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("errorCode", errorCode);
        extra.put("provider", "unknown");
        conversations.finishRun(record.getOwnerHash(), record.getRequestId(), state, null, extra, reason);
    }
}
