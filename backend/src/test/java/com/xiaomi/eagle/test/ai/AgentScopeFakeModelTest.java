package com.xiaomi.eagle.test.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.xiaomi.eagle.ai.AiOutputValidator;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.agentscope.AgentScopeAiAnalyzer;
import com.xiaomi.eagle.ai.agentscope.AgentScopeModelFactory;
import com.xiaomi.eagle.platform.ai.AnalyzeRequest;
import com.xiaomi.eagle.platform.ai.AnalyzeResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 真实 SDK + 本地假模型：验证请求 URL、DeepSeek 格式和结构化输出解析。
 *
 * <p>假服务只记录请求体并返回固定 completion，不使用任何真实 key；
 * 这样测的是 AgentScope 的调用链，而不是「手写 HTTP 循环」。
 */
class AgentScopeFakeModelTest {

    private HttpServer server;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicReference<String> lastBody = new AtomicReference<>("");

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void analyzeUsesSdkAndRendersPlaceholders() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastBody.set(body);
            String answer = mapper.writeValueAsString(Map.of(
                    "id", "chatcmpl-test",
                    "object", "chat.completion",
                    "created", 1,
                    "model", "deepseek-chat",
                    "choices", List.of(Map.of(
                            "index", 0,
                            "message", Map.of("role", "assistant", "content", """
                                    {"status":"OK","intent":"OVERVIEW","riskLevel":"high",
                                     "conclusion":{"text":"优先跟进 精华A，差评率 {{e1:/prioritySku/badRate}}%","evidenceIds":["e1"],"metricRefs":[]},
                                     "evidence":[{"text":"当日差评 {{e1:/prioritySku/badCount}} 条，样本 {{e1:/prioritySku/total}} 条","evidenceIds":["e1"],"metricRefs":[]}],
                                     "impact":{"text":"若不处理，差评会继续集中","evidenceIds":["e1"],"metricRefs":[]},"causes":[],"actionIds":[]}
                                    """),
                            "finish_reason", "stop")),
                    "usage", Map.of("prompt_tokens", 10, "completion_tokens", 20, "total_tokens", 30)));
            byte[] out = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        AiProperties props = new AiProperties();
        props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.setEndpointPath("/v1/chat/completions");
        props.setApiKey("test-key");
        props.setModel("deepseek-chat");

        AgentScopeAiAnalyzer analyzer = new AgentScopeAiAnalyzer(
                props, new AgentScopeModelFactory(props),
                new com.xiaomi.eagle.ai.prompt.AiPromptComposer(),
                new com.xiaomi.eagle.ai.conversation.AiRunCoordinator(2, 2, 100, 20000, 25000, 3, 4),
                null, new AiOutputValidator(), mapper, new com.xiaomi.eagle.ai.routing.RouteExecutionPolicy());

        Map<String, Object> priority = new LinkedHashMap<>();
        priority.put("sku", "精华A");
        priority.put("badRate", 60.0);
        priority.put("badCount", 18);
        priority.put("total", 30);
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("prioritySku", priority);
        facts.put("today", Map.of("badRate", 27.22, "totalComments", 180));

        AnalyzeRequest request = new AnalyzeRequest();
        request.setTaskType("QA");
        request.setFacts(facts);
        AnalyzeResponse response = analyzer.analyze(request);

        assertEquals("OK", response.getStatus(), "假模型应返回可解析的结构化草稿 err=" + response.getError());
        assertNotNull(response.getConclusion());
        assertEquals("优先跟进 精华A，差评率 60%", response.getConclusion());
        System.out.println("REQUEST_URL_OK body=" + lastBody.get());
    }
}
