package com.xiaomi.eagle.test.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.agentscope.AgentScopeModelFactory;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.routing.RouteDraftParser;
import com.xiaomi.eagle.ai.routing.RouteModels;
import com.xiaomi.eagle.ai.routing.RouterAgent;
import com.xiaomi.eagle.ai.routing.RouterPromptProvider;
import com.xiaomi.eagle.config.NacosAiProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R2：证明路由真的是模型路由（不是给关键词类改个名字）。
 *
 * <p>用本机假 HTTP 模型记录真实请求体：必须是 AgentScope SDK 发出的、带路由任务书、
 * **没有 tools**、只调用一次；模型返回非法 JSON 时必须有受控失败，不能循环让模型修复。
 */
class RouterAgentFakeModelTest {

    private HttpServer server;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicReference<String> lastBody = new AtomicReference<>("");
    private final AtomicInteger requests = new AtomicInteger();

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private AiProperties props(int port) {
        AiProperties props = new AiProperties();
        props.setBaseUrl("http://127.0.0.1:" + port);
        props.setEndpointPath("/v1/chat/completions");
        props.setApiKey("test-key");
        props.setModel("deepseek-chat");
        props.setAgentEnabled(true);
        props.setProvider("agentscope");
        return props;
    }

    private void serve(String content) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requests.incrementAndGet();
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String answer = mapper.writeValueAsString(Map.of(
                    "id", "chatcmpl-router",
                    "object", "chat.completion",
                    "created", 1,
                    "model", "deepseek-chat",
                    "choices", List.of(Map.of("index", 0,
                            "message", Map.of("role", "assistant", "content", content),
                            "finish_reason", "stop")),
                    "usage", Map.of("prompt_tokens", 11, "completion_tokens", 5, "total_tokens", 16)));
            byte[] out = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
    }

    private RouteModels.RouteInput input() {
        return new RouteModels.RouteInput("精华A最近7天差评为什么涨，怎么处理",
                LocalDate.of(2026, 11, 12), "REQUEST",
                LocalDate.of(2026, 10, 14), LocalDate.of(2026, 11, 13), LocalDate.of(2026, 11, 13),
                List.of(new RouteModels.ProductRef(1L, "演示护肤精华A", "护肤精华", List.of("精华A"))),
                List.of("护肤精华"), null, null);
    }

    private AiRunContext context(AiProperties props) {
        AiConfigSnapshot snapshot = new AiConfigManager(props, new NacosAiProperties()).current();
        return new AiRunContext("routing-test", "system", null, System.currentTimeMillis(),
                20000, 25000, 3, 4, event -> { }, snapshot);
    }

    @Test
    void classifyUsesSdkWithoutToolsAndCountsOneCall() throws Exception {
        serve("""
                {"schemaVersion":1,"decision":"READY",
                 "tasks":["TREND","NEGATIVE_REASON","ACTION_ADVICE"],
                 "scopeKind":"SKU","skuRef":"精华A","categoryRef":null,
                 "time":{"kind":"LAST_7_DAYS","startDate":null,"endDate":null},
                 "missingFields":[],"clarificationQuestion":null}
                """);
        AiProperties props = props(server.getAddress().getPort());
        RouterAgent agent = new RouterAgent(new AgentScopeModelFactory(props),
                new RouterPromptProvider(), new RouteDraftParser(), mapper);
        AiRunContext ctx = context(props);

        RouteModels.RouteDraft draft = agent.classify(input(), ctx);

        assertEquals(RouteModels.Decision.READY, draft.decision());
        assertEquals(List.of(RouteModels.TaskType.TREND, RouteModels.TaskType.NEGATIVE_REASON,
                RouteModels.TaskType.ACTION_ADVICE), draft.tasks());
        assertEquals(1, requests.get(), "路由只允许一次模型请求");
        assertEquals(1, ctx.modelCalls(), "路由调用必须计入同一请求的模型次数");
        String body = lastBody.get();
        assertTrue(body.contains("eagle-router"), "请求体必须带路由任务书");
        assertFalse(body.contains("\"tools\""), "路由请求不能带工具定义：" + body);
        assertTrue(body.contains("\"temperature\":0.0") || body.contains("\"temperature\":0"),
                "温度必须取快照的 0.0：" + body);
    }

    @Test
    void invalidJsonIsControlledFailureNotRepairLoop() throws Exception {
        serve("我觉得你想看趋势。");
        AiProperties props = props(server.getAddress().getPort());
        RouterAgent agent = new RouterAgent(new AgentScopeModelFactory(props),
                new RouterPromptProvider(), new RouteDraftParser(), mapper);
        AiRunContext ctx = context(props);

        RouterAgent.RouteUnavailableException error = assertThrows(
                RouterAgent.RouteUnavailableException.class, () -> agent.classify(input(), ctx));
        assertEquals("ROUTE_INVALID", error.reasonCode());
        assertEquals(1, requests.get(), "非法 JSON 不允许再问一次模型修格式");
    }

    @Test
    void insufficientBudgetSkipsModelEntirely() throws Exception {
        serve("{}");
        AiProperties props = props(server.getAddress().getPort());
        RouterAgent agent = new RouterAgent(new AgentScopeModelFactory(props),
                new RouterPromptProvider(), new RouteDraftParser(), mapper);
        // 只剩 1 秒：不够路由 + 分析保留余量，必须直接抛，不挤占分析预算。
        AiConfigSnapshot snapshot = new AiConfigManager(props, new NacosAiProperties()).current();
        AiRunContext ctx = new AiRunContext("routing-budget", "system", null,
                System.currentTimeMillis(), 1000, 1500, 3, 4, event -> { }, snapshot);

        RouterAgent.RouteUnavailableException error = assertThrows(
                RouterAgent.RouteUnavailableException.class, () -> agent.classify(input(), ctx));
        assertEquals("ROUTER_BUDGET_INSUFFICIENT", error.reasonCode());
        assertEquals(0, requests.get(), "没预算时不能发请求");
        assertEquals(0, ctx.modelCalls());
    }

    @Test
    void cancelledContextDoesNotCallModel() throws Exception {
        serve("{}");
        AiProperties props = props(server.getAddress().getPort());
        RouterAgent agent = new RouterAgent(new AgentScopeModelFactory(props),
                new RouterPromptProvider(), new RouteDraftParser(), mapper);
        AiRunContext ctx = context(props);
        ctx.cancel("用户取消");

        RouterAgent.RouteUnavailableException error = assertThrows(
                RouterAgent.RouteUnavailableException.class, () -> agent.classify(input(), ctx));
        assertEquals("CANCELLED", error.reasonCode());
        assertEquals(0, requests.get());
    }
}
