package com.xiaomi.eagle.ai.v2.spring;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.conversation.AiActiveRunRegistry;
import com.xiaomi.eagle.ai.prompt.AiCanonicalJson;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.ai.prompt.AiConfigParser;
import com.xiaomi.eagle.ai.prompt.AiConfigProvider;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.prompt.AiPromptBundle;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import com.xiaomi.eagle.ai.v2.AiAnswerEngine;
import com.xiaomi.eagle.ai.v2.AiConfigPinner;
import com.xiaomi.eagle.ai.v2.AiEventJournal;
import com.xiaomi.eagle.ai.v2.AiExecutionKernel;
import com.xiaomi.eagle.ai.v2.AiNarrativeCorrector;
import com.xiaomi.eagle.ai.v2.AiProductScopePort;
import com.xiaomi.eagle.ai.v2.AiRequestExecutor;
import com.xiaomi.eagle.ai.v2.AiRequestService;
import com.xiaomi.eagle.ai.v2.AiRequestStore;
import com.xiaomi.eagle.ai.v2.AiResultSink;
import com.xiaomi.eagle.ai.v2.AiRouteDraftStore;
import com.xiaomi.eagle.ai.v2.AiSessionGate;
import com.xiaomi.eagle.ai.v2.AiV2Router;
import com.xiaomi.eagle.ai.v2.AnswerGate;
import com.xiaomi.eagle.ai.v2.ConditionalTriggerGate;
import com.xiaomi.eagle.ai.v2.DegradingRouteDraftStore;
import com.xiaomi.eagle.ai.v2.InMemoryAiRouteDraftStore;
import com.xiaomi.eagle.ai.v2.RouteScopeGate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * AI 微服务 V2.1 装配：
 * - Redis 分布式 SessionGate (Lua 单飞)
 * - Redis Stream EventJournal (Last-Event-ID 重放)
 * - Redis Pub/Sub CancelCoordinator (跨实例取消协同)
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

    @Bean(name = "aiRuntimeRedisFactory")
    @ConditionalOnProperty(name = "voicemind.ai.redis.enabled", havingValue = "true")
    public LettuceConnectionFactory aiRuntimeRedisFactory(
            @Value("${voicemind.ai.redis.host:127.0.0.1}") String host,
            @Value("${voicemind.ai.redis.port:6379}") int port,
            @Value("${voicemind.ai.redis.username:}") String username,
            @Value("${voicemind.ai.redis.password:}") String password,
            @Value("${voicemind.ai.redis.timeout-ms:1500}") long timeoutMs) {
        RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(host, port);
        if (username != null && !username.isBlank()) {
            cfg.setUsername(username);
        }
        if (password != null && !password.isEmpty()) {
            cfg.setPassword(RedisPassword.of(password));
        }
        LettuceClientConfiguration clientCfg = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(Math.max(300L, timeoutMs)))
                .build();
        LettuceConnectionFactory factory = new LettuceConnectionFactory(cfg, clientCfg);
        factory.afterPropertiesSet();
        return factory;
    }

    @Bean(name = "aiRuntimeRedisTemplate")
    @ConditionalOnProperty(name = "voicemind.ai.redis.enabled", havingValue = "true")
    public StringRedisTemplate aiRuntimeRedisTemplate(
            @Qualifier("aiRuntimeRedisFactory") LettuceConnectionFactory factory) {
        StringRedisTemplate tpl = new StringRedisTemplate(factory);
        tpl.afterPropertiesSet();
        return tpl;
    }

    @Bean
    public AiEventJournal aiV2EventJournal(
            @Qualifier("aiRuntimeRedisTemplate") ObjectProvider<StringRedisTemplate> redisTemplate,
            ObjectMapper objectMapper,
            @Value("${voicemind.ai.redis.stream-ttl-seconds:1800}") long streamTtlSeconds) {
        return new RedisStreamAiEventJournal(redisTemplate.getIfAvailable(), objectMapper, streamTtlSeconds);
    }

    @Bean
    public AiSessionGate aiV2SessionGate(
            @Qualifier("aiRuntimeRedisTemplate") ObjectProvider<StringRedisTemplate> redisTemplate,
            @Value("${voicemind.ai.redis.session-ttl-seconds:300}") long sessionTtlSeconds) {
        return new RedisAiSessionGate(redisTemplate.getIfAvailable(), sessionTtlSeconds);
    }

    @Bean
    public RedisCancelCoordinator aiCancelCoordinator(
            @Qualifier("aiRuntimeRedisTemplate") ObjectProvider<StringRedisTemplate> redisTemplate) {
        return new RedisCancelCoordinator(redisTemplate.getIfAvailable());
    }

    @Bean
    @ConditionalOnProperty(name = "voicemind.ai.redis.enabled", havingValue = "true")
    public RedisMessageListenerContainer aiCancelListenerContainer(
            @Qualifier("aiRuntimeRedisFactory") LettuceConnectionFactory factory,
            RedisCancelCoordinator coordinator) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(factory);
        container.addMessageListener(coordinator, new ChannelTopic(RedisCancelCoordinator.CHANNEL_CANCEL));
        return container;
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

    @Bean
    @Primary
    public AiRouteDraftStore aiV2RouteDraftStore(
            JpaAiRouteDraftStore jpa,
            @Qualifier("aiRuntimeRedisTemplate") ObjectProvider<StringRedisTemplate> redisTemplate,
            @Value("${eagle.ai.v2.draft-store:memory}") String mode,
            @Value("${eagle.ai.v2.draft-ttl-minutes:15}") long draftTtlMinutes) {
        if ("mysql".equalsIgnoreCase(mode)) {
            return new DegradingRouteDraftStore(jpa, new InMemoryAiRouteDraftStore());
        }
        StringRedisTemplate tpl = redisTemplate.getIfAvailable();
        if ("redis".equalsIgnoreCase(mode) && tpl != null) {
            RedisAiRouteDraftStore redisStore = new RedisAiRouteDraftStore(
                    tpl, Duration.ofMinutes(Math.max(1, draftTtlMinutes)));
            return new DegradingRouteDraftStore(redisStore, jpa);
        }
        return new DegradingRouteDraftStore(new InMemoryAiRouteDraftStore(), jpa);
    }

    @Bean
    @Primary
    public AiAnswerEngine aiV2AnswerEngine(com.xiaomi.eagle.ai.v2.harness.HarnessAnswerEngine harnessEngine) {
        return harnessEngine;
    }

    @Bean
    public AiRequestService aiV2RequestService(AiRequestStore store, AiEventJournal journal,
                                               AiSessionGate sessionGate, RouteScopeGate routeGate,
                                               AiRouteDraftStore drafts, AiConfigPinner pinner,
                                               AiResultSink sink, AiActiveRunRegistry registry,
                                               RedisCancelCoordinator cancelCoordinator,
                                               AiDatabaseClock databaseClock,
                                               @Value("${eagle.ai.v2.router-enabled:true}") boolean routerEnabled) {
        return new AiRequestService(store, journal, sessionGate, routeGate, drafts, pinner, sink, registry,
                databaseClock::now, routerEnabled, cancelCoordinator::publishCancel);
    }

    @Bean
    public AiExecutionKernel aiV2Kernel(AiRequestStore store, AiEventJournal journal, AiResultSink sink,
                                        AiAnswerEngine engine,
                                        com.xiaomi.eagle.ai.v2.AiFactsAssembler facts,
                                        RouteScopeGate routeGate, AnswerGate answerGate,
                                        AiRouteDraftStore drafts, AiConfigPinner pinner,
                                        AiActiveRunRegistry registry,
                                        com.xiaomi.eagle.ai.v2.harness.HarnessRouteDraftAgent harnessRouter,
                                        AiNarrativeCorrector corrector,
                                        ObjectProvider<com.xiaomi.eagle.ai.v2.harness.AnalysisSnapshotStore> snapshotStoreProvider,
                                        ObjectProvider<com.xiaomi.eagle.ai.v2.harness.OnDemandReportPort> onDemandReportPortProvider,
                                        ObjectProvider<com.xiaomi.eagle.ai.v2.harness.LocalAnalyticsPort> remoteAnalyticsPortProvider,
                                        @Value("${eagle.ai.v2.router-enabled:true}") boolean routerEnabled,
                                        @Value("${eagle.ai.v2.draft-ttl-minutes:15}") long draftTtlMinutes,
                                        @Value("${eagle.ai.v2.max-clarification-rounds:3}") int maxClarifyRounds) {
        AiV2Router activeRouter = routerEnabled ? harnessRouter : null;
        AiExecutionKernel kernel = new AiExecutionKernel(store, journal, sink, engine, facts, routeGate, answerGate, drafts,
                pinner, registry, Instant::now, Duration.ofMinutes(Math.max(1, draftTtlMinutes)), 1,
                activeRouter, corrector, maxClarifyRounds);
        kernel.configureHarnessPorts(
                snapshotStoreProvider.getIfAvailable(),
                onDemandReportPortProvider.getIfAvailable(),
                remoteAnalyticsPortProvider.getIfAvailable());
        return kernel;
    }

    @Bean(name = "aiHeartbeat", destroyMethod = "shutdown")
    public ThreadPoolTaskScheduler aiHeartbeat() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("eagle-ai-hb-");
        scheduler.initialize();
        return scheduler;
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
                                                 @Qualifier("aiV2Executor") ThreadPoolTaskExecutor executor,
                                                 com.xiaomi.eagle.ai.v2.AiWorkerIdentity workerIdentity,
                                                 AiDatabaseClock databaseClock,
                                                 @Value("${eagle.ai.v2.lease-seconds:60}") long leaseSeconds,
                                                 @Value("${eagle.ai.v2.renew-seconds:10}") long renewSeconds) {
        return new AiRequestExecutor(store, kernel, journal, sessionGate, executor,
                workerIdentity, leaseSeconds, renewSeconds, databaseClock::now);
    }

    @Bean
    public ApplicationRunner aiV2Bootstrap(AiRequestService service,
                                           AiRequestExecutor executor,
                                           AiRequestStore store,
                                           AiActiveRunRegistry registry,
                                           RedisCancelCoordinator cancelCoordinator) {
        return args -> {
            // ① 广播收到内部主键后，仅取消该请求所属用户的活动任务。
            cancelCoordinator.registerLocalHandler("ai-active-run", internalId -> store.findById(internalId)
                    .filter(record -> "CANCELLED".equals(record.getStatus()))
                    .ifPresent(record -> registry.cancel(record.getOwnerHash(), record.getRequestId(),
                            "DISTRIBUTED_CANCEL")));
            service.setDispatcher(executor::submit);
            service.recoverOnStartup();
        };
    }
}
