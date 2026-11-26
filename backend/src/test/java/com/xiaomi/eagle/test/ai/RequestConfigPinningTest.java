package com.xiaomi.eagle.test.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.xiaomi.eagle.ai.AiOutputValidator;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.agentscope.AgentScopeAiAnalyzer;
import com.xiaomi.eagle.ai.agentscope.AgentScopeModelFactory;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.conversation.AiRunCoordinator;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.ai.prompt.AiPromptComposer;
import com.xiaomi.eagle.config.NacosAiProperties;
import com.xiaomi.eagle.platform.ai.AnalyzeRequest;
import com.xiaomi.eagle.platform.ai.AnalyzeResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 请求级版本固定：用真实 SDK + 本地假模型抓请求体，证明
 * <ol>
 *   <li>提示词、temperature、max_tokens 真的进了 HTTP 请求；</li>
 *   <li>A 请求在 V2 发布后仍用 V1（不混版本）。</li>
 * </ol>
 * 不请求真实 DeepSeek，也不用真 key。
 */
class RequestConfigPinningTest {

    private HttpServer server;
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> bodies = Collections.synchronizedList(new ArrayList<>());

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void inFlightRequestKeepsV1WhileNewRequestUsesV2() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String answer = mapper.writeValueAsString(Map.of(
                    "id", "chatcmpl-pin",
                    "object", "chat.completion",
                    "created", 1,
                    "model", "deepseek-chat",
                    "choices", List.of(Map.of("index", 0,
                            "message", Map.of("role", "assistant", "content", draft()),
                            "finish_reason", "stop")),
                    "usage", Map.of("prompt_tokens", 11, "completion_tokens", 22, "total_tokens", 33)));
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

        AiConfigManager manager = new AiConfigManager(props, new NacosAiProperties(),
                AiConfigManager.loadLocalPrompts());
        manager.applyPrompts(prompts("prompt-v1", "分析角色V1"));
        manager.applyRuntime(runtime("runtime-v1", 0.1, 512));

        AiRunCoordinator coordinator = new AiRunCoordinator(2, 2, 100, 20000, 25000, 3, 4, manager);
        AgentScopeAiAnalyzer analyzer = new AgentScopeAiAnalyzer(props,
                new AgentScopeModelFactory(props), new AiPromptComposer(), coordinator,
                null, new AiOutputValidator(), mapper, new com.xiaomi.eagle.ai.routing.RouteExecutionPolicy());

        AiRunContext ctxV1 = coordinator.newContext("req-a", "owner", null,
                System.currentTimeMillis(), null);

        // 发布 V2：只影响之后新建的上下文
        manager.applyPrompts(prompts("prompt-v2", "分析角色V2"));
        manager.applyRuntime(runtime("runtime-v2", 0.7, 1024));
        AiRunContext ctxV2 = coordinator.newContext("req-b", "owner", null,
                System.currentTimeMillis(), null);

        AnalyzeResponse first = analyzer.analyze(request(), ctxV1);
        assertEquals("OK", first.getStatus(), "V1 请求应成功 err=" + first.getError());
        AnalyzeResponse second = analyzer.analyze(request(), ctxV2);
        assertEquals("OK", second.getStatus(), "V2 请求应成功 err=" + second.getError());
        AnalyzeResponse replay = analyzer.analyze(request(), ctxV1);
        assertEquals("OK", replay.getStatus());

        assertEquals(3, bodies.size());
        String body1 = bodies.get(0);
        String body2 = bodies.get(1);
        String body3 = bodies.get(2);

        assertTrue(body1.contains("分析角色V1"), "V1 请求体必须带 V1 业务提示词");
        assertTrue(body1.contains("\"temperature\":0.1"), "V1 请求体必须带快照温度");
        assertTrue(body1.contains("\"max_tokens\":512"), "V1 请求体必须带快照输出上限");
        assertTrue(body1.contains("不可修改的协议"), "固定协议必须始终存在");

        assertTrue(body2.contains("分析角色V2"), "V2 请求体必须带 V2 业务提示词");
        assertTrue(body2.contains("\"temperature\":0.7"));
        assertTrue(body2.contains("\"max_tokens\":1024"));

        assertTrue(body3.contains("分析角色V1"), "V2 发布后旧上下文仍必须用 V1");
        assertTrue(body3.contains("\"temperature\":0.1"));
        assertTrue(!body3.contains("分析角色V2"));
    }

    private String draft() {
        return """
                {"status":"OK","intent":"OVERVIEW","riskLevel":"high",
                 "conclusion":{"text":"优先跟进 精华A，差评率 {{e1:/prioritySku/badRate}}%","evidenceIds":["e1"],"metricRefs":[]},
                 "evidence":[{"text":"当日差评 {{e1:/prioritySku/badCount}} 条，样本 {{e1:/prioritySku/total}} 条","evidenceIds":["e1"],"metricRefs":[]}],
                 "impact":{"text":"若不处理，差评会继续集中","evidenceIds":["e1"],"metricRefs":[]},
                 "causes":[],"actionIds":[]}
                """;
    }

    private AnalyzeRequest request() {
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
        return request;
    }

    private String prompts(String version, String analysisRole) {
        return """
                schemaVersion: 1
                version: "%s"
                prompts:
                  agent: {role: "角色", guidance: "指导", examples: ""}
                  analysis: {role: "%s", guidance: "分析指导", examples: ""}
                """.formatted(version, analysisRole);
    }

    private String runtime(String version, double temperature, int maxTokens) {
        return """
                schemaVersion: 1
                version: "%s"
                runtime:
                  provider: agentscope
                  agentEnabled: true
                  model: deepseek-chat
                  temperature: %.1f
                  maxOutputTokens: %d
                  modelBudgetMs: 20000
                  requestTimeoutMs: 25000
                  maxToolCalls: 3
                  maxModelCalls: 4
                  historyTurns: 10
                  historyChars: 20000
                """.formatted(version, temperature, maxTokens);
    }
}
