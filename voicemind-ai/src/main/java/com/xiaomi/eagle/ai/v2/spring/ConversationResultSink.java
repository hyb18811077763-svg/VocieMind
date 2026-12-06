package com.xiaomi.eagle.ai.v2.spring;

import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import com.xiaomi.eagle.ai.v2.AiRequestRecord;
import com.xiaomi.eagle.ai.v2.AiResultSink;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AI 服务轻量级会话历史与结果沉淀器（不直接耦合单体 AiConversationRepository）。
 */
@Slf4j
@Component
public class ConversationResultSink implements AiResultSink {

    private final Map<String, Deque<String>> historyBuffer = new ConcurrentHashMap<>();

    @Override
    public void appendUserMessage(AiRequestRecord record, AiConfigSnapshot snapshot) {
        if (record == null || record.getSessionId() == null) {
            return;
        }
        Deque<String> deque = historyBuffer.computeIfAbsent(record.getSessionId(), k -> new ArrayDeque<>());
        synchronized (deque) {
            deque.addLast("USER: " + (record.getQuestion() == null ? "" : record.getQuestion()));
            while (deque.size() > 20) {
                deque.removeFirst();
            }
        }
    }

    @Override
    public String history(String sessionId, AiRuntimeSettings settings) {
        if (sessionId == null) {
            return "";
        }
        Deque<String> deque = historyBuffer.get(sessionId);
        if (deque == null || deque.isEmpty()) {
            return "";
        }
        int maxRounds = settings == null ? 5 : Math.max(1, settings.historyTurns());
        int maxItems = maxRounds * 2;
        StringBuilder sb = new StringBuilder();
        synchronized (deque) {
            int skip = Math.max(0, deque.size() - maxItems);
            int idx = 0;
            for (String line : deque) {
                if (idx++ < skip) continue;
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(line);
            }
        }
        return sb.toString();
    }

    @Override
    public boolean complete(AiRequestRecord record, Map<String, Object> answerPayload,
                            String text, Map<String, Object> extra) {
        if (record != null && record.getSessionId() != null && text != null) {
            Deque<String> deque = historyBuffer.computeIfAbsent(record.getSessionId(), k -> new ArrayDeque<>());
            synchronized (deque) {
                deque.addLast("ASSISTANT: " + text);
                while (deque.size() > 20) {
                    deque.removeFirst();
                }
            }
        }
        return true;
    }

    @Override
    public void finish(AiRequestRecord record, String state, String errorCode, String reason) {
        log.debug("ai request finished id={} state={} code={}",
                record == null ? null : record.getId(), state, errorCode);
    }
}
