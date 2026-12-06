package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReportAnalysisServiceTest {

    @Test
    void missingModelDoesNotReturnAnalysisEligibleForFullReport() {
        var configService = mock(ReportConfigService.class);
        var analysis = new ReportAnalysisService(configService, new ObjectMapper());
        var config = new ReportConfig("cfg", "prompt", "local", "deepseek-chat", 0, 500,
                3000, 1, 1, 7, 0.15, 0.05, "只输出 JSON", "local");
        var result = analysis.analyze(Map.of("metrics", Map.of("T", 10)), "weekly-1", List.of(), config);
        assertThat(result.analysis()).isNull();
        assertThat(result.error()).isEqualTo("REPORT_MODEL_UNAVAILABLE");
    }

    @Test
    void agentScopeUsesFrozenSnapshotAndConfiguredModelWithoutBusinessTools() throws Exception {
        var mapper = new ObjectMapper();
        var received = new AtomicReference<com.fasterxml.jackson.databind.JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                received.set(mapper.readTree(exchange.getRequestBody()));
                var content = mapper.writeValueAsString(Map.of(
                        "summary", "已冻结 10 条评论", "trend", "平稳", "risks", List.of(),
                        "evidenceIds", List.of(), "suggestions", List.of()));
                byte[] response = mapper.writeValueAsBytes(Map.of(
                        "id", "completion-weekly", "object", "chat.completion", "created", 1,
                        "model", "deepseek-chat",
                        "choices", List.of(Map.of("index", 0, "finish_reason", "stop",
                                "message", Map.of("role", "assistant", "content", content))),
                        "usage", Map.of("prompt_tokens", 10, "completion_tokens", 10, "total_tokens", 20)));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            var configService = mock(ReportConfigService.class);
            when(configService.getDeepseekApiKey()).thenReturn("fixture-key");
            when(configService.getDeepseekBaseUrl()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
            var config = new ReportConfig("cfg", "prompt", "local", "deepseek-chat", 0, 500,
                    5000, 1, 1, 7, 0.15, 0.05, "只输出 JSON", "local");
            var result = new ReportAnalysisService(configService, mapper).analyze(
                    Map.of("metrics", Map.of("T", 10)), "weekly-2", List.of("核对证据"), config);
            assertThat(result.error()).isNull();
            assertThat(result.analysis().summary()).isEqualTo("已冻结 10 条评论");
            assertThat(received.get().path("model").asText()).isEqualTo("deepseek-chat");
            assertThat(received.get().path("messages").toString()).contains("previousValidationErrors");
            assertThat(received.get().path("tools").isEmpty()).isTrue();
        } finally {
            server.stop(0);
        }
    }

}
