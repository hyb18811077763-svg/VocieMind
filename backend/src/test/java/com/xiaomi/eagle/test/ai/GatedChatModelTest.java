package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.agentscope.GatedChatModel;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模型闸门回归：真正发 SDK 前占名额、第 5 次被拦、usage 按响应累计。
 *
 * <p>对应修复书 D4/F2：次数限制不能被 maxIters 替代，必须在 HTTP 之前生效。
 */
class GatedChatModelTest {

    /** 统计底层被真正调用次数的假模型，不访问网络。 */
    private static class CountingModel implements Model {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            calls.incrementAndGet();
            // 供应商没回 usage：响应存在但 usage 为 null，必须记 usageMissing。
            return Flux.just(ChatResponse.builder().build());
        }

        @Override
        public String getModelName() {
            return "fake";
        }

        @Override
        public boolean supportsNativeStructuredOutput() {
            return false;
        }

        @Override
        public boolean supportsNativeStructuredOutputWithTools() {
            return false;
        }

        @Override
        public int getContextWindowSize() {
            return 8192;
        }
    }

    private AiRunContext ctx() {
        return new AiRunContext("req-gated", "owner", null, System.currentTimeMillis(),
                20000L, 25000L, 3, 4, null);
    }

    @Test
    void fifthStreamCallNeverReachesUnderlyingModel() {
        CountingModel delegate = new CountingModel();
        AiRunContext context = ctx();
        GatedChatModel gated = new GatedChatModel(delegate, context);

        for (int i = 0; i < 4; i++) {
            assertTrue(gated.stream(List.of(), List.of(), GenerateOptions.builder().build()) != null);
        }
        // 第 5 次返回错误流，底层假模型请求数必须还是 4。
        assertThrows(GatedChatModel.BudgetExceededException.class, () -> gated
                .stream(List.of(), List.of(), GenerateOptions.builder().build()).blockLast());
        assertEquals(4, delegate.calls.get(), "预算用尽后不得再向供应商发请求");
        assertEquals(4, context.modelCalls());
    }

    @Test
    void usageIsAccumulatedAndMissingIsTracked() {
        AiRunContext context = ctx();
        ChatUsage usage = ChatUsage.builder().inputTokens(11).outputTokens(7).build();
        ChatResponse response = ChatResponse.builder().usage(usage).build();
        Model delegate = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools,
                                             GenerateOptions options) {
                return Flux.just(response);
            }

            @Override
            public String getModelName() {
                return "fake";
            }

            @Override
            public boolean supportsNativeStructuredOutput() {
                return false;
            }

            @Override
            public boolean supportsNativeStructuredOutputWithTools() {
                return false;
            }

            @Override
            public int getContextWindowSize() {
                return 8192;
            }
        };
        new GatedChatModel(delegate, context)
                .stream(List.of(), List.of(), GenerateOptions.builder().build())
                .blockLast();
        assertEquals(11, context.snapshot().inputTokens());
        assertEquals(7, context.snapshot().outputTokens());

        // 供应商未返回 usage 时必须显式记为缺失，不能伪造 0 消费。
        new GatedChatModel(new CountingModel(), context)
                .stream(List.of(), List.of(), GenerateOptions.builder().build())
                .blockLast();
        assertEquals(1, context.snapshot().usageMissing());
    }

    @Test
    void cancelledContextNeverCallsProvider() {
        CountingModel delegate = new CountingModel();
        AiRunContext context = ctx();
        context.cancel("USER_CANCELLED");
        GatedChatModel gated = new GatedChatModel(delegate, context);
        try {
            gated.stream(List.of(), List.of(), GenerateOptions.builder().build()).blockLast();
        } catch (RuntimeException ignored) {
            // 期望以错误流结束，不访问供应商
        }
        assertEquals(0, delegate.calls.get());
    }
}
