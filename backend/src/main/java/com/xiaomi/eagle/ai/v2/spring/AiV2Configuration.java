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
import com.xiaomi.eagle.ai.v2.AiNarrativeCorrector;
import com.xiaomi.eagle.ai.v2.AiProductScopePort;
import com.xiaomi.eagle.ai.v2.AiRequestExecutor;
import com.xiaomi.eagle.ai.v2.AiRequestService;
import com.xiaomi.eagle.ai.v2.AiRequestStore;
import com.xiaomi.eagle.ai.v2.AiResultSink;
import com.xiaomi.eagle.ai.v2.AiRouteDraftStore;
import com.xiaomi.eagle.ai.v2.AiConfigPinner;
import com.xiaomi.eagle.ai.v2.AiSessionGate;
import com.xiaomi.eagle.ai.v2.AiV2Router;
import com.xiaomi.eagle.ai.v2.AnswerGate;
import com.xiaomi.eagle.ai.v2.ConditionalTriggerGate;
import com.xiaomi.eagle.ai.v2.DegradingRouteDraftStore;
import com.xiaomi.eagle.ai.v2.InMemoryAiEventJournal;
import com.xiaomi.eagle.ai.v2.InMemoryAiRouteDraftStore;
import com.xiaomi.eagle.ai.v2.RouteScopeGate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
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
     * 草案存储：支持 memory / mysql / redis。
     * {@code redis} 时建立 Lettuce 连接并包装 {@link DegradingRouteDraftStore}，不可用自动降级 MySQL。
     */
    @Bean
    @org.springframework.context.annotation.Primary
    public AiRouteDraftStore aiV2RouteDraftStore(JpaAiRouteDraftStore jpa,
                                                @Value("${eagle.ai.v2.draft-store:memory}") String mode,
                                                @Value("${eagle.ai.v2.draft-ttl-minutes:15}") long draftTtlMinutes,
                                                @Value("${eagle.ai.v2.redis.host:127.0.0.1}") String redisHost,
                                                @Value("${eagle.ai.v2.redis.port:6379}") int redisPort,
                                                @Value("${eagle.ai.v2.redis.password:}") String redisPassword,
                                                @Value("${eagle.ai.v2.redis.database:0}") int redisDb,
                                                @Value("${eagle.ai.v2.redis.timeout-ms:1500}") long redisTimeoutMs) {
        if ("mysql".equalsIgnoreCase(mode)) {
            return new DegradingRouteDraftStore(jpa, new InMemoryAiRouteDraftStore());
        }
        if ("redis".equalsIgnoreCase(mode)) {
            RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration(redisHost, redisPort);
            standalone.setDatabase(redisDb);
            if (redisPassword != null && !redisPassword.isBlank()) {
                standalone.setPassword(RedisPassword.of(redisPassword));
            }
            LettuceClientConfiguration clientCfg = LettuceClientConfiguration.builder()
                    .commandTimeout(Duration.ofMillis(Math.max(200L, redisTimeoutMs)))
                    .build();
            LettuceConnectionFactory factory = new LettuceConnectionFactory(standalone, clientCfg);
            factory.afterPropertiesSet();
            StringRedisTemplate template = new StringRedisTemplate(factory);
            template.afterPropertiesSet();
            RedisAiRouteDraftStore redisStore = new RedisAiRouteDraftStore(
                    template, Duration.ofMinutes(Math.max(1, draftTtlMinutes)));
            return new DegradingRouteDraftStore(redisStore, jpa);
        }
        return new DegradingRouteDraftStore(new InMemoryAiRouteDraftStore(), jpa);
    }

    @Bean
    @org.springframework.context.annotation.Primary
    public com.xiaomi.eagle.ai.v2.AiAnswerEngine aiV2AnswerEngine(
            com.xiaomi.eagle.ai.v2.harness.HarnessAnswerEngine harnessEngine,
            V2ReActAnswerEngine v2Engine,
            LegacyAiAnswerEngine legacyEngine,
            @Value("${eagle.ai.v2.native-engine:true}") boolean nativeEngine,
            @Value("${eagle.ai.v2.harness-enabled:true}") boolean harnessEnabled) {
        if (!nativeEngine) {
            return legacyEngine;
        }
        return harnessEnabled ? harnessEngine : v2Engine;
    }

    @Bean
    public AiRequestService aiV2RequestService(AiRequestStore store, AiEventJournal journal,
                                               AiSessionGate sessionGate, RouteScopeGate routeGate,
                                               AiRouteDraftStore drafts, AiConfigPinner pinner,
                                               AiResultSink sink, AiActiveRunRegistry registry,
                                               @Value("${eagle.ai.v2.router-enabled:true}") boolean routerEnabled) {
        return new AiRequestService(store, journal, sessionGate, routeGate, drafts, pinner, sink, registry,
                Instant::now, routerEnabled);
    }

    @Bean
    public AiExecutionKernel aiV2Kernel(AiRequestStore store, AiEventJournal journal, AiResultSink sink,
                                        com.xiaomi.eagle.ai.v2.AiAnswerEngine engine,
                                        com.xiaomi.eagle.ai.v2.AiFactsAssembler facts,
                                        RouteScopeGate routeGate, AnswerGate answerGate,
                                        AiRouteDraftStore drafts, AiConfigPinner pinner,
                                        AiActiveRunRegistry registry,
                                        AiV2Router router,
                                        AiNarrativeCorrector corrector,
                                        @Value("${eagle.ai.v2.router-enabled:true}") boolean routerEnabled,
                                        @Value("${eagle.ai.v2.draft-ttl-minutes:15}") long draftTtlMinutes,
                                        @Value("${eagle.ai.v2.max-clarification-rounds:3}") int maxClarifyRounds) {
        return new AiExecutionKernel(store, journal, sink, engine, facts, routeGate, answerGate, drafts,
                pinner, registry, Instant::now, Duration.ofMinutes(Math.max(1, draftTtlMinutes)), 1,
                routerEnabled ? router : null, corrector, maxClarifyRounds);
    }

    @ConditionalOnProperty(name = "eagle.ai.v2.local-request-api-enabled", havingValue = "true", matchIfMissing = true)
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
    @ConditionalOnProperty(name = "eagle.ai.v2.local-request-api-enabled", havingValue = "true", matchIfMissing = true)
    public AiRequestExecutor aiV2RequestExecutor(AiRequestStore store, AiExecutionKernel kernel,
                                                 AiEventJournal journal, AiSessionGate sessionGate,
                                                 @org.springframework.beans.factory.annotation.Qualifier("aiV2Executor")
                                                 ThreadPoolTaskExecutor executor) {
        return new AiRequestExecutor(store, kernel, journal, sessionGate, executor);
    }

    @Bean
    @ConditionalOnProperty(name = "eagle.ai.v2.local-request-api-enabled", havingValue = "true", matchIfMissing = true)
    public ApplicationRunner aiV2Bootstrap(AiRequestService service, AiRequestExecutor executor) {
        return args -> {
            service.setDispatcher(executor::submit);
            service.recoverOnStartup();
        };
    }
}
