package com.xiaomi.eagle.test.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.xiaomi.eagle.ai.AiOutputValidator;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.AiToolService;
import com.xiaomi.eagle.ai.agentscope.AgentScopeAiAnalyzer;
import com.xiaomi.eagle.ai.agentscope.AgentScopeModelFactory;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.platform.ai.AgentAskRequest;
import com.xiaomi.eagle.platform.ai.AgentAskResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 工具问答真链路：假模型先要工具，再基于工具结果输出草稿。
 *
 * <p>验证点：模型确实通过 AgentScope Toolkit 调到了 Java 工具；工具结果以 e1 进证据；
 * 占位符由 Java 渲染；最终响应带 toolCalls 和 metrics。
 */
class AgentScopeToolCallTest {

    private HttpServer server;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicInteger calls = new AtomicInteger();

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void modelCallsJavaToolThenAnswersWithEvidence() throws Exception {
        AiToolService toolService = mock(AiToolService.class);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("startDate", "2026-11-13");
        data.put("endDate", "2026-11-13");
        data.put("today", Map.of("totalComments", 180, "badRate", 27.22, "badCount", 49));
        when(toolService.invoke(eq("get_overview"), anyMap())).thenReturn(data);

        startFakeModel();

        AiProperties props = new AiProperties();
        props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.setApiKey("test-key");
        props.setModel("deepseek-chat");
        AgentScopeAiAnalyzer analyzer = new AgentScopeAiAnalyzer(
                props, new AgentScopeModelFactory(props),
                new com.xiaomi.eagle.ai.prompt.AiPromptComposer(),
                new com.xiaomi.eagle.ai.conversation.AiRunCoordinator(2, 2, 100, 20000, 25000, 3, 4),
                toolService, new AiOutputValidator(), mapper, new com.xiaomi.eagle.ai.routing.RouteExecutionPolicy());

        AgentAskRequest request = new AgentAskRequest();
        request.setText("今天整体舆情怎么样？");
        request.setDate("2026-11-13");
        AgentAskRequest.Dataset dataset = new AgentAskRequest.Dataset();
        dataset.setStartDate("2026-10-15");
        dataset.setEndDate("2026-11-13");
        dataset.setDefaultScanDate("2026-11-13");
        request.setDataset(dataset);

        List<Map<String, Object>> events = new java.util.ArrayList<>();
        AiRunContext ctx = new AiRunContext("req-1", "owner", "s-1",
                System.currentTimeMillis(), 20000, 3, 4, events::add);
        AgentAskResponse response = analyzer.ask(request, ctx);

        assertEquals("OK", response.getStatus(), "工具结果应能支撑一条校验通过的答案");
        assertTrue(response.getConclusion().contains("27.22"), response.getConclusion());
        assertEquals(1, response.getToolCalls().size());
        assertEquals("get_overview", response.getToolCalls().get(0).getName());
        assertTrue(ctx.evidence().items().size() >= 1);
        assertEquals(180, ((Number) response.getMetrics().get("totalComments")).intValue());

        // 工具过程事件必须真实来自桥接层，且序号只由一个 context 递增。
        List<String> names = events.stream().map(e -> String.valueOf(e.get("event"))).toList();
        assertTrue(names.contains("tool_started"), "必须发出 tool_started，实际 " + names);
        assertTrue(names.contains("tool_finished"), "必须发出 tool_finished，实际 " + names);
        assertTrue(names.indexOf("tool_started") < names.indexOf("tool_finished"), "顺序必须是 started 先于 finished");
        long lastSeq = 0;
        for (Map<String, Object> e : events) {
            long seq = ((Number) e.get("seq")).longValue();
            assertTrue(seq > lastSeq, "seq 必须严格递增：" + names);
            lastSeq = seq;
        }
        AiRunContext.Snapshot snapshot = ctx.snapshot();
        assertEquals(1, snapshot.toolCalls(), "工具次数必须来自 context 真实计数");
        assertTrue(snapshot.modelCalls() >= 1, "至少发生一次模型调用");
        assertEquals(1, snapshot.toolTrace().size());
    }

    private void startFakeModel() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int n = calls.incrementAndGet();
            String message;
            if (n == 1) {
                message = """
                        {"role":"assistant","content":null,"tool_calls":[
                          {"id":"call_1","type":"function","function":{"name":"get_overview","arguments":"{\\"date\\":\\"2026-11-13\\"}"}}
                        ]}
                        """;
            } else {
                Map<String, Object> draft = new LinkedHashMap<>();
                draft.put("status", "OK");
                draft.put("intent", "OVERVIEW");
                draft.put("riskLevel", "medium");
                Map<String, Object> conclusion = new LinkedHashMap<>();
                conclusion.put("text", "当日差评率 {{e1:/today/badRate}}%");
                conclusion.put("evidenceIds", List.of("e1"));
                conclusion.put("metricRefs", List.of());
                draft.put("conclusion", conclusion);
                draft.put("evidence", List.of(Map.of(
                        "text", "当日评论 {{e1:/today/totalComments}} 条，差评 {{e1:/today/badCount}} 条",
                        "evidenceIds", List.of("e1"), "metricRefs", List.of())));
                Map<String, Object> impact = new LinkedHashMap<>();
                impact.put("text", "若继续上升需要核对原话");
                impact.put("evidenceIds", List.of("e1"));
                impact.put("metricRefs", List.of());
                draft.put("impact", impact);
                draft.put("causes", List.of());
                draft.put("actionIds", List.of());
                Map<String, Object> msg = new LinkedHashMap<>();
                msg.put("role", "assistant");
                msg.put("content", mapper.writeValueAsString(draft));
                message = mapper.writeValueAsString(msg);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("id", "chatcmpl-" + n);
            payload.put("object", "chat.completion");
            payload.put("created", 1);
            payload.put("model", "deepseek-chat");
            Map<String, Object> choice = new LinkedHashMap<>();
            choice.put("index", 0);
            choice.put("message", mapper.readValue(message, Map.class));
            choice.put("finish_reason", n == 1 ? "tool_calls" : "stop");
            payload.put("choices", List.of(choice));
            payload.put("usage", Map.of("prompt_tokens", 10, "completion_tokens", 20, "total_tokens", 30));
            byte[] out = mapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("Connection", "close");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
            System.out.println("FAKE_MODEL_CALL " + n + " path=" + exchange.getRequestURI() + " len=" + body.length());
            } catch (Exception ex) {
                ex.printStackTrace();
                try { exchange.sendResponseHeaders(500, -1); } catch (Exception ignored) { }
                exchange.close();
            }
        });
        server.start();
    }
}
