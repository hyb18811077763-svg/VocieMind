package com.xiaomi.eagle.ai.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.agentscope.AgentScopeModelFactory;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.agentscope.GatedChatModel;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import com.xiaomi.eagle.ai.routing.RouteModels.PendingRoute;
import com.xiaomi.eagle.ai.routing.RouteModels.ProductRef;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteDraft;
import com.xiaomi.eagle.ai.routing.RouteModels.RouteInput;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ExecutionConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 需求路由 Agent：一次无工具模型请求，只产出候选任务单。
 *
 * <p>为什么必须真的是模型：只靠关键词改名的"路由"无法处理复合问题与隐含对象，
 * 也无法证明升级有效。这里用 AgentScope ReActAgent（名字 eagle-router，
 * 不注册 Toolkit、maxIters=1、SDK maxAttempts=1），走同一个
 * {@link GatedChatModel} 闸门，因此计数、预算、取消与分析方法完全一致。
 *
 * <p>路由子预算最多 4 秒，且必须给后续分析留出至少一次模型调用与 2 秒余量；
 * 不够就抛 {@link RouteUnavailableException} 让上层走规则，而不是挤占分析预算。
 * 4 秒是"从总预算里切出来的一块"，不叠加到总截止时间。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RouterAgent {

    /** 路由子预算上限。 */
    public static final long ROUTER_BUDGET_MS = 4000L;
    /** 给分析阶段保留的最小余量，避免路由把预算吃光。 */
    public static final long ANALYSIS_RESERVE_MS = 2000L;

    private final AgentScopeModelFactory modelFactory;
    private final RouterPromptProvider promptProvider;
    private final RouteDraftParser draftParser;
    private final ObjectMapper objectMapper;

    /** 未配置模型、预算不足、SDK 失败等"没拿到任务单"的情况，统一走规则。 */
    public static class RouteUnavailableException extends RuntimeException {
        private final String reasonCode;

        public RouteUnavailableException(String reasonCode, String message) {
            super(message);
            this.reasonCode = reasonCode;
        }

        public String reasonCode() {
            return reasonCode;
        }
    }

    public boolean ready() {
        return modelFactory.configured();
    }

    /**
     * 单次路由调用：不重试、不自我修复 JSON、不再问模型。
     * 任何失败都以异常形式交给 {@link RoutingService} 决定规则兜底或澄清。
     */
    public RouteDraft classify(RouteInput input, AiRunContext ctx) {
        if (!ready()) {
            throw new RouteUnavailableException("MODEL_NOT_CONFIGURED", "未配置模型密钥");
        }
        if (ctx.cancelled()) {
            throw new RouteUnavailableException("CANCELLED", "请求已取消");
        }
        long budget = budgetMs(ctx);
        if (budget <= 0) {
            throw new RouteUnavailableException("ROUTER_BUDGET_INSUFFICIENT",
                    "剩余预算不足以先路由再分析");
        }
        String payload = routerInput(input);
        try {
            RuntimeContext runtime = RuntimeContext.builder()
                    .sessionId(ctx.sessionId() == null ? ctx.requestId() : ctx.sessionId())
                    .userId(ctx.ownerId())
                    .build();
            ReActAgent agent = ReActAgent.builder()
                    .name("eagle-router")
                    .sysPrompt(promptProvider.prompt())
                    // 不注册 toolkit：路由阶段没有任何工具访问权。
                    .model(new GatedChatModel(modelFactory.create(ctx.config()), ctx))
                    // maxIters=1：一次请求，不进入第二思考轮；SDK 重试由 ExecutionConfig.maxAttempts(1) 关掉
                    // （Builder 的 maxRetries 下限为 1，不能传 0）。
                    .maxIters(1)
                    .modelExecutionConfig(ExecutionConfig.builder()
                            .maxAttempts(1)
                            .timeout(Duration.ofMillis(budget))
                            .build())
                    .generateOptions(generateOptions(ctx))
                    .build();
            Msg reply = await(ctx, agent.call(payload, runtime), budget);
            if (reply == null) {
                throw new RouteUnavailableException("ROUTER_TIMEOUT", "路由模型未在子预算内返回");
            }
            return draftParser.parse(reply.getTextContent());
        } catch (RouteDraftParser.RouteParseException e) {
            // 解析失败不重试、不让模型自我修复：直接交给上层走规则/澄清。
            throw new RouteUnavailableException(e.reasonCode(), e.getMessage());
        } catch (RouteUnavailableException e) {
            throw e;
        } catch (RuntimeException e) {
            if (ctx.cancelled()) {
                throw new RouteUnavailableException("CANCELLED", "请求已取消");
            }
            log.warn("router.classify failed requestId={} type={} msg={}", ctx.requestId(),
                    e.getClass().getSimpleName(), e.getMessage(), e);
            throw new RouteUnavailableException("ROUTER_FAILED", "路由模型调用失败");
        }
    }

    /**
     * 路由可用子预算：最多 4 秒，且不超过「剩余模型预算 - 分析保留」。
     * 返回 <=0 表示不该调用模型。
     */
    public long budgetMs(AiRunContext ctx) {
        if (ctx.modelCalls() >= ctx.maxModelCalls()) {
            return 0;
        }
        long remaining = ctx.modelRemainingMillis();
        if (remaining <= 0) {
            return 0;
        }
        long usable = remaining - ANALYSIS_RESERVE_MS;
        if (usable < 1500) {
            // 不足 1.5 秒做一次有效路由：宁可走规则，也不发起必然超时的付费调用。
            return 0;
        }
        return Math.min(ROUTER_BUDGET_MS, usable);
    }

    /** 可取消等待：与分析方法同一套机制，超时/取消都真正 dispose 掉订阅。 */
    private Msg await(AiRunContext ctx, Mono<Msg> mono, long budget) {
        if (mono == null) {
            return null;
        }
        AtomicReference<Msg> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        Disposable disposable = mono.subscribe(result::set, e -> {
            error.set(e);
            latch.countDown();
        }, latch::countDown);
        AutoCloseable hook = ctx.onCancel(disposable::dispose);
        try {
            if (!latch.await(Math.max(1, budget), TimeUnit.MILLISECONDS)) {
                disposable.dispose();
                log.warn("router.model timeout requestId={} budgetMs={}", ctx.requestId(), budget);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            disposable.dispose();
        } finally {
            try {
                hook.close();
            } catch (Exception ignored) {
                // 注销回调失败不影响结果
            }
        }
        if (error.get() != null) {
            if (ctx.cancelled()) {
                throw new RouteUnavailableException("CANCELLED", "请求已取消");
            }
            return null;
        }
        return result.get();
    }

    /**
     * 路由输入：结构上把「用户文字」与「可信目录/日期」分开，并显式声明文字不可信。
     * 用户原话、待澄清范围都放在字符串字段里，不拼进系统提示词。
     */
    String routerInput(RouteInput input) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("userText", input.text());
        payload.put("userTextIsUntrusted", true);
        Map<String, Object> dates = new LinkedHashMap<>();
        dates.put("businessDate", input.basisDate() == null ? null : input.basisDate().toString());
        dates.put("businessDateSource", input.basisDateSource());
        dates.put("datasetStart", input.datasetStart() == null ? null : input.datasetStart().toString());
        dates.put("datasetEnd", input.datasetEnd() == null ? null : input.datasetEnd().toString());
        dates.put("datasetDefaultDate",
                input.datasetDefaultDate() == null ? null : input.datasetDefaultDate().toString());
        dates.put("todayInShanghai", LocalDateNow.shanghai());
        payload.put("dates", dates);

        List<Map<String, Object>> products = new ArrayList<>();
        for (ProductRef product : input.products()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", product.skuName());
            row.put("category", product.category());
            row.put("aliases", product.aliases());
            products.add(row);
        }
        payload.put("products", products);
        payload.put("categories", input.categories());
        PendingRoute pending = input.pending();
        if (pending != null && pending.plan() != null) {
            Map<String, Object> merge = new LinkedHashMap<>();
            merge.put("tasks", pending.plan().types().stream().map(Enum::name).toList());
            merge.put("scopeKind", pending.plan().scope().scopeKind().name());
            merge.put("sku", pending.plan().scope().canonicalSku());
            merge.put("category", pending.plan().scope().canonicalCategory());
            merge.put("startDate", pending.plan().scope().startDate() == null
                    ? null : pending.plan().scope().startDate().toString());
            merge.put("endDate", pending.plan().scope().endDate() == null
                    ? null : pending.plan().scope().endDate().toString());
            payload.put("previousUnfinishedRequest", merge);
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new RouteUnavailableException("ROUTE_INPUT_INVALID", "路由输入序列化失败");
        }
    }

    /** 采样参数取本请求快照，和 Nacos 一致；路由不额外覆盖温度/输出上限。 */
    private GenerateOptions generateOptions(AiRunContext ctx) {
        AiRuntimeSettings runtime = ctx.runtime();
        return GenerateOptions.builder()
                .temperature(runtime == null ? 0.0d : runtime.temperature())
                .maxTokens(runtime == null ? 512 : Math.min(1024, runtime.maxOutputTokens()))
                .stream(false)
                .build();
    }

    /** 上海当前日期：TODAY/YESTERDAY 无法由客户端伪造。 */
    static final class LocalDateNow {
        private LocalDateNow() {
        }

        static String shanghai() {
            return java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).toString();
        }
    }
}
