package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.v2.AiAnswerEngine;
import com.xiaomi.eagle.ai.v2.AiExecutionKernel;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiProductScopePort;
import com.xiaomi.eagle.ai.v2.AiRequestRecord;
import com.xiaomi.eagle.ai.v2.AiRequestStatus;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.AnswerGate;
import com.xiaomi.eagle.ai.v2.ConditionalTriggerGate;
import com.xiaomi.eagle.ai.v2.InMemoryAiRouteDraftStore;
import com.xiaomi.eagle.ai.v2.RouteHints;
import com.xiaomi.eagle.ai.v2.RouteScopeGate;
import com.xiaomi.eagle.ai.v2.spring.L6FactsAssembler;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.metrics.MetricModels;
import com.xiaomi.eagle.metrics.MetricService;
import com.xiaomi.eagle.metrics.MetricStatus;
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
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L6 指标权威性回归：正向/中性等派生指标只能由契约 T/C/N 推出，旧引擎的数字不许进 trusted。
 *
 * <p>真机事故：{@code r-v2-20261126c} 的 trusted.metrics 里 T=1/C=1/N=0（L6 正确），
 * 同一份结果却带着 {@code goodCount=0, midCount=0}（旧引擎值原样漏过），前端读哪个都能自相矛盾。
 *
 * <p>这里用假 MetricService + 假商品端口跑真内核 + 真 AnswerGate + 真 L6FactsAssembler，
 * 把五条约束钉死：派生规则、缺项不填 0、覆盖留痕、无上下文不采信旧引擎数字。
 */
class AiV2L6MetricAuthorityTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 26);
    private static final String DATASET = "ds:美妆:official";
    private static final String UNKNOWN = L6FactsAssembler.UNKNOWN_VALUE;

    // ---------------------------------------------------------------- 派生规则

    @Test
    void singleNegativeSampleDerivesGoodCountOneNotZero() {
        // L6：T=1/C=1/N=0（那条样本是正向）；旧引擎却算成 good=0/mid=0/bad=1
        Captured captured = run(new ScriptedScope(), contract(1, 1, 0, 0),
                legacy(Map.of("goodCount", 0, "midCount", 0, "badCount", 1, "totalComments", 1)),
                "本周只有 1 条反馈，已单独跟进");

        Map<String, Object> metrics = trustedMetrics(captured);
        assertEquals(1L, asLong(metrics.get("goodCount")), () -> "好评 = C - N = 1，不能用旧引擎的 0：" + metrics);
        assertEquals(1L, asLong(metrics.get("positiveCount")), "positiveCount 与 goodCount 必须同源同值");
        assertEquals(0L, asLong(metrics.get("midCount")), "中评 = T - C = 0");
        assertEquals(0L, asLong(metrics.get("neutralCount")));
        assertEquals(0L, asLong(metrics.get("badCount")), "差评 = N = 0");
        assertEquals(0L, asLong(metrics.get("negativeCount")));
        assertEquals(1L, asLong(metrics.get("T")));
        assertEquals(1L, asLong(metrics.get("C")));
        assertEquals(0L, asLong(metrics.get("N")));
        // 回答体（前端直接读的那份）也必须是同一个数，不能只在 trusted 里对
        Map<String, Object> answerMetrics = map(captured.answer.get("metrics"));
        assertEquals(1L, asLong(answerMetrics.get("goodCount")), () -> "answer.metrics 也要是 1：" + answerMetrics);
        assertEquals(0L, asLong(answerMetrics.get("midCount")));
        assertFalse(isDegraded(captured), () -> "契约完整时不该降级：" + captured.gate);
    }

    @Test
    void sentimentDistributionComesFromBucketsNotFromCAndN() {
        // 正向 1 / 中性 1 / 负向 1 / 未确认 2 → 真实 T=5、C=3、N=1；
        // 旧公式 C-N=2（好评虚高）、T-C=2（把未确认当中评）都是错的
        Captured captured = run(new ScriptedScope(), distribution(5, 3, 1, 1, 1, 0),
                legacy(Map.of("goodCount", 2, "midCount", 2, "badCount", 1, "totalComments", 5)),
                "本周共 5 条反馈，其中 1 条负向");

        Map<String, Object> metrics = trustedMetrics(captured);
        assertEquals(1L, asLong(metrics.get("goodCount")), () -> "好评 = POSITIVE = 1，不是 C-N： " + metrics);
        assertEquals(1L, asLong(metrics.get("midCount")), "中评 = NEUTRAL = 1，不是 T-C");
        assertEquals(1L, asLong(metrics.get("badCount")), "差评 = NEGATIVE = 1");
        assertEquals(2L, asLong(metrics.get("unconfirmedCount")), "未确认 = T - C = 2");
        assertEquals(1L, asLong(metrics.get("positiveCount")));
        assertEquals(1L, asLong(metrics.get("neutralCount")));
        assertEquals(1L, asLong(metrics.get("negativeCount")));
        assertEquals(5L, asLong(metrics.get("T")));
        assertEquals(3L, asLong(metrics.get("C")));
        assertEquals(1L, asLong(metrics.get("N")));
        assertEquals(List.of(1L, 1L, 1L, 2L, 5L, 3L), distributionOf(metrics),
                () -> "sentimentDistribution 必须与同样的四项一致：" + metrics.get("sentimentDistribution"));
        assertEquals("OK", distributionStatus(metrics));
        assertEquals(33.33d, ((Number) metrics.get("positiveOfConfirmed")).doubleValue(), 0.0001, "正面率 = P/C");
        assertFalse(isDegraded(captured), () -> "契约完整时不该降级：" + captured.gate);
        assertTrue(checks(captured).stream().noneMatch(item -> item.contains("CONSISTENCY_FAILED")),
                () -> "四项对账通过时不该报不一致：" + captured.gate);
    }

    @Test
    void allNeutralRangeGivesZeroGoodAndThreeMid() {
        // T=3、C=3 全是已确认中性：好评 0、中评 3、差评 0，未确认 0
        Captured captured = run(new ScriptedScope(), distribution(3, 3, 0, 0, 3, 0),
                legacy(Map.of("goodCount", 3, "midCount", 0, "badCount", 0, "totalComments", 3)),
                "本周 3 条反馈都是中性描述");

        Map<String, Object> metrics = trustedMetrics(captured);
        assertEquals(0L, asLong(metrics.get("goodCount")), () -> "中性不能算进好评：" + metrics);
        assertEquals(3L, asLong(metrics.get("midCount")));
        assertEquals(0L, asLong(metrics.get("badCount")));
        assertEquals(0L, asLong(metrics.get("unconfirmedCount")), "中性是已确认，不是未确认");
        assertEquals(3L, asLong(metrics.get("C")));
        assertFalse(isDegraded(captured), () -> "3 + 0 + 0 == C=3，不该降级：" + captured.gate);
    }

    @Test
    void allUnconfirmedRangeKeepsCountsZeroAndPositiveRatioNotApplicable() {
        // T=4、C=0 全未确认：三项都是 0（不是 UNKNOWN），正面率分母为零 → N/A（不是 0%）
        Captured captured = run(new ScriptedScope(), distribution(4, 0, 0, 0, 0, 0),
                legacy(Map.of("goodCount", 9, "midCount", 9, "badCount", 9, "totalComments", 4)),
                "本周 4 条反馈情感都还没判出来");

        Map<String, Object> metrics = trustedMetrics(captured);
        assertEquals(0L, asLong(metrics.get("goodCount")), () -> "全未确认时好评确实是 0：" + metrics);
        assertEquals(0L, asLong(metrics.get("midCount")), "未确认不能当中评");
        assertEquals(0L, asLong(metrics.get("badCount")));
        assertEquals(4L, asLong(metrics.get("unconfirmedCount")));
        assertEquals(0L, asLong(metrics.get("C")));
        assertNull(metrics.get("positiveOfConfirmed"), () -> "C=0 时正面率必须是 N/A（null），不能写 0：" + metrics);
        assertFalse(isDegraded(captured), () -> "0 + 4 == T=4，不缺项也不该降级：" + captured.gate);
    }

    @Test
    void emptyRangeIsZeroNotUnknown() {
        Captured captured = run(new ScriptedScope(), distribution(0, 0, 0, 0, 0, 0),
                legacy(Map.of("goodCount", 3, "midCount", 1, "badCount", 0, "totalComments", 4)),
                "本周范围内没有反馈");

        Map<String, Object> metrics = trustedMetrics(captured);
        assertEquals(0L, asLong(metrics.get("T")));
        assertEquals(0L, asLong(metrics.get("goodCount")));
        assertEquals(0L, asLong(metrics.get("midCount")));
        assertEquals(0L, asLong(metrics.get("badCount")));
        assertEquals(0L, asLong(metrics.get("unconfirmedCount")));
        assertEquals("ZERO", distributionStatus(metrics), () -> "空范围是完整口径下的 0：" + metrics);
        assertFalse(isDegraded(captured), () -> "空范围不该判缺项：" + captured.gate);
    }

    // ---------------------------------------------------------------- 分片失败 / 缺聚合

    @Test
    void missingSentimentAggregationIsUnknownNotZero() {
        Captured captured = run(new ScriptedScope(), sentimentMissing(5, 3, 1),
                legacy(Map.of("goodCount", 0, "midCount", 0, "badCount", 0, "totalComments", 5)),
                "本周反馈见统计结果");

        Map<String, Object> metrics = trustedMetrics(captured);
        assertEquals(UNKNOWN, metrics.get("goodCount"), () -> "分桶缺失必须写 unknown：" + metrics);
        assertEquals(UNKNOWN, metrics.get("midCount"));
        assertEquals(UNKNOWN, metrics.get("badCount"));
        assertEquals(UNKNOWN, metrics.get("unconfirmedCount"));
        assertEquals(3L, asLong(metrics.get("C")), "C 本身可用，不能因为分布缺失而被清掉");
        assertEquals("MISSING", distributionStatus(metrics));
        assertTrue(isDegraded(captured), () -> "缺聚合必须降级：" + captured.gate);
        assertTrue(checks(captured).stream().anyMatch(item -> item.contains("metric-contract:MISSING")),
                () -> "gate 必须有 MISSING 标记：" + captured.gate);
    }

    @Test
    void shardFailedSentimentAggregationIsUnknownNotZero() {
        // 分片失败：T/C/N 只能说「至少这么多」，此时四项分布不可与 C 对账
        Captured captured = run(new ScriptedScope(), degraded(5, 3, 1, 1, 1),
                legacy(Map.of("goodCount", 1, "midCount", 1, "badCount", 1, "totalComments", 5)),
                "本周反馈见统计结果");

        Map<String, Object> metrics = trustedMetrics(captured);
        assertEquals(UNKNOWN, metrics.get("goodCount"), () -> "分片失败时分布不可信：" + metrics);
        assertEquals(UNKNOWN, metrics.get("unconfirmedCount"));
        assertEquals(5L, asLong(metrics.get("T")), "T 仍按「至少这么多」给出");
        assertTrue(isDegraded(captured), () -> "分片失败必须降级：" + captured.gate);
        assertTrue(checks(captured).stream().anyMatch(item -> item.contains("metric-contract:MISSING")),
                () -> "gate 必须有 MISSING 标记：" + captured.gate);
    }

    @Test
    void inconsistentDistributionFailsConsistencyInvariant() {
        // 分桶 2+2+1=5 但 C=3：分布与分母不是同一份数据，必须记 CONSISTENCY_FAILED 并降级
        Captured captured = run(new ScriptedScope(), distribution(5, 3, 1, 2, 2, 0),
                legacy(Map.of("goodCount", 2, "midCount", 2, "badCount", 1, "totalComments", 5)),
                "本周反馈见统计结果");

        Map<String, Object> metrics = trustedMetrics(captured);
        assertTrue(isDegraded(captured), () -> "对账不通过必须降级：" + captured.gate);
        assertTrue(checks(captured).stream().anyMatch(item -> item.startsWith("metric-contract:CONSISTENCY_FAILED")),
                () -> "gate 必须记 CONSISTENCY_FAILED：" + captured.gate);
        assertEquals(UNKNOWN, metrics.get("goodCount"), () -> "对账失败时分布整块置 unknown：" + metrics);
        assertEquals("INCONSISTENT", distributionStatus(metrics));
        assertTrue(String.valueOf(captured.answer.get("missingItems")).contains("CONSISTENCY_FAILED"),
                () -> "missingItems 必须点名不一致：" + captured.answer);
    }

    // ---------------------------------------------------------------- 缺项不填 0

    @Test
    void missingContractCountsBecomeUnknownAndGateFlagsMissing() {
        Captured captured = run(new ScriptedScope(), contractUnavailable(),
                legacy(Map.of("goodCount", 0, "midCount", 0, "badCount", 0, "totalComments", 0)),
                "本周反馈情况见统计结果");

        Map<String, Object> metrics = trustedMetrics(captured);
        assertEquals(UNKNOWN, metrics.get("goodCount"), () -> "契约缺 C/N 必须写 unknown，不能写 0：" + metrics);
        assertEquals(UNKNOWN, metrics.get("midCount"));
        assertEquals(UNKNOWN, metrics.get("badCount"));
        assertEquals(UNKNOWN, metrics.get("T"));
        assertNotEquals(0L, metrics.get("goodCount"), "unknown 不是数字 0");
        assertTrue(isDegraded(captured), () -> "契约缺项必须降级：" + captured.gate);
        assertTrue(checks(captured).stream().anyMatch(item -> item.contains("metric-contract:MISSING")),
                () -> "gate 必须有 MISSING 标记：" + captured.gate);
        assertTrue(String.valueOf(captured.answer.get("missingItems")).contains(AnswerGate.CONTRACT_MISSING),
                () -> "missingItems 必须点名契约缺项：" + captured.answer);
    }

    // ---------------------------------------------------------------- 覆盖留痕

    @Test
    void legacyGoodCountNineIsOverriddenByContractAndRecorded() {
        Captured captured = run(new ScriptedScope(), contract(3, 2, 1, 0),
                legacy(Map.of("goodCount", 9, "midCount", 9, "badCount", 9, "totalComments", 9)),
                "本周共 3 条反馈，其中 1 条负向");

        assertEquals(1L, asLong(trustedMetrics(captured).get("goodCount")), "最终值必须是契约推导的 1，不是 9");
        List<Map<String, Object>> overrides = overrides(captured);
        Map<String, Object> entry = overrides.stream()
                .filter(item -> "goodCount".equals(item.get("field")))
                .findFirst().orElse(null);
        assertNotNull(entry, () -> "覆盖清单必须含 goodCount：" + overrides);
        assertEquals(9, ((Number) entry.get("legacyValue")).intValue(), "原值要留痕");
        assertEquals(1, ((Number) entry.get("contractValue")).intValue(), "新值要留痕");
        assertEquals("POSITIVE", entry.get("metricId"), "追溯要能看出改的是哪条口径（不再写 C-N）");
        assertTrue(overrides.stream().anyMatch(item -> "totalComments".equals(item.get("field"))),
                () -> "9 → 3 的 totalComments 也要留痕：" + overrides);
    }

    @Test
    void legacyOnlyNumbersAreMaskedInsteadOfPassingAsTrusted() {
        // badRate 没有契约来源：不能继续以可信值出现；psi 已有契约 PSI（走覆盖留痕，不再屏蔽）
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("totalComments", 3);
        legacy.put("badCount", 1);
        legacy.put("psi", 5.5d);
        legacy.put("badRate", 33.3d);
        Captured captured = run(new ScriptedScope(), contract(3, 2, 1, 0), legacy,
                "本周共 3 条反馈，其中 1 条负向");

        Map<String, Object> metrics = trustedMetrics(captured);
        assertEquals(UNKNOWN, metrics.get("badRate"), () -> "契约没有 badRate，不能留旧引擎值：" + metrics);
        assertEquals(0.0d, ((Number) metrics.get("psi")).doubleValue(), 0.0001,
                () -> "psi 现在走契约 PSI：P=1/N=1 → 0.00（真实 0，不是 N/A）：" + metrics);
        assertTrue(overrides(captured).stream().anyMatch(item -> "badRate".equals(item.get("field"))
                        && "MASKED_NO_CONTRACT_FIELD".equals(item.get("action"))),
                () -> "屏蔽也要留痕：" + overrides(captured));
        assertTrue(overrides(captured).stream().anyMatch(item -> "psi".equals(item.get("field"))
                        && "REPLACED".equals(item.get("action")) && "PSI".equals(item.get("metricId"))),
                () -> "psi 的 5.5 → 0.00 必须留痕到 PSI 口径：" + overrides(captured));
    }

    // ---------------------------------------------------------------- 情感指数 PSI

    @Test
    void psiComesFromSentimentBucketsNotLegacyEngine() {
        // L6：T=10 / C=6 / N=2，sentiment 分桶 正向 4 / 中性 0 / 负向 2（4+0+2 == C=6），未确认 4
        // PSI=(4-2)/(4+2)×100=33.33，旧引擎的 5.5 必须被覆盖
        Captured captured = run(new ScriptedScope(), distribution(10, 6, 2, 4, 0, 1),
                legacy(Map.of("totalComments", 10, "badCount", 2, "psi", 5.5d)),
                "本周共 10 条反馈，其中 2 条负向");

        Map<String, Object> metrics = trustedMetrics(captured);
        assertEquals(33.33d, ((Number) metrics.get("psi")).doubleValue(), 0.0001,
                () -> "问答里的 psi 必须等于看板 PSI=(4-2)/(4+2)×100：" + metrics);
        assertEquals(33.33d, ((Number) metrics.get("PSI")).doubleValue(), 0.0001,
                () -> "机器键 PSI 与兼容键 psi 必须同源同值：" + metrics);
        assertTrue(overrides(captured).stream().anyMatch(item -> "psi".equals(item.get("field"))
                        && "REPLACED".equals(item.get("action"))),
                () -> "旧引擎 5.5 → 33.33 必须留痕：" + overrides(captured));
    }

    @Test
    void psiIsNullWhenNoPositiveOrNegativeButNotUnknown() {
        // 全中性：P+N=0 → PSI 不可判定，给 null（N/A），不能写成 0 也不能当成缺数
        Captured captured = run(new ScriptedScope(), distribution(6, 6, 0, 0, 6, 0),
                legacy(Map.of("totalComments", 6, "psi", 0.0d)),
                "本周 6 条反馈全部为中性");
        Map<String, Object> metrics = trustedMetrics(captured);

        assertNull(metrics.get("psi"), () -> "P+N=0 时 psi 只能是 null：" + metrics);
        assertNotEquals(UNKNOWN, metrics.get("psi"), "这是口径完整的 N/A，不是数据缺失");
        assertFalse(checks(captured).stream().anyMatch(item -> item.contains("PSI=")),
                () -> "N/A 不该记成缺项：" + captured.gate);
    }

    @Test
    void psiIsUnknownWhenSentimentAggregationMissing() {
        Captured captured = run(new ScriptedScope(), sentimentMissing(10, 6, 2),
                legacy(Map.of("totalComments", 10, "badCount", 2, "psi", 33.33d)),
                "本周共 10 条反馈，其中 2 条负向");
        Map<String, Object> metrics = trustedMetrics(captured);

        assertEquals(UNKNOWN, metrics.get("psi"), () -> "聚合缺失时 psi 不能给数：" + metrics);
        assertTrue(String.valueOf(captured.gate).contains("PSI=UNKNOWN"),
                () -> "缺 PSI 必须记 MISSING：" + captured.gate);
    }


    // ---------------------------------------------------------------- 无上下文

    @Test
    void unscopedAnswerNeverExposesLegacyNumbersAsTrusted() {
        ScriptedScope scope = new ScriptedScope();
        scope.recognize = false;
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("goodCount", 9);
        legacy.put("midCount", 7);
        legacy.put("badCount", 3);
        legacy.put("totalComments", 19);
        Captured captured = run(scope, contract(1, 1, 0, 0), legacy, "整体反馈比较平稳");

        assertTrue(isDegraded(captured), "没有 QueryContext 必须降级");
        assertEquals("LEGACY_ENGINE", captured.trusted.get("source"));
        Map<String, Object> metrics = trustedMetrics(captured);
        assertEquals(UNKNOWN, metrics.get("goodCount"), () -> "无 context 不许把旧引擎数字当可信值：" + metrics);
        assertEquals(UNKNOWN, metrics.get("totalComments"));
        assertEquals(UNKNOWN, metrics.get("badCount"));
        assertTrue(String.valueOf(captured.trusted.get("missingData")).contains("无可信范围"));
    }

    // ---------------------------------------------------------------- 装配

    /** 真内核 + 真 AnswerGate + 真 L6FactsAssembler，只有商品端口与 MetricService 是假的（不连 ES）。 */
    // ---------------------------------------------------------------- 旧正文不许残留

    /**
     * 真机事故：L6 同范围 8 条，旧引擎按别的窗口算出 0 条，回答正文却写「共 0 条评论」。
     * 数字对了、解释还是错的，用户读到的仍然是 0。
     */
    @Test
    void staleLegacyNarrativeIsReplacedByL6Facts() {
        Captured captured = run(new ScriptedScope(), contract(8, 8, 2, 0),
                legacy(Map.of("totalComments", 0, "badCount", 0, "goodCount", 0)),
                "2026-11-24 当日共 0 条评论，差评 0 条");

        Map<String, Object> answer = captured.answer();
        assertEquals(true, answer.get("legacyDropped"), () -> "旧正文必须整段丢弃：" + answer);
        assertTrue(String.valueOf(answer.get("answerText")).contains("8"), "重建后的正文要用 L6 的 8 条");
        assertFalse(String.valueOf(answer.get("answerText")).contains("0 条评论"), "旧正文的 0 条不许残留");
        assertEquals(0, ((List<?>) answer.get("quotes")).size());
        assertEquals(0, ((List<?>) answer.get("points")).size());
        assertTrue(captured.trusted().get("missingData").toString().contains("口径不一致"),
                () -> "缺项里要说明为什么换了正文：" + captured.trusted().get("missingData"));
    }

    private Captured run(ScriptedScope scope, FakeContractMetrics metricService, Map<String, Object> legacyMetrics,
                         String narrative) {
        AiV2Harness harness = new AiV2Harness();
        RouteScopeGate gate = new RouteScopeGate(scope, () -> TODAY, 92);
        L6FactsAssembler facts = new L6FactsAssembler(metricService, null, new ConditionalTriggerGate());
        L6Engine engine = new L6Engine();
        engine.text = narrative;
        engine.conclusion = narrative;
        engine.metrics = new LinkedHashMap<>(legacyMetrics);
        AiExecutionKernel kernel = new AiExecutionKernel(harness.store, harness.journal, harness.sink,
                engine, facts, gate, new AnswerGate(), new InMemoryAiRouteDraftStore(), harness.pinner,
                harness.registry, Instant::now, Duration.ofMinutes(15), 1);

        harness.sink.payload = null;

        String requestId = "req-" + UUID.randomUUID().toString().substring(0, 8);
        AiRequestRecord record = harness.store.insert(record(requestId, "7002 本周的差评有多少"));
        harness.store.markRunning(record.getId(), Instant.now());
        kernel.execute(record.getId());

        Map<String, Object> payload = harness.sink.payload;
        assertNotNull(payload, () -> "内核必须把答案交给 sink；events="
                + AiV2Harness.events(harness.journal, requestId) + " finished=" + harness.sink.finished);
        return new Captured(payload, map(payload.get("answer")), map(payload.get("trusted")),
                map(payload.get("gate")));
    }

    private AiRequestRecord record(String requestId, String questionText) {
        AiRequestRecord record = new AiRequestRecord();
        record.setId(UUID.randomUUID().toString());
        record.setOwnerHash(AiV2Harness.OWNER);
        record.setSessionId("session-" + requestId);
        record.setRequestId(requestId);
        record.setQuestion(questionText);
        record.setLocale("zh-CN");
        record.setDigest("digest-" + requestId);
        record.setBusinessDate(TODAY.toString());
        record.setSnapshotVersion("cfg-1");
        // 任务用 OVERVIEW：本测试只验指标口径，不引入证据/任务覆盖的额外失败项
        record.setRouteHintJson(RouteHints.encode(
                new AiV2Models.RouteIntent(questionText, "OVERVIEW", null, null, DATASET, null, null, false)));
        record.setStatus(AiRequestStatus.PENDING.name());
        record.setCreatedAt(Instant.now());
        return record;
    }

    /** 情感分桶齐全：正向/中性/负向直接给，未确认 = T - C。 */
    private static FakeContractMetrics distribution(long total, long confirmed, long negative,
                                                    long positive, long neutral, long completeTagNegative) {
        return new FakeContractMetrics(total, confirmed, negative, completeTagNegative, positive, neutral,
                false, false, QueryDataStatus.OK);
    }

    /** 老夹具：只给 T/C/N，正向/中性按「分桶恰好等于已确认三分类」构造。 */
    private static FakeContractMetrics contract(long total, long confirmed, long negative, long completeTagNegative) {
        long positive = Math.max(confirmed - negative, 0L);
        long neutral = Math.max(confirmed - positive - negative, 0L);
        return distribution(total, confirmed, negative, positive, neutral, completeTagNegative);
    }

    private static FakeContractMetrics contractUnavailable() {
        return new FakeContractMetrics(0, 0, 0, 0, 0, 0, true, false, QueryDataStatus.DATA_MISSING);
    }

    /** 聚合缺失：T/C/N 有值，sentiment 分桶没有（老索引/响应被裁剪）。 */
    private static FakeContractMetrics sentimentMissing(long total, long confirmed, long negative) {
        return new FakeContractMetrics(total, confirmed, negative, 0, 0, 0, false, true, QueryDataStatus.OK);
    }

    /** 分片失败：T/C/N 只能说「至少这么多」，分布不可与它们对账。 */
    private static FakeContractMetrics degraded(long total, long confirmed, long negative,
                                                long positive, long neutral) {
        return new FakeContractMetrics(total, confirmed, negative, 0, positive, neutral, false, false,
                QueryDataStatus.DEGRADED);
    }

    private static Map<String, Object> legacy(Map<String, Object> values) {
        return new LinkedHashMap<>(values);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> raw ? (Map<String, Object>) raw : Map.of();
    }

    private Map<String, Object> trustedMetrics(Captured captured) {
        return map(captured.trusted.get("metrics"));
    }

    /** 回答体里的 sentimentDistribution 块（统一从 metrics 里取，问答和看板读的是同一份）。 */
    private Map<String, Object> distributionBlock(Map<String, Object> metrics) {
        return map(metrics.get("sentimentDistribution"));
    }

    private String distributionStatus(Map<String, Object> metrics) {
        return String.valueOf(distributionBlock(metrics).get("status"));
    }

    private List<Long> distributionOf(Map<String, Object> metrics) {
        Map<String, Object> block = distributionBlock(metrics);
        return List.of(asLong(block.get("positive")), asLong(block.get("neutral")),
                asLong(block.get("negative")), asLong(block.get("unconfirmed")),
                asLong(block.get("total")), asLong(block.get("confirmed")));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> overrides(Captured captured) {
        Object raw = captured.trusted.get("metricContractOverride");
        List<Map<String, Object>> items = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> entry) {
                    items.add((Map<String, Object>) entry);
                }
            }
        }
        return items;
    }

    private boolean isDegraded(Captured captured) {
        return Boolean.TRUE.equals(captured.answer.get("degraded"))
                || Boolean.TRUE.equals(captured.gate.get("degraded"));
    }

    private List<String> checks(Captured captured) {
        Object raw = captured.gate.get("checks");
        List<String> items = new ArrayList<>();
        if (raw instanceof List<?> list) {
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

    /** 商品端口：问题里认 7002；recognize=false 时等于「解不出商品」，内核走无 QueryContext 路径。 */
    private static final class ScriptedScope implements AiProductScopePort {

        boolean recognize = true;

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
            if (!recognize || question == null || !question.contains("7002")) {
                return Optional.empty();
            }
            return Optional.of(Resolution.found("SKU", "7002", List.of("7002"), null));
        }

        @Override
        public Optional<QueryContext> openContext(String requestId, String datasetKey, String sku,
                                                  LocalDate startDate, LocalDate endDate) {
            return openContext(requestId, datasetKey, ProductTarget.ofSku(sku), startDate, endDate);
        }

        @Override
        public Optional<QueryContext> openContext(String requestId, String datasetKey, ProductTarget target,
                                                  LocalDate startDate, LocalDate endDate) {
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

    /** 假引擎：answer 与 metrics 用同一份旧引擎数字，模拟「旧引擎自己算了一套指标」。 */
    private static final class L6Engine implements AiAnswerEngine {

        volatile String text = "";
        volatile String conclusion = "";
        volatile Map<String, Object> metrics = Map.of();

        @Override
        public AiV2Models.EngineAnswer answer(AiV2Models.EngineRequest request, AiRunContext context,
                                              AiExecutionState state) {
            if (state.tryStartTool("T001", "view-T001")) {
                state.recordTool("T001", true, null, "view-T001");
            }
            List<Object> numbers = new ArrayList<>(metrics.values());
            return new AiV2Models.EngineAnswer(
                    new AiV2Models.NarrativeDraft(text, conclusion, "fake-legacy", Set.of(), Set.of("OVERVIEW"),
                            null, List.of()),
                    "fake-legacy", "OVERVIEW", metrics, Set.of("OVERVIEW"), List.of("ev-1"), metrics,
                    List.of(), AnswerGate.allowedOf(numbers.toArray()), List.of(), List.of(), null, "rv-legacy",
                    null);
        }
    }

    /**
     * 假 MetricService：按请求的指标 id 造四态齐全的结果。
     *
     * <p>三个开关模拟三种真实故障：{@code unavailable}（索引缺失/数据缺失）、
     * {@code sentimentMissing}（响应里没有 sentiment 分桶）、{@code status=DEGRADED}（分片失败）。
     * 不连 ES、不连 Spring。
     */
    private static final class FakeContractMetrics extends MetricService {

        private final long total;
        private final long confirmed;
        private final long negative;
        private final long completeTagNegative;
        private final long positive;
        private final long neutral;
        private final boolean unavailable;
        private final boolean sentimentMissing;
        private final QueryDataStatus status;

        FakeContractMetrics(long total, long confirmed, long negative, long completeTagNegative,
                            long positive, long neutral, boolean unavailable, boolean sentimentMissing,
                            QueryDataStatus status) {
            super(null, null);
            this.total = total;
            this.confirmed = confirmed;
            this.negative = negative;
            this.completeTagNegative = completeTagNegative;
            this.positive = positive;
            this.neutral = neutral;
            this.unavailable = unavailable;
            this.sentimentMissing = sentimentMissing;
            this.status = status == null ? QueryDataStatus.OK : status;
        }

        @Override
        public MetricModels.MetricComputation compute(QueryContext context, MetricRequest request) {
            MetricService.MetricRequest effective = request == null ? MetricService.MetricRequest.core() : request;
            QueryDataStatus dataStatus = unavailable ? QueryDataStatus.DATA_MISSING : status;
            MetricModels.MetricSnapshot snapshot = new MetricModels.MetricSnapshot(total, confirmed, negative,
                    completeTagNegative, 0, 0, null, dataStatus, List.of(), "rv-l6-test");
            List<MetricModels.MetricValue> values = new ArrayList<>();
            for (MetricContract.MetricId id : effective.resolveIds()) {
                values.add(valueOf(id));
            }
            return new MetricModels.MetricComputation(context, snapshot, effective.resolveIds(), values,
                    List.of(new MetricModels.DayPoint(TODAY.minusDays(1), total, confirmed, negative)),
                    List.of(), List.of(), List.of(), dataStatus, List.of());
        }

        @Override
        public MetricModels.MetricComputation previous(QueryContext context, MetricRequest request) {
            return compute(context, request);
        }

        private MetricModels.MetricValue valueOf(MetricContract.MetricId id) {
            if (unavailable) {
                return MetricModels.MetricValue.unknown(id, "数据缺失：测试用例");
            }
            return switch (id) {
                case T -> count(id, total);
                case C -> count(id, confirmed);
                case N -> count(id, negative);
                case K -> count(id, completeTagNegative);
                case Q -> MetricModels.MetricValue.unknown(id, "测试未指定 tagIds");
                case POSITIVE -> sentimentCount(id, positive);
                case NEUTRAL -> sentimentCount(id, neutral);
                case NEGATIVE -> sentimentCount(id, negative);
                case UNCONFIRMED -> sentimentCount(id, total - confirmed);
                case PSI -> psi();
                default -> ratio(id);
            };
        }

        /** 与生产 MetricService 同一套边界：P+N=0 → ZERO+null，聚合缺失/分片失败 → UNKNOWN。 */
        private MetricModels.MetricValue psi() {
            MetricContract.MetricId id = MetricContract.MetricId.PSI;
            if (sentimentMissing || status != QueryDataStatus.OK) {
                return MetricModels.MetricValue.unknown(id, "情感分布聚合缺失（不是 0）");
            }
            if (positive + negative == 0L) {
                return new MetricModels.MetricValue(id, null, null, MetricStatus.ZERO, positive, negative,
                        "P+N=0（全中性/全未确认/无评论）：PSI 分母为零");
            }
            return new MetricModels.MetricValue(id,
                    com.xiaomi.eagle.common.Metrics.psi(positive, negative), null, MetricStatus.OK,
                    positive, negative, null);
        }

        /** 情感四项只在分布齐全且数据状态 OK 时给数，模拟真实服务「缺聚合/分片失败 → UNKNOWN」。 */
        private MetricModels.MetricValue sentimentCount(MetricContract.MetricId id, long value) {
            if (sentimentMissing || status != QueryDataStatus.OK) {
                return MetricModels.MetricValue.unknown(id, "情感分布聚合缺失（不是 0）");
            }
            return count(id, value);
        }

        private MetricModels.MetricValue count(MetricContract.MetricId id, long value) {
            MetricStatus metricStatus = value == 0L ? MetricStatus.ZERO : MetricStatus.OK;
            return new MetricModels.MetricValue(id, (double) value, value, metricStatus, null, null, null);
        }

        private MetricModels.MetricValue ratio(MetricContract.MetricId id) {
            MetricModels.MetricValue numerator = valueOf(id.numerator());
            MetricModels.MetricValue denominator = valueOf(id.denominator());
            if (!numerator.status().usable() || !denominator.status().usable()) {
                return MetricModels.MetricValue.unknown(id, "分子或分母未知（测试用例）");
            }
            long n = numerator.count() == null ? 0L : numerator.count();
            long d = denominator.count() == null ? 0L : denominator.count();
            if (d == 0L) {
                return new MetricModels.MetricValue(id, null, null, MetricStatus.N_A, n, d,
                        "分母为零，比率不可除");
            }
            Double value = MetricService.ratio(n, d);
            MetricStatus metricStatus = value != null && value == 0d ? MetricStatus.ZERO : MetricStatus.OK;
            return new MetricModels.MetricValue(id, value, null, metricStatus, n, d, null);
        }
    }
}
