package com.xiaomi.eagle.test.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.xiaomi.eagle.ai.AiOutputValidator;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.AiToolService;
import com.xiaomi.eagle.ai.agentscope.AgentScopeAiAnalyzer;
import com.xiaomi.eagle.ai.agentscope.AgentScopeModelFactory;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.routing.RouteCoverageChecker;
import com.xiaomi.eagle.ai.routing.RouteExecutionPolicy;
import com.xiaomi.eagle.ai.routing.RouteModels;
import com.xiaomi.eagle.ai.routing.RoutePlanValidator;
import com.xiaomi.eagle.ai.routing.RouterPromptProvider;
import com.xiaomi.eagle.config.NacosAiProperties;
import com.xiaomi.eagle.platform.ai.AgentAskRequest;
import com.xiaomi.eagle.platform.ai.AgentAskResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * R3：路由计划是否真的约束了后续查询。
 *
 * <p>三类断言刻意分开：
 * <ol>
 *   <li>计划范围被注入工具参数（模型没传 sku 也不会变成全盘）；</li>
 *   <li>模型想查别的商品时，业务查询**没有发生**；</li>
 *   <li>只完成部分任务时覆盖结论是 PARTIAL，而不是假装完成。</li>
 * </ol>
 */
class RouterAnalystFlowTest {

    private static final LocalDate BASIS = LocalDate.of(2026, 11, 12);
    private static final String SKU_A = "演示护肤精华A";

    private HttpServer server;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicInteger calls = new AtomicInteger();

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

    private AgentScopeAiAnalyzer analyzer(AiProperties props, AiToolService tools, AiRunContext ctx) {
        return new AgentScopeAiAnalyzer(props, new AgentScopeModelFactory(props),
                new com.xiaomi.eagle.ai.prompt.AiPromptComposer(),
                new com.xiaomi.eagle.ai.conversation.AiRunCoordinator(2, 2, 100, 20000, 25000, 3, 4),
                tools, new AiOutputValidator(), mapper, new RouteExecutionPolicy());
    }

    private AiRunContext context(AiProperties props, List<Map<String, Object>> events) {
        AiConfigSnapshot snapshot = new AiConfigManager(props, new NacosAiProperties()).current();
        return new AiRunContext("analyst-flow", "system", "s-1", System.currentTimeMillis(),
                20000, 25000, 3, 4, events::add, snapshot);
    }

    /** 计划：单品 + 最近7天 + 趋势。 */
    private RouteModels.RoutePlan trendPlan() {
        RoutePlanValidator validator = new RoutePlanValidator(new RouterPromptProvider());
        RouteModels.RouteInput input = new RouteModels.RouteInput("精华A最近7天趋势",
                BASIS, "REQUEST", LocalDate.of(2026, 10, 14), LocalDate.of(2026, 11, 13),
                LocalDate.of(2026, 11, 13),
                List.of(new RouteModels.ProductRef(1L, SKU_A, "护肤精华", List.of("精华A"))),
                List.of("护肤精华"), null, null);
        RouteModels.RoutePlan plan = validator.validate(new RouteModels.RouteDraft(
                RouteModels.Decision.READY, List.of(RouteModels.TaskType.TREND),
                RouteModels.ScopeKind.SKU, "精华A", null,
                new RouteModels.TimeSpec(RouteModels.TimeKind.LAST_7_DAYS, null, null),
                List.of(), null), input);
        assertEquals(RouteModels.Decision.READY, plan.decision(), "夹具计划必须可用：" + plan.reasonCode());
        return plan;
    }

    @Test
    void planScopeIsInjectedAndToolCallAnswered() throws Exception {
        // 假模型：第一次要工具（故意不传 sku/日期），第二次给带 taskIds 的草稿。
        server = startServer(exchange -> {
            int n = calls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            Map<String, Object> message = new java.util.LinkedHashMap<>();
            message.put("role", "assistant");
            if (n == 1) {
                // 故意不传 sku/日期：范围必须由 Java 按计划注入。
                message.put("content", null);
                message.put("tool_calls", List.of(Map.of("id", "call_1", "type", "function",
                        "function", Map.of("name", "get_trend", "arguments", "{}"))));
            } else {
                message.put("content", mapper.writeValueAsString(Map.of(
                        "status", "OK", "intent", "TREND", "riskLevel", "high",
                        "conclusion", Map.of("text", "本期差评率 {{e1:/summary/badRate}}%",
                                "evidenceIds", List.of("e1"), "metricRefs", List.of(),
                                "taskIds", List.of("t1")),
                        "evidence", List.of(Map.of("text", "区间内差评率 {{e1:/summary/badRate}}%",
                                "evidenceIds", List.of("e1"), "metricRefs", List.of(),
                                "taskIds", List.of("t1"))),
                        "impact", Map.of("text", "差评集中会影响转化", "evidenceIds", List.of("e1"),
                                "metricRefs", List.of(), "taskIds", List.of("t1")),
                        "causes", List.of(), "actionIds", List.of())));
            }
            reply(exchange, mapper, n, message, n == 1);
        });

        AiProperties props = props(server.getAddress().getPort());
        AiToolService tools = mock(AiToolService.class);
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("sku", SKU_A);
        data.put("startDate", "2026-11-06");
        data.put("endDate", "2026-11-12");
        data.put("summary", Map.of("badRate", 41.5));
        when(tools.invoke(eq("get_trend"), anyMap())).thenReturn(data);

        List<Map<String, Object>> events = new java.util.ArrayList<>();
        AiRunContext ctx = context(props, events);
        AgentScopeAiAnalyzer analyzer = analyzer(props, tools, ctx);
        RouteModels.RoutePlan plan = trendPlan();

        AgentAskResponse response = analyzer.ask(request(), ctx, plan);

        assertEquals("OK", response.getStatus(), "计划范围注入后应能完成一次有效查询 err=" + response.getError());
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(tools, atLeastOnce()).invoke(eq("get_trend"), captor.capture());
        Map<String, Object> actual = captor.getValue();
        assertEquals(SKU_A, actual.get("sku"), "模型没传 sku 时必须注入计划里的商品");
        assertEquals("2026-11-06", actual.get("startDate"), "计划日期必须注入");
        assertEquals("2026-11-12", actual.get("endDate"));

        assertNotNull(response.getTaskEvidence(), "路由入口必须回带任务证据映射");
        assertTrue(response.getTaskEvidence().getOrDefault("t1", List.of()).contains("e1"));

        RouteModels.RouteCoverage coverage = new RouteCoverageChecker()
                .check(plan, ctx.evidence(), response.getTaskEvidence());
        assertEquals(RouteModels.Coverage.COMPLETE, coverage.coverage());

        long started = events.stream().filter(e -> "tool_started".equals(e.get("event"))
                || e.containsKey("toolName")).count();
        assertTrue(started >= 1);
        assertEquals(1, ctx.toolCalls(), "同一工具同参数只应执行一次");
    }

    @Test
    void wrongScopeIsRejectedBeforeAnyBusinessQuery() throws Exception {
        server = startServer(exchange -> {
            int n = calls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            Map<String, Object> message = new java.util.LinkedHashMap<>();
            message.put("role", "assistant");
            message.put("content", null);
            message.put("tool_calls", List.of(Map.of("id", "call_1", "type", "function",
                    "function", Map.of("name", "get_trend",
                            "arguments", "{\"sku\":\"演示护肤口红B\"}"))));
            reply(exchange, mapper, n, message, true);
        });

        AiProperties props = props(server.getAddress().getPort());
        AiToolService tools = mock(AiToolService.class);
        List<Map<String, Object>> events = new java.util.ArrayList<>();
        AiRunContext ctx = context(props, events);
        AgentScopeAiAnalyzer analyzer = analyzer(props, tools, ctx);
        RouteModels.RoutePlan plan = trendPlan();

        AgentAskResponse response = analyzer.ask(request(), ctx, plan);

        assertFalse("OK".equals(response.getStatus()), "越界查询不能得到成功答案");
        verify(tools, never()).invoke(anyString(), anyMap());
        assertTrue(ctx.evidence().items().isEmpty(), "越界请求不得进入证据");
        RouteModels.RouteCoverage coverage = new RouteCoverageChecker()
                .check(plan, ctx.evidence(), Map.of());
        assertEquals(RouteModels.Coverage.NONE, coverage.coverage());
    }

    @Test
    void twoTaskPlanWithOneAnsweredIsPartial() {
        RoutePlanValidator validator = new RoutePlanValidator(new RouterPromptProvider());
        RouteModels.RouteInput input = new RouteModels.RouteInput("精华A最近7天趋势和差评原因",
                BASIS, "REQUEST", LocalDate.of(2026, 10, 14), LocalDate.of(2026, 11, 13),
                LocalDate.of(2026, 11, 13),
                List.of(new RouteModels.ProductRef(1L, SKU_A, "护肤精华", List.of("精华A"))),
                List.of("护肤精华"), null, null);
        RouteModels.RoutePlan plan = validator.validate(new RouteModels.RouteDraft(
                RouteModels.Decision.READY,
                List.of(RouteModels.TaskType.TREND, RouteModels.TaskType.NEGATIVE_REASON),
                RouteModels.ScopeKind.SKU, "精华A", null,
                new RouteModels.TimeSpec(RouteModels.TimeKind.LAST_7_DAYS, null, null),
                List.of(), null), input);

        com.xiaomi.eagle.ai.agentscope.EvidenceBundle bundle =
                new com.xiaomi.eagle.ai.agentscope.EvidenceBundle();
        Map<String, Object> scope = Map.of("sku", SKU_A, "startDate", "2026-11-06", "endDate", "2026-11-12");
        bundle.add("get_trend", Map.of("sku", SKU_A), scope, Map.of("series", List.of()));

        RouteModels.RouteCoverage coverage = new RouteCoverageChecker()
                .check(plan, bundle, Map.of("t1", List.of("e1")));
        assertEquals(RouteModels.Coverage.PARTIAL, coverage.coverage(), "只完成一个任务必须是 PARTIAL");
        assertEquals(List.of(RouteModels.TaskType.NEGATIVE_REASON),
                coverage.incomplete().stream().map(RouteModels.TaskCoverage::type).toList());

        RouteModels.RouteView view = com.xiaomi.eagle.ai.routing.RoutingService.view(plan, coverage);
        assertEquals("PARTIAL", view.coverage());
        assertEquals("t1", view.tasks().get(0).get("id"));
        assertEquals("COMPLETED", view.tasks().get(0).get("state"));
        assertEquals("NOT_COMPLETED", view.tasks().get(1).get("state"));
    }

    /** 本机假模型服务：只监听 127.0.0.1，不向外发送任何业务数据。 */
    @FunctionalInterface
    private interface Handler {
        void handle(com.sun.net.httpserver.HttpExchange exchange) throws Exception;
    }

    private HttpServer startServer(Handler handler) throws Exception {
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", exchange -> {
            try {
                handler.handle(exchange);
            } catch (Exception e) {
                try {
                    exchange.sendResponseHeaders(500, -1);
                } catch (Exception ignored) {
                    // 响应已关闭
                }
                exchange.close();
            }
        });
        http.start();
        return http;
    }

    private void reply(com.sun.net.httpserver.HttpExchange exchange, ObjectMapper mapper, int n,
                       Map<String, Object> message, boolean toolCall) throws java.io.IOException {
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("id", "chatcmpl-" + n);
        payload.put("object", "chat.completion");
        payload.put("created", 1);
        payload.put("model", "deepseek-chat");
        payload.put("choices", List.of(Map.of("index", 0, "message", message,
                "finish_reason", toolCall ? "tool_calls" : "stop")));
        payload.put("usage", Map.of("prompt_tokens", 10, "completion_tokens", 20, "total_tokens", 30));
        byte[] out = mapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.getResponseHeaders().add("Connection", "close");
        exchange.sendResponseHeaders(200, out.length);
        exchange.getResponseBody().write(out);
        exchange.close();
    }

    @Test
    void cancelledEventIsEmittedOnlyOnce() {
        AiProperties props = props(18999);
        AiConfigSnapshot snapshot = new AiConfigManager(props, new NacosAiProperties()).current();
        List<Map<String, Object>> events = new java.util.ArrayList<>();
        AiRunContext ctx = new AiRunContext("cancel-dedupe", "system", "s-2", System.currentTimeMillis(),
                20000, 25000, 3, 4, events::add, snapshot);

        assertTrue(ctx.emitTerminal("cancelled", Map.of("code", "CANCELLED")), "第一次必须发出去");
        assertFalse(ctx.emitTerminal("cancelled", Map.of("code", "CANCELLED")), "重复终态必须被挡掉");
        assertEquals(1, events.size(), "取消接口与 worker 同时收尾时只应有一条 cancelled");
    }

    private AgentAskRequest request() {
        AgentAskRequest request = new AgentAskRequest();
        request.setText("精华A最近7天趋势");
        request.setDate(BASIS.toString());
        AgentAskRequest.Dataset dataset = new AgentAskRequest.Dataset();
        dataset.setStartDate("2026-10-14");
        dataset.setEndDate("2026-11-13");
        dataset.setDefaultScanDate("2026-11-13");
        request.setDataset(dataset);
        return request;
    }
}
