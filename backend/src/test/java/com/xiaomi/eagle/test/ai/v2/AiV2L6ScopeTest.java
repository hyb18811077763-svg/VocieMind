package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.ai.v2.AiConfigPinner;
import com.xiaomi.eagle.ai.v2.AiExecutionKernel;
import com.xiaomi.eagle.ai.v2.AiProductScopePort;
import com.xiaomi.eagle.ai.v2.AiRequestStatus;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.AnswerGate;
import com.xiaomi.eagle.ai.v2.ConditionalTriggerGate;
import com.xiaomi.eagle.ai.v2.InMemoryAiEventJournal;
import com.xiaomi.eagle.ai.v2.InMemoryAiRequestStore;
import com.xiaomi.eagle.ai.v2.InMemoryAiRouteDraftStore;
import com.xiaomi.eagle.ai.v2.RouteScopeGate;
import com.xiaomi.eagle.ai.v2.spring.L6FactsAssembler;
import com.xiaomi.eagle.ai.v2.spring.L6ProductScopePort;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricModels;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.metrics.MetricStatus;
import com.xiaomi.eagle.query.ProductCatalogPort;
import com.xiaomi.eagle.query.ProductService;
import com.xiaomi.eagle.query.QueryBudget;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryDataStatus;
import com.xiaomi.eagle.query.QueryProperties;
import com.xiaomi.eagle.query.QueryScope;
import com.xiaomi.eagle.query.QueryTimeRange;
import com.xiaomi.eagle.query.SearchView;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L6 口径回归：问答必须按 G2 冻结的 QueryContext 取数，取不到就要降级并点名。
 *
 * <p>真机事故：{@code r-v2-20261126c} 的 answer.gate 是
 * {@code metric-contract:SKIP(no-query-context)}、{@code totalComments=0}，
 * 而同一 SKU 同一周 L6 返回 T=1 —— 同一份数据两套口径，前端拿到的是错的。
 * 这里用假 MetricService/假商品端口把三条约束钉死：能解出商品就必须走 L6 覆写，
 * 解不出就必须 degraded 且在 missingItems 里写清「无可信范围」，越权仍然 403。
 */
class AiV2L6ScopeTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 26);
    private static final String DATASET = "ds:美妆:official";

    // ---------------------------------------------------------------- G2

    @Test
    void resolvesProductAndWeekFromChineseQuestion() {
        ScriptedScope scope = new ScriptedScope();
        RouteScopeGate gate = gate(scope);

        AiV2Models.RouteGateResult result = gate.pin(question("帮我看下 7002 本周的差评原因"),
                "req-l6-1");

        assertTrue(result.ok(), () -> "应能冻结范围，实际：" + result.rejection());
        assertEquals(List.of("7002"), result.route().skus());
        assertNotNull(result.route().context(), "解出商品就必须冻结 QueryContext");
        assertEquals(LocalDate.of(2026, 11, 23), result.route().intent().startDate(), "本周应从周一起");
        assertEquals(LocalDate.of(2026, 11, 25), result.route().intent().endDate(), "不含今天");
        assertEquals("SKU", scope.openedKind, "7002 是 sku，不能当成系列展开");
    }

    @Test
    void forbiddenDatasetIsRejectedInsteadOfSilentlyScoped() {
        RouteScopeGate gate = gate(new ScriptedScope());
        AiV2Models.RouteIntent intent = new AiV2Models.RouteIntent("7002 这周怎么样", "OVERVIEW", "7002",
                null, "denied:美妆:official", null, null, false);

        BusinessException error = assertThrows(BusinessException.class, () -> gate.pin(intent, "req-l6-2"));
        assertEquals(403, error.getCode());
    }

    @Test
    void ambiguousMentionAsksBackWithRealCandidates() {
        ScriptedScope scope = new ScriptedScope();
        scope.ambiguous = true;
        RouteScopeGate gate = gate(scope);

        AiV2Models.RouteGateResult result = gate.pin(question("美妆精华最近差评怎么这么多"),
                "req-l6-3");

        assertFalse(result.ok());
        assertTrue(result.clarification());
        assertEquals("SKU_AMBIGUOUS", result.rejection().code());
        assertEquals(List.of("7002", "7003"), result.rejection().candidates());
    }

    // ---------------------------------------------------------------- G4 + 内核

    @Test
    void answerMetricsAreOverwrittenByL6AuthoritativeValues() {
        ScriptedScope scope = new ScriptedScope();
        Captured captured = run(scope, "7002 本周的差评有多少", "本周只有 1 条负向反馈，已单独跟进");

        Map<String, Object> metrics = metricsOf(captured);
        // 引擎给的是 0；L6 口径 T=1，必须被覆写
        assertEquals(1L, asLong(metrics.get("T")), "T 必须取 L6 权威值");
        assertEquals(1L, asLong(metrics.get("totalComments")), "展示别名也必须跟着权威值");
        assertEquals(1L, asLong(metrics.get("negativeComments")));
        assertEquals("L6", captured.trusted.get("source"));
        assertFalse(isDegraded(captured), () -> "口径已校验，不该降级：" + captured.gate);
        assertTrue(checks(captured).stream().anyMatch(item -> item.startsWith("metric-contract:OK")),
                () -> "gate 必须是 OK 而不是 SKIP：" + captured.gate);
    }

    @Test
    void answerWithoutScopeIsDegradedAndNamesTheMissingScope() {
        ScriptedScope scope = new ScriptedScope();
        scope.recognize = false;
        Captured captured = run(scope, "最近整体反馈怎么样", "整体反馈比较平稳");

        assertTrue(isDegraded(captured), "没有 QueryContext 必须降级，不能把旧引擎数当可信值");
        assertTrue(checks(captured).contains("metric-contract:UNVERIFIED(no-query-context)"),
                () -> "gate 不允许静默 SKIP：" + captured.gate);
        assertTrue(String.valueOf(captured.answer.get("missingItems")).contains("无可信范围"),
                () -> "missingItems 必须点名缺范围：" + captured.answer);
        assertTrue(String.valueOf(captured.trusted.get("missingData")).contains("无可信范围"));
        assertEquals("LEGACY_ENGINE", captured.trusted.get("source"));
    }

    // ---------------------------------------------------------------- 真 L6 词面解析

    @Test
    void l6PortFindsSkuInsideChineseSentence() {
        QueryProperties properties = new QueryProperties();
        properties.setAllowedDatasetKeys(List.of(DATASET));
        ProductService products = new ProductService(new StubCatalog(), properties);
        L6ProductScopePort port = new L6ProductScopePort(products, null, new StubCatalog());

        Optional<AiProductScopePort.Resolution> hit = port.resolveMentioned("7002 本周的差评原因是什么");
        assertTrue(hit.isPresent(), "问题里的 sku 必须能识别出来");
        assertTrue(hit.get().found());
        assertEquals(List.of("7002"), hit.get().skus());
        assertEquals("SKU", hit.get().kind());

        // 行业词「美妆」不该被当成商品：否则每个问题都会被收窄到某个 sku
        assertTrue(port.resolveMentioned("美妆这个类目最近怎么样").isEmpty(),
                "泛行业词不能识别成商品");
    }

    // ---------------------------------------------------------------- 装配

    private RouteScopeGate gate(AiProductScopePort port) {
        return new RouteScopeGate(port, () -> TODAY, 92);
    }

    private AiV2Models.RouteIntent question(String text) {
        return new AiV2Models.RouteIntent(text, "NEGATIVE_REASON", null, null, DATASET, null, null, false);
    }

    /** 真内核 + 真 AnswerGate + 真 L6FactsAssembler，只有商品端口和 MetricService 是假的。 */
    private Captured run(ScriptedScope scope, String questionText, String narrative) {
        AiV2Harness harness = new AiV2Harness();
        RouteScopeGate gate = gate(scope);
        FakeMetrics metricService = new FakeMetrics();
        L6FactsAssembler facts = new L6FactsAssembler(metricService, null, new ConditionalTriggerGate());
        InMemoryAiRequestStore store = harness.store;
        AiExecutionKernel kernel = new AiExecutionKernel(store, harness.journal, harness.sink, harness.engine,
                facts, gate, new AnswerGate(), new InMemoryAiRouteDraftStore(), harness.pinner,
                harness.registry, Instant::now, Duration.ofMinutes(15), 1);

        harness.engine.text = narrative;
        harness.engine.conclusion = narrative;
        harness.engine.metrics = new LinkedHashMap<>(Map.of("T", 0, "totalComments", 0));
        harness.sink.payload = null;

        String requestId = "req-" + UUID.randomUUID().toString().substring(0, 8);
        var record = store.insert(record(requestId, questionText));
        store.markRunning(record.getId(), Instant.now());
        kernel.execute(record.getId());

        Map<String, Object> payload = harness.sink.payload;
        assertNotNull(payload, () -> "内核必须把答案交给 sink；events="
                + AiV2Harness.events(harness.journal, requestId) + " finished=" + harness.sink.finished);
        Map<String, Object> answer = map(payload.get("answer"));
        Map<String, Object> trusted = map(payload.get("trusted"));
        AiConfigPinner ignored = harness.pinner;
        assertNotNull(ignored);
        return new Captured(payload, answer, trusted, map(payload.get("gate")));
    }

    private com.xiaomi.eagle.ai.v2.AiRequestRecord record(String requestId, String questionText) {
        com.xiaomi.eagle.ai.v2.AiRequestRecord record = new com.xiaomi.eagle.ai.v2.AiRequestRecord();
        record.setId(UUID.randomUUID().toString());
        record.setOwnerHash(AiV2Harness.OWNER);
        record.setSessionId("session-" + requestId);
        record.setRequestId(requestId);
        record.setQuestion(questionText);
        record.setLocale("zh-CN");
        record.setDigest("digest-" + requestId);
        record.setBusinessDate(TODAY.toString());
        record.setSnapshotVersion("cfg-1");
        record.setRouteHintJson(com.xiaomi.eagle.ai.v2.RouteHints.encode(
                new AiV2Models.RouteIntent(questionText, "OVERVIEW", null, null, DATASET, null, null, false)));
        record.setStatus(AiRequestStatus.PENDING.name());
        record.setCreatedAt(Instant.now());
        return record;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> raw ? (Map<String, Object>) raw : Map.of();
    }

    private Map<String, Object> metricsOf(Captured captured) {
        return map(captured.answer.get("metrics"));
    }

    private boolean isDegraded(Captured captured) {
        return Boolean.TRUE.equals(captured.answer.get("degraded"))
                || Boolean.TRUE.equals(captured.gate.get("degraded"));
    }

    private List<String> checks(Captured captured) {
        Object checks = captured.gate.get("checks");
        List<String> items = new ArrayList<>();
        if (checks instanceof List<?> list) {
            list.forEach(item -> items.add(String.valueOf(item)));
        }
        return items;
    }

    private long asLong(Object value) {
        return value instanceof Number number ? number.longValue() : Long.parseLong(String.valueOf(value));
    }

    private record Captured(Map<String, Object> payload, Map<String, Object> answer,
                            Map<String, Object> trusted, Map<String, Object> gate) {
    }

    /** 商品端口：问题里认 7002/精华系列，7003 走系列命中，其余视为没识别到。 */
    private static final class ScriptedScope implements AiProductScopePort {

        boolean recognize = true;
        boolean ambiguous;
        String openedKind;

        @Override
        public String authorize(String datasetKey) {
            if (datasetKey != null && datasetKey.startsWith("denied")) {
                throw new BusinessException(403, "数据集不在授权范围内：" + datasetKey);
            }
            return datasetKey == null ? DATASET : datasetKey;
        }

        @Override
        public Resolution resolveSku(String sku) {
            if ("7002".equals(sku)) {
                return Resolution.found(List.of("7002"), null);
            }
            return Resolution.missing(List.of("7002"), "未找到该商品");
        }

        @Override
        public Optional<Resolution> resolveMentioned(String question) {
            if (!recognize || question == null) {
                return Optional.empty();
            }
            if (ambiguous) {
                return Optional.of(Resolution.ambiguous("SERIES", "美妆精华", List.of("7002", "7003"),
                        "关键词命中多个商品"));
            }
            if (question.contains("7002")) {
                return Optional.of(Resolution.found("SKU", "7002", List.of("7002"), null));
            }
            return Optional.empty();
        }

        @Override
        public Optional<QueryContext> openContext(String requestId, String datasetKey, String sku,
                                                  LocalDate startDate, LocalDate endDate) {
            return openContext(requestId, datasetKey, ProductTarget.ofSku(sku), startDate, endDate);
        }

        @Override
        public Optional<QueryContext> openContext(String requestId, String datasetKey, ProductTarget target,
                                                  LocalDate startDate, LocalDate endDate) {
            openedKind = target.kind();
            LocalDate start = startDate == null ? TODAY.minusDays(7) : startDate;
            LocalDate end = endDate == null ? TODAY.minusDays(1) : endDate;
            QueryProperties properties = new QueryProperties();
            QueryScope scope = new QueryScope(datasetKey, target.skus(), List.of(),
                    new QueryTimeRange(start.atStartOfDay(), end.plusDays(1).atStartOfDay()));
            return Optional.of(new QueryContext(requestId, scope, MetricContract.VERSION, "policy-1",
                    QueryBudget.of(properties),
                    new SearchView("eagle-mvp-reviews-official-v2", "eagle-mvp-reviews-official", true,
                            List.of(), List.of("alias:test"), List.of()),
                    LocalDateTime.now()));
        }
    }

    /** L6 口径：T=1/C=1/N=1（这条是负向），与引擎给的 0 冲突，正好验证覆写。 */
    private static final class FakeMetrics extends MetricService {

        FakeMetrics() {
            super(null, null);
        }

        @Override
        public MetricModels.MetricComputation compute(QueryContext context, MetricRequest request) {
            MetricModels.MetricSnapshot snapshot = new MetricModels.MetricSnapshot(1, 1, 1, 1, 0, 1, null,
                    QueryDataStatus.OK, List.of(), "rv-l6-1");
            List<MetricModels.MetricValue> values = List.of(
                    new MetricModels.MetricValue(MetricContract.MetricId.T, null, 1L, MetricStatus.OK, null,
                            null, null),
                    new MetricModels.MetricValue(MetricContract.MetricId.C, null, 1L, MetricStatus.OK, null,
                            null, null),
                    new MetricModels.MetricValue(MetricContract.MetricId.N, null, 1L, MetricStatus.OK, null,
                            null, null),
                    // sentiment 分桶：正向 0 / 中性 0 / 负向 1 / 未确认 0（1 + 0 + 0 == C）
                    new MetricModels.MetricValue(MetricContract.MetricId.POSITIVE, null, 0L, MetricStatus.ZERO,
                            null, null, null),
                    new MetricModels.MetricValue(MetricContract.MetricId.NEUTRAL, null, 0L, MetricStatus.ZERO,
                            null, null, null),
                    new MetricModels.MetricValue(MetricContract.MetricId.NEGATIVE, null, 1L, MetricStatus.OK,
                            null, null, null),
                    new MetricModels.MetricValue(MetricContract.MetricId.UNCONFIRMED, null, 0L,
                            MetricStatus.ZERO, null, null, null),
                    new MetricModels.MetricValue(MetricContract.MetricId.RATIO_N_T, 1.0d, null, MetricStatus.OK,
                            1L, 1L, null),
                    new MetricModels.MetricValue(MetricContract.MetricId.RATIO_N_C, 1.0d, null, MetricStatus.OK,
                            1L, 1L, null),
                    new MetricModels.MetricValue(MetricContract.MetricId.RATIO_P_C, 0.0d, null,
                            MetricStatus.ZERO, 0L, 1L, null),
                    // 情感指数：正向 0 / 负向 1 → -100.00（P+N>0，所以是真实值不是 N/A）
                    new MetricModels.MetricValue(MetricContract.MetricId.PSI, -100.0d, null, MetricStatus.OK,
                            0L, 1L, null));
            return new MetricModels.MetricComputation(context, snapshot, MetricContract.defaults(), values,
                    List.of(new MetricModels.DayPoint(LocalDate.of(2026, 11, 25), 1L, 1L, 1L)),
                    List.of(), List.of(), List.of(), QueryDataStatus.OK, List.of());
        }

        @Override
        public MetricModels.MetricComputation previous(QueryContext context, MetricRequest request) {
            return compute(context, request);
        }
    }

    /** 维表：7002 的标题里没有「美妆」，行业词不该被命中。 */
    private static final class StubCatalog implements ProductCatalogPort {

        @Override
        public List<Row> products() {
            return List.of(new Row(1L, "7002", "光感精华液 30ml", "ON_SALE", "EXT-7002", 1L, 2L));
        }

        @Override
        public List<AliasRow> aliases() {
            return List.of(new AliasRow("SKU", "光感精华", 1L));
        }
    }
}
