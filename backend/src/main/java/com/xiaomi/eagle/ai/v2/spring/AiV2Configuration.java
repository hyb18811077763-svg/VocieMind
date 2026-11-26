package com.xiaomi.eagle.ai.v2.spring;

import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.conversation.AiActiveRunRegistry;
import com.xiaomi.eagle.ai.prompt.AiCanonicalJson;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.ai.prompt.AiConfigParser;
import com.xiaomi.eagle.ai.prompt.AiConfigProvider;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.prompt.AiPromptBundle;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import com.xiaomi.eagle.ai.v2.AiEventJournal;
import com.xiaomi.eagle.ai.v2.AiExecutionKernel;
import com.xiaomi.eagle.ai.v2.AiProductScopePort;
import com.xiaomi.eagle.ai.v2.AiRequestExecutor;
import com.xiaomi.eagle.ai.v2.AiRequestService;
import com.xiaomi.eagle.ai.v2.AiRequestStore;
import com.xiaomi.eagle.ai.v2.AiResultSink;
import com.xiaomi.eagle.ai.v2.AiRouteDraftStore;
import com.xiaomi.eagle.ai.v2.AiConfigPinner;
import com.xiaomi.eagle.ai.v2.AiSessionGate;
import com.xiaomi.eagle.ai.v2.AnswerGate;
import com.xiaomi.eagle.ai.v2.ConditionalTriggerGate;
import com.xiaomi.eagle.ai.v2.DegradingRouteDraftStore;
import com.xiaomi.eagle.ai.v2.InMemoryAiEventJournal;
import com.xiaomi.eagle.ai.v2.InMemoryAiRouteDraftStore;
import com.xiaomi.eagle.ai.v2.RouteScopeGate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * V2 装配：把内核与既有 L6/会话/配置中心接起来。
 *
 * <p>配置快照兜底必须在这里显式构造：provider 不可用时用本地提示词 + 本地运行参数，
 * 并把「本地默认」写进快照来源，运行记录能看出这次没用远端配置。
 *
 * <p>启动恢复在 {@link ApplicationRunner} 里做：容器就绪前不跑任何请求，
 * 先把上次进程留下的 RUNNING 标失败、PENDING 重新入队。
 */
@Configuration
public class AiV2Configuration {

    @Bean
    public AiConfigPinner aiV2ConfigPinner(AiConfigProvider provider, AiProperties properties) {
        AiPromptBundle prompts = AiConfigManager.loadLocalPrompts();
        AiRuntimeSettings runtime = AiConfigParser.localRuntime(properties.getProvider(),
                properties.isAgentEnabled(), properties.getModel(), properties.getTemperature(),
                properties.getMaxOutputTokens(), properties.getModelBudgetMs(),
                properties.getRequestTimeoutMs(), properties.getMaxToolCalls(),
                properties.getMaxModelCalls(), properties.getHistoryTurns(), properties.getHistoryChars());
        AiConfigSnapshot fallback = new AiConfigSnapshot(prompts, runtime,
                AiConfigParser.promptHash(prompts), AiConfigParser.runtimeHash(runtime),
                AiCanonicalJson.effectiveVersion(AiConfigParser.promptHash(prompts),
                        AiConfigParser.runtimeHash(runtime)),
                AiConfigSnapshot.SOURCE_LOCAL, AiConfigSnapshot.SOURCE_LOCAL, Instant.now());
        return new AiConfigPinner(provider, fallback);
    }

    @Bean
    public AiEventJournal aiV2EventJournal() {
        return new InMemoryAiEventJournal();
    }

    @Bean
    public AiSessionGate aiV2SessionGate() {
        return new AiSessionGate();
    }

    @Bean
    public RouteScopeGate aiV2RouteScopeGate(AiProductScopePort products) {
        return new RouteScopeGate(products);
    }

    @Bean
    public AnswerGate aiV2AnswerGate() {
        return new AnswerGate();
    }

    @Bean
    public ConditionalTriggerGate aiV2ConditionalGate() {
        return new ConditionalTriggerGate();
    }

    /**
     * 草案存储：默认内存（Redis 等价语义），MySQL 作为降级目标。
     * {@code ai.v2.draft-store=mysql} 时直接把 MySQL 当主存储（多实例部署用）。
     */
    @Bean
    @org.springframework.context.annotation.Primary
    public AiRouteDraftStore aiV2RouteDraftStore(JpaAiRouteDraftStore jpa,
                                                @Value("${eagle.ai.v2.draft-store:memory}") String mode) {
        if ("mysql".equalsIgnoreCase(mode)) {
            return new DegradingRouteDraftStore(jpa, new InMemoryAiRouteDraftStore());
        }
        return new DegradingRouteDraftStore(new InMemoryAiRouteDraftStore(), jpa);
    }

    @Bean
    public AiRequestService aiV2RequestService(AiRequestStore store, AiEventJournal journal,
                                               AiSessionGate sessionGate, RouteScopeGate routeGate,
                                               AiRouteDraftStore drafts, AiConfigPinner pinner,
                                               AiResultSink sink, AiActiveRunRegistry registry) {
        return new AiRequestService(store, journal, sessionGate, routeGate, drafts, pinner, sink, registry);
    }

    @Bean
    public AiExecutionKernel aiV2Kernel(AiRequestStore store, AiEventJournal journal, AiResultSink sink,
                                        com.xiaomi.eagle.ai.v2.AiAnswerEngine engine,
                                        com.xiaomi.eagle.ai.v2.AiFactsAssembler facts,
                                        RouteScopeGate routeGate, AnswerGate answerGate,
                                        AiRouteDraftStore drafts, AiConfigPinner pinner,
                                        AiActiveRunRegistry registry,
                                        @Value("${eagle.ai.v2.draft-ttl-minutes:15}") long draftTtlMinutes) {
        return new AiExecutionKernel(store, journal, sink, engine, facts, routeGate, answerGate, drafts,
                pinner, registry, Instant::now, Duration.ofMinutes(Math.max(1, draftTtlMinutes)), 1);
    }

    @Bean(name = "aiV2Executor", destroyMethod = "shutdown")
    public ThreadPoolTaskExecutor aiV2Executor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("eagle-ai-v2-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.setAwaitTerminationSeconds(5);
        executor.initialize();
        return executor;
    }

    @Bean
    public AiRequestExecutor aiV2RequestExecutor(AiRequestStore store, AiExecutionKernel kernel,
                                                 AiEventJournal journal, AiSessionGate sessionGate,
                                                 @org.springframework.beans.factory.annotation.Qualifier("aiV2Executor")
                                                 ThreadPoolTaskExecutor executor) {
        return new AiRequestExecutor(store, kernel, journal, sessionGate, executor);
    }

    @Bean
    public ApplicationRunner aiV2Bootstrap(AiRequestService service, AiRequestExecutor executor) {
        return args -> {
            service.setDispatcher(executor::submit);
            service.recoverOnStartup();
        };
    }
}
