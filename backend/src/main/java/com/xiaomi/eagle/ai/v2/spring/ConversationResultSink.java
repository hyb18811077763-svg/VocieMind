package com.xiaomi.eagle.ai.v2.spring;

import com.xiaomi.eagle.ai.context.AiContextAssembler;
import com.xiaomi.eagle.ai.conversation.AiConversationService;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import com.xiaomi.eagle.ai.v2.AiRequestRecord;
import com.xiaomi.eagle.ai.v2.AiResultSink;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 单体会话桥：USER/ASSISTANT 消息落 ai_conversation_message，历史按「滚动摘要 + 有界原文」组装。
 *
 * <p>不另建消息体系：V2 请求记录只负责协议状态与幂等，会话内容仍由既有会话服务持久化，
 * 进程重启后追问仍有真实历史；摘要失败只降级为旧摘要 + 有界原文，不影响本次回答。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ConversationResultSink implements AiResultSink {

    private final AiConversationService conversations;
    private final AiContextAssembler contextAssembler;

    @Override
    public void appendUserMessage(AiRequestRecord record, AiConfigSnapshot snapshot) {
        if (record == null || record.getSessionId() == null) {
            return;
        }
        try {
            conversations.appendMessage(record.getSessionId(), record.getRequestId(), "USER",
                    Map.of("text", record.getQuestion() == null ? "" : record.getQuestion()));
        } catch (RuntimeException e) {
            // 幂等重试/并发收尾：消息已存在时保持原样，不阻断请求。
            log.debug("ai.sink user message skipped requestId={} reason={}", record.getRequestId(), e.getMessage());
        }
    }

    @Override
    public String history(String sessionId, AiRuntimeSettings settings) {
        if (sessionId == null) {
            return "";
        }
        int budget = settings == null ? 0 : settings.historyChars();
        return contextAssembler.assemble(sessionId, "", "", "", budget);
    }

    /** 内核入口：把当前请求放进固定区，摘要与近期原文按预算分配。 */
    @Override
    public String history(AiRequestRecord record, AiRuntimeSettings settings) {
        if (record == null || record.getSessionId() == null) {
            return "";
        }
        int budget = settings == null ? 0 : settings.historyChars();
        return contextAssembler.assemble(record.getSessionId(), record.getQuestion(), "", "", budget);
    }

    @Override
    public boolean complete(AiRequestRecord record, Map<String, Object> answerPayload,
                            String text, Map<String, Object> extra) {
        if (record == null || record.getSessionId() == null) {
            return true;
        }
        try {
            conversations.appendMessage(record.getSessionId(), record.getRequestId(), "ASSISTANT",
                    Map.of("text", text == null ? "" : text,
                            "answer", answerPayload == null ? Map.of() : answerPayload,
                            "provider", extra == null ? "rule"
                                    : String.valueOf(extra.getOrDefault("provider", "rule"))));
        } catch (RuntimeException e) {
            log.debug("ai.sink assistant message skipped requestId={} reason={}",
                    record.getRequestId(), e.getMessage());
        }
        contextAssembler.refreshSummary(record.getSessionId());
        return true;
    }

    @Override
    public void finish(AiRequestRecord record, String state, String errorCode, String reason) {
        log.debug("ai request finished id={} state={} code={}",
                record == null ? null : record.getId(), state, errorCode);
        if (record == null || record.getSessionId() == null) {
            return;
        }
        String message = reason == null || reason.isBlank()
                ? ("FAILED".equalsIgnoreCase(state) ? "本次问答失败，请稍后重试" : "本次问答已结束")
                : reason;
        boolean retryable = "FAILED".equalsIgnoreCase(state) && !"INTERRUPTED".equalsIgnoreCase(errorCode);
        try {
            java.util.Map<String, Object> answer = new java.util.LinkedHashMap<>();
            answer.put("answerText", message);
            answer.put("conclusion", message);
            answer.put("status", state);
            if (errorCode != null) {
                answer.put("errorCode", errorCode);
            }
            java.util.Map<String, Object> content = new java.util.LinkedHashMap<>();
            content.put("text", message);
            content.put("status", state);
            content.put("retryable", retryable);
            if (errorCode != null) {
                content.put("errorCode", errorCode);
            }
            content.put("answer", answer);
            conversations.appendMessage(record.getSessionId(), record.getRequestId(), "ASSISTANT", content);
        } catch (RuntimeException e) {
            // 成功消息已存在 / 并发终态：保留已有历史，不覆盖。
            log.debug("ai.sink failure message skipped requestId={} reason={}",
                    record.getRequestId(), e.getMessage());
        }
    }
}
