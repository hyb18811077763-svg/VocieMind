package com.xiaomi.eagle.ai.migratedchat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.agentscope.AgentScopeModelFactory;
import com.xiaomi.eagle.ai.agentscope.GatedChatModel;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.tool.Toolkit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 迁移链路的模型调用入口：所有请求都经过 {@link GatedChatModel}，不绕过预算与取消。
 *
 * <p>来源包对应 {@code AgentScopeSteps}：单步结构化调用 + 带工具的 ReAct 调用。
 * 区别只在错误分类——这里失败一律返回 null/Optional.empty()，由网关决定走兜底还是报错，
 * 不把 SDK 报文抛给上层。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MigratedChatAgent {

    private final AiProperties aiProperties;
    private final AgentScopeModelFactory modelFactory;
    private final MigratedChatProperties properties;
    private final ObjectMapper objectMapper;

    public boolean ready() {
        return modelFactory.configured();
    }

    /** 单步结构化输出：路由用它，maxIters=1，不允许调工具。 */
    public JsonNode callJson(String name, String systemPrompt, String userInput, AiRunContext ctx,
                             long timeoutMs) {
        if (!ready()) {
            return null;
        }
        ReActAgent agent = base(ctx, name, systemPrompt).maxIters(1).build();
        Msg message = await(ctx, agent.call(userInput, runtime(ctx)), timeoutMs);
        if (message == null) {
            return null;
        }
        return parseJson(message.getTextContent());
    }

    /**
     * 带工具的 ReAct 调用。返回 true 表示 agent 正常结束（是否提交 finalize 由结果存储判断）。
     *
     * <p>maxIters 取「工具次数 + 2」并受配置上限约束：每次迭代最多一次工具调用，
     * 留 2 次给「取数后收尾」和「提交答案」。
     */
    public boolean callAgent(String name, String systemPrompt, String userInput, Toolkit toolkit,
                             AiRunContext ctx, long timeoutMs) {
        return callAgent(name, systemPrompt, userInput, toolkit, null, ctx, timeoutMs);
    }

    /**
     * 带工具与原生 {@link MiddlewareBase} 的 ReAct 调用。返回 true 表示 agent 正常结束。
     */
    public boolean callAgent(String name, String systemPrompt, String userInput, Toolkit toolkit,
                             MiddlewareBase middleware, AiRunContext ctx, long timeoutMs) {
        if (!ready()) {
            return false;
        }
        ReActAgent.Builder builder = base(ctx, name, systemPrompt)
                .toolkit(toolkit)
                .maxIters(Math.max(2, Math.min(properties.getMaxRounds(), ctx.maxToolCalls() + 2)));
        if (middleware != null) {
            builder.middleware(middleware);
        }
        ReActAgent agent = builder.build();
        Msg message = await(ctx, agent.call(userInput, runtime(ctx)), timeoutMs);
        return message != null;
    }

    private ReActAgent.Builder base(AiRunContext ctx, String name, String systemPrompt) {
        return ReActAgent.builder()
                .name(name)
                .sysPrompt(systemPrompt)
                .model(new GatedChatModel(modelFactory.create(ctx.config()), ctx))
                .maxRetries(1)
                .modelExecutionConfig(ExecutionConfig.builder()
                        .maxAttempts(1)
                        .timeout(Duration.ofMillis(Math.max(1000, ctx.remainingMillis())))
                        .build())
                .toolExecutionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                .generateOptions(generateOptions(ctx));
    }

    private GenerateOptions generateOptions(AiRunContext ctx) {
        com.xiaomi.eagle.ai.prompt.AiRuntimeSettings runtime = ctx.runtime();
        double temperature = runtime == null ? aiProperties.getTemperature() : runtime.temperature();
        int maxTokens = runtime == null ? aiProperties.getMaxOutputTokens() : runtime.maxOutputTokens();
        return GenerateOptions.builder().temperature(temperature).maxTokens(maxTokens).stream(false).build();
    }

    private RuntimeContext runtime(AiRunContext ctx) {
        return RuntimeContext.builder()
                .sessionId(ctx.sessionId() == null ? ctx.requestId() : ctx.sessionId())
                .userId(ctx.ownerId())
                .build();
    }

    /**
     * 阻塞等待，同时受「本步超时」「请求剩余预算」「取消」三者约束。
     * 取消时主动 dispose 订阅，避免取消后模型继续跑完还占着线程。
     */
    private Msg await(AiRunContext ctx, Mono<Msg> mono, long timeoutMs) {
        long budget = Math.min(timeoutMs, ctx.remainingMillis());
        if (budget <= 0 || ctx.cancelled()) {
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
                log.warn("migrated-chat.model timeout requestId={} budgetMs={}", ctx.requestId(), budget);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            disposable.dispose();
        } finally {
            try {
                hook.close();
            } catch (Exception ignored) {
                // 取消钩子释放失败不影响主流程
            }
        }
        if (error.get() != null) {
            // 只记异常类型：模型报文可能含用户原话，不落日志。
            log.warn("migrated-chat.model failed requestId={} type={}", ctx.requestId(),
                    error.get().getClass().getSimpleName());
            return null;
        }
        return result.get();
    }

    /** 容忍 ```json 围栏、前后解释文字；解析不了返回 null，由上层按「模型不可用」处理。 */
    JsonNode parseJson(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String body = text.trim();
        int fence = body.indexOf("```");
        if (fence >= 0) {
            body = body.substring(fence + 3);
            if (body.startsWith("json")) {
                body = body.substring(4);
            }
            int end = body.indexOf("```");
            if (end >= 0) {
                body = body.substring(0, end);
            }
            body = body.trim();
        }
        int first = body.indexOf('{');
        int last = body.lastIndexOf('}');
        if (first < 0 || last <= first) {
            return null;
        }
        try {
            return objectMapper.readTree(body.substring(first, last + 1));
        } catch (Exception e) {
            log.warn("migrated-chat.json parse failed type={}", e.getClass().getSimpleName());
            return null;
        }
    }
}
