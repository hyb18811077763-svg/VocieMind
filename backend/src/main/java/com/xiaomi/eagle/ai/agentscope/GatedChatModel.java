package com.xiaomi.eagle.ai.agentscope;

import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;

/**
 * 模型调用闸门：每次真正发 SDK 请求前占用一次模型预算，并回填 usage。
 *
 * <p>为什么不写在 prompt 里数次数：次数限制必须发生在 HTTP 之前，否则第 5 次请求已经付钱了。
 * 这里包在 {@link Model} 外层（AgentScope 的 ChatModelBase.stream 是 final，不能继承覆盖），
 * 由 SDK 每次 generate 调用一次 stream，调用前原子检查取消/截止时间/4 次上限。
 */
@Slf4j
public class GatedChatModel implements Model {

    /** 预算或取消导致请求被拦：异常类型用于上层区分「降级」与「取消」。 */
    public static class BudgetExceededException extends RuntimeException {
        public BudgetExceededException(String message) {
            super(message);
        }
    }

    private final Model delegate;
    private final AiRunContext context;

    public GatedChatModel(Model delegate, AiRunContext context) {
        this.delegate = delegate;
        this.context = context;
    }

    @Override
    public Flux<ChatResponse> stream(java.util.List<Msg> messages, java.util.List<ToolSchema> tools,
                                     GenerateOptions options) {
        if (context.cancelled()) {
            return Flux.error(new AiRunCoordinatorCancelled(context.cancelReason()));
        }
        if (!context.tryStartModelCall()) {
            return Flux.error(new BudgetExceededException("模型调用超出预算或已达上限"));
        }
        log.info("ai.model call requestId={} count={}/{}", context.requestId(),
                context.modelCalls(), context.maxModelCalls());
        // 最终序列化前补齐 tool_calls 与 tool 响应，避免真实模型返回 400。
        java.util.List<Msg> safeMessages = ToolMessageProtocol.ensureToolResponses(messages);
        return delegate.stream(safeMessages, tools, options)
                .doOnNext(response -> {
                    if (response == null) {
                        return;
                    }
                    ChatUsage usage = response.getUsage();
                    if (usage == null || (usage.getInputTokens() <= 0 && usage.getOutputTokens() <= 0)) {
                        context.addUsage(null, null);
                    } else {
                        context.addUsage(usage.getInputTokens(), usage.getOutputTokens());
                    }
                });
    }

    @Override
    public String getModelName() {
        return delegate.getModelName();
    }

    @Override
    public boolean supportsNativeStructuredOutput() {
        return delegate.supportsNativeStructuredOutput();
    }

    @Override
    public boolean supportsNativeStructuredOutputWithTools() {
        return delegate.supportsNativeStructuredOutputWithTools();
    }

    @Override
    public int getContextWindowSize() {
        return delegate.getContextWindowSize();
    }

    /** 内部标记：让上层把「取消」和「模型不可用」分开处理。 */
    public static class AiRunCoordinatorCancelled extends RuntimeException {
        public AiRunCoordinatorCancelled(String reason) {
            super(reason == null ? "CANCELLED" : reason);
        }
    }
}
