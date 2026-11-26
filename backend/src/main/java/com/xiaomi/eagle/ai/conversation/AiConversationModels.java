package com.xiaomi.eagle.ai.conversation;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** 会话对外 DTO：前端只认这些结构，不暴露实体和模型原始文本。 */
public final class AiConversationModels {

    private AiConversationModels() {
    }

    public record SessionView(String id, String title, LocalDate businessDate, String datasetVersion,
                              JsonNode context, Instant createdAt, Instant updatedAt) {
    }

    public record ChatMessage(String id, String role, String requestId, JsonNode content, Instant createdAt) {
    }

    public record SessionDetail(SessionView session, List<ChatMessage> messages) {
    }

    public record PageView<T>(List<T> items, int page, int size, long total) {
    }

    /** 发消息请求体；requestId 由客户端生成，用于幂等与去重。 */
    public record SendMessage(String requestId, String text, LocalDate date, JsonNode context) {
    }

    public record RunSummary(String id, String requestId, String state, String provider, String model,
                             Instant startedAt, Instant finishedAt, Long elapsedMs, Integer modelCalls,
                             Integer toolCalls, String fallbackReason, String errorCode,
                             List<String> tools, List<String> dataSources) {
    }

    /** 单次运行详情：断线恢复时前端按 requestId 查这一份。 */
    public record RunDetail(String id, String requestId, String sessionId, String state, String provider,
                            String model, String fallbackReason, String errorCode, JsonNode answer,
                            Integer modelCalls, Integer toolCalls, List<String> tools,
                            List<String> dataSources,
                            Integer inputTokens, Integer outputTokens,
                            Instant startedAt, Instant finishedAt, Long elapsedMs) {
    }

    public record RunStats(long total, long aiSucceeded, long ruleFallback, long failed, long cancelled,
                           double avgElapsedMs, long p95ElapsedMs, int inputTokens, int outputTokens,
                           int usageMissing) {
    }
}
