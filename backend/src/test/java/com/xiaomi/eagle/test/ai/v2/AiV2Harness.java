package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.conversation.AiActiveRunRegistry;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.ai.prompt.AiConfigProvider;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.prompt.AiPromptBundle;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import com.xiaomi.eagle.ai.v2.AiAnswerEngine;
import com.xiaomi.eagle.ai.v2.AiConfigPinner;
import com.xiaomi.eagle.ai.v2.AiEventJournal;
import com.xiaomi.eagle.ai.v2.AiExecutionKernel;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiFactsAssembler;
import com.xiaomi.eagle.ai.v2.AiProductScopePort;
import com.xiaomi.eagle.ai.v2.AiRequestExecutor;
import com.xiaomi.eagle.ai.v2.AiRequestRecord;
import com.xiaomi.eagle.ai.v2.AiRequestService;
import com.xiaomi.eagle.ai.v2.AiRequestStatus;
import com.xiaomi.eagle.ai.v2.AiResultSink;
import com.xiaomi.eagle.ai.v2.AiSessionGate;
import com.xiaomi.eagle.ai.v2.AiV2Exception;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.AnswerGate;
import com.xiaomi.eagle.ai.v2.ConditionalTriggerGate;
import com.xiaomi.eagle.ai.v2.InMemoryAiEventJournal;
import com.xiaomi.eagle.ai.v2.InMemoryAiRequestStore;
import com.xiaomi.eagle.ai.v2.InMemoryAiRouteDraftStore;
import com.xiaomi.eagle.ai.v2.RouteHints;
import com.xiaomi.eagle.ai.v2.RouteScopeGate;
import com.xiaomi.eagle.query.QueryContext;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 离线测试装配：真内核 + 真内存存储，假商品端口/引擎/事实/结果桥。
 *
 * <p>不启动 Spring、不连 MySQL/Redis/DeepSeek/ES：所有外部依赖都是本包内的可控实现，
 * 因此能精确验证「谁先提交终态」「预算什么时候不给」「重连会不会漏事件」。
 */
final class AiV2Harness {

    static final String OWNER = "owner-1";
    static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 11, 25);

    final InMemoryAiRequestStore store = new InMemoryAiRequestStore();
    final InMemoryAiEventJournal journal = new InMemoryAiEventJournal();
    final InMemoryAiRouteDraftStore drafts = new InMemoryAiRouteDraftStore();
    final AiActiveRunRegistry registry = new AiActiveRunRegistry();
    final AiSessionGate sessionGate = new AiSessionGate();
    final FakeProductScope products = new FakeProductScope();
    final FakeSink sink = new FakeSink();
    final FakeEngine engine = new FakeEngine();
    final FakeFacts facts = new FakeFacts();
    final RouteScopeGate routeGate = new RouteScopeGate(products, () -> BUSINESS_DATE, 92);
    final AnswerGate answerGate = new AnswerGate();
    final ConditionalTriggerGate conditionalGate = new ConditionalTriggerGate();
    final AtomicReference<AiConfigSnapshot> config = new AtomicReference<>(snapshot("cfg-1", 3, 4));
    final AiConfigPinner pinner = new AiConfigPinner(config::get, config.get());
    final AiRequestService service;
    final AiExecutionKernel kernel;
    final AiRequestExecutor executor;
    final ExecutorService workers = Executors.newCachedThreadPool();

    AiV2Harness() {
        this(runtime(3, 4));
    }

    AiV2Harness(AiRuntimeSettings runtime) {
        config.set(snapshot(runtime, "cfg-1"));
        service = new AiRequestService(store, journal, sessionGate, routeGate, drafts, pinner, sink, registry);
        kernel = new AiExecutionKernel(store, journal, sink, engine, facts, routeGate, answerGate, drafts,
                pinner, registry, Instant::now, Duration.ofMinutes(15), 1);
        executor = new AiRequestExecutor(store, kernel, journal, sessionGate, workers,
                new com.xiaomi.eagle.ai.v2.AiWorkerIdentity(), 60, 10);
        service.setDispatcher(executor::submit);
    }

    /** 切换「远端配置」：已固定的旧版本仍能按版本回查，新请求拿到新版本。 */
    AiConfigSnapshot switchConfig(String version, int maxTools, int maxModels) {
        AiConfigSnapshot next = snapshot(runtime(maxTools, maxModels), version);
        config.set(next);
        return next;
    }

    static AiRuntimeSettings runtime(int maxTools, int maxModels) {
        return new AiRuntimeSettings("test-runtime", "fake", false, "fake-model", 0.0d, 256,
                5_000L, 20_000L, maxTools, maxModels, 4, 8_000);
    }

    static AiConfigSnapshot snapshot(String version, int maxTools, int maxModels) {
        return snapshot(runtime(maxTools, maxModels), version);
    }

    static AiConfigSnapshot snapshot(AiRuntimeSettings runtime, String version) {
        AiPromptBundle prompts = AiConfigManager.loadLocalPrompts();
        return new AiConfigSnapshot(prompts, runtime, "prompt-" + version, "runtime-" + version, version,
                AiConfigSnapshot.SOURCE_LOCAL, AiConfigSnapshot.SOURCE_LOCAL, Instant.now());
    }

    AiV2Models.SubmitCommand command(String sessionId, String requestId, String question) {
        return new AiV2Models.SubmitCommand(sessionId, requestId, question, "zh-CN", BUSINESS_DATE,
                null, null, "", null, null);
    }

    AiV2Models.Submission submit(String sessionId, String requestId, String question) {
        return service.submit(OWNER, command(sessionId, requestId, question));
    }

    AiRequestRecord record(String requestId) {
        return service.require(OWNER, requestId);
    }

    /** 落一条记录（模拟上个进程留下的数据，绕过收单路径）。 */
    AiRequestRecord seed(String requestId, String status) {
        AiRequestRecord record = new AiRequestRecord();
        record.setId(UUID.randomUUID().toString());
        record.setOwnerHash(OWNER);
        record.setSessionId("session-" + requestId);
        record.setRequestId(requestId);
        record.setQuestion("整体最近的负向反馈怎么样");
        record.setLocale("zh-CN");
        record.setDigest("digest-" + requestId);
        record.setBusinessDate(BUSINESS_DATE.toString());
        record.setSnapshotVersion("cfg-1");
        record.setRouteHintJson(RouteHints.encode(new AiV2Models.RouteIntent(
                "整体最近的负向反馈怎么样", "OVERVIEW", null, null, null, null, null, false)));
        record.setStatus(status);
        record.setCreatedAt(Instant.now());
        if (AiRequestStatus.RUNNING.name().equals(status)) {
            // 模拟上一进程领取后崩溃：租约已过期，供周期回收测试使用。
            record.setAttempts(1);
            record.setWorkerId("seed-worker");
            record.setLeaseExpiresAt(Instant.now().minusSeconds(60));
        }
        AiRequestRecord stored = store.insert(record);
        return store.findById(stored.getId()).orElseThrow();
    }

    void shutdown() {
        workers.shutdownNow();
    }

    static final class FakeProductScope implements AiProductScopePort {
        final Map<String, List<String>> known = Map.of(
                "SKU-1", List.of("SKU-1"),
                "SKU-2", List.of("SKU-2"));

        @Override
        public String authorize(String datasetKey) {
            if (datasetKey != null && datasetKey.startsWith("denied")) {
                throw AiV2Exception.forbidden("DATASET_FORBIDDEN", "无权访问该数据集");
            }
            return datasetKey == null ? "demo" : datasetKey;
        }

        @Override
        public Resolution resolveSku(String sku) {
            if ("AMB".equalsIgnoreCase(sku)) {
                return Resolution.ambiguous(List.of("SKU-1", "SKU-2"), "关键词命中多个商品");
            }
            List<String> hit = known.get(sku);
            if (hit != null) {
                return Resolution.found(hit, null);
            }
            return Resolution.missing(List.of("SKU-1", "SKU-2"), "未找到该商品，请从候选中选择");
        }

        @Override
        public Optional<QueryContext> openContext(String requestId, String datasetKey, String sku,
                                                  LocalDate startDate, LocalDate endDate) {
            return Optional.empty();
        }
    }

    static final class FakeSink implements AiResultSink {
        final List<String> userMessages = new CopyOnWriteArrayList<>();
        final AtomicBoolean allowComplete = new AtomicBoolean(true);
        final List<String> finished = new CopyOnWriteArrayList<>();
        volatile String completedText;
        /** 最近一次落库的 answer/trusted/gate 全量载荷，供断言口径与降级标记。 */
        volatile Map<String, Object> payload;

        @Override
        public void appendUserMessage(AiRequestRecord record, AiConfigSnapshot snapshot) {
            if (!userMessages.contains(record.getRequestId())) {
                userMessages.add(record.getRequestId());
            }
        }

        @Override
        public String history(String sessionId, AiRuntimeSettings settings) {
            return "";
        }

        @Override
        public boolean complete(AiRequestRecord record, Map<String, Object> answerPayload, String text,
                                Map<String, Object> extra) {
            if (!allowComplete.get()) {
                return false;
            }
            completedText = text;
            payload = answerPayload;
            return true;
        }

        @Override
        public void finish(AiRequestRecord record, String state, String errorCode, String reason) {
            finished.add(record.getRequestId() + ":" + state + ":" + errorCode);
        }
    }

    static final class FakeFacts implements AiFactsAssembler {
        volatile List<AiV2Models.ConditionalOutcome> conditionals = List.of();
        volatile String metricContractVersion;

        @Override
        public AiV2Models.TrustedFacts assemble(AiV2Models.PinnedRoute route, AiV2Models.EngineAnswer answer,
                                                AiExecutionState state, AiRunContext context) {
            return new AiV2Models.TrustedFacts(route, answer.metrics(), answer.chartSeries(),
                    answer.evidenceIds(), answer.taskIds(), answer.allowedNumbers(), conditionals,
                    List.of(), metricContractVersion, null, answer.resultVersion(), List.of());
        }
    }

    static final class FakeEngine implements AiAnswerEngine {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicBoolean block = new AtomicBoolean();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean toolAllowedAfterCancel = new AtomicBoolean(true);
        volatile List<String> tools = List.of("T001");
        volatile String text = "共 100 条负向反馈，主要集中在物流时效";
        volatile String conclusion = "结论：负向反馈偏高，建议优先处理物流";
        /** 引擎自己算的指标：与 L6 冲突时必须以 L6 为准。 */
        volatile Map<String, Object> metrics = Map.of("total", 100, "negative", 100);

        @Override
        public AiV2Models.EngineAnswer answer(AiV2Models.EngineRequest request, AiRunContext context,
                                              AiExecutionState state) {
            calls.incrementAndGet();
            for (String tool : tools) {
                if (state.tryStartTool(tool, "view-" + tool)) {
                    state.recordTool(tool, true, null, "view-" + tool);
                }
            }
            if (block.get()) {
                started.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                toolAllowedAfterCancel.set(state.tryStartTool("T002", "after-cancel"));
            }
            return new AiV2Models.EngineAnswer(
                    new AiV2Models.NarrativeDraft(text, conclusion, "fake", Set.of(),
                            Set.of("OVERVIEW"), null, List.of()),
                    "fake", "OK", metrics,
                    Set.of("OVERVIEW"), List.of("ev-1"), Map.of("total", 100, "negative", 100),
                    List.of(), AnswerGate.allowedOf(100), List.of(), List.of(), "mc-1", "rv-1", null);
        }
    }

    /** 供测试构造一条带条件的答案事实。 */
    static List<AiV2Models.ConditionalOutcome> outcome(String verdict) {
        return List.of(new AiV2Models.ConditionalOutcome(AiV2Models.ConditionalOutcome.RULE_T002, verdict,
                "test", "policy-1", List.of()));
    }

    static List<String> events(AiEventJournal journal, String requestId) {
        List<String> names = new ArrayList<>();
        journal.after(requestId, 0).forEach(event -> names.add(event.event()));
        return names;
    }

    /** 等待条件成立（异步执行用），超时直接失败。 */
    void awaitUntil(java.util.function.BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("等待超时");
    }
}
