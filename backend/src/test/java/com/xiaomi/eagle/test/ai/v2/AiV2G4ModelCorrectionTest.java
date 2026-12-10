package com.xiaomi.eagle.test.ai.v2;

import com.xiaomi.eagle.ai.v2.AiExecutionKernel;
import com.xiaomi.eagle.ai.v2.AiNarrativeCorrector;
import com.xiaomi.eagle.ai.v2.AiProductScopePort;
import com.xiaomi.eagle.ai.v2.AiRequestService;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.ai.v2.AnswerGate;
import com.xiaomi.eagle.ai.v2.RouteScopeGate;
import com.xiaomi.eagle.metrics.MetricContract;
import com.xiaomi.eagle.query.QueryBudget;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryProperties;
import com.xiaomi.eagle.query.QueryScope;
import com.xiaomi.eagle.query.QueryTimeRange;
import com.xiaomi.eagle.query.SearchView;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 IV 验证：G4 失败且有预算时复用可信数据触发有限模型纠正；纠正后通过验收则不再降级，
 * 纠正失败或无预算时回落确定性纠正并标注降级。
 */
class AiV2G4ModelCorrectionTest {

    private final List<AiV2Harness> harnesses = new ArrayList<>();

    @AfterEach
    void tearDown() {
        harnesses.forEach(AiV2Harness::shutdown);
    }

    @Test
    void modelCorrectorFixesUnverifiedNumberWithoutRequeryingTools() {
        AiV2Harness base = new AiV2Harness();
        harnesses.add(base);
        base.engine.text = "87% 的用户对物流不满意，主要集中在配送时效";
        base.engine.conclusion = "结论：物流差评偏高";
        base.facts.metricContractVersion = MetricContract.VERSION;

        AiProductScopePort pinnedScope = new AiProductScopePort() {
            @Override
            public String authorize(String datasetKey) {
                return "demo";
            }

            @Override
            public Resolution resolveSku(String sku) {
                return Resolution.found(List.of("SKU-1"), null);
            }

            @Override
            public Optional<QueryContext> openContext(String requestId, String datasetKey, String sku,
                                                      LocalDate startDate, LocalDate endDate) {
                QueryScope scope = new QueryScope(datasetKey, List.of(sku), List.of(),
                        new QueryTimeRange(startDate.atStartOfDay(), endDate.plusDays(1).atStartOfDay()));
                return Optional.of(new QueryContext(requestId, scope, MetricContract.VERSION, "policy-1",
                        QueryBudget.of(new QueryProperties()),
                        new SearchView("idx", "alias", true, List.of(), List.of("alias"), List.of()),
                        LocalDateTime.now()));
            }
        };
        RouteScopeGate pinnedGate = new RouteScopeGate(pinnedScope, () -> AiV2Harness.BUSINESS_DATE, 92);

        AtomicInteger correctorCalls = new AtomicInteger();
        AiNarrativeCorrector corrector = (route, facts, prev, report, ctx, state) -> {
            correctorCalls.incrementAndGet();
            assertEquals(1, base.engine.calls.get(), "纠正只能复用可信事实，不能重调工具/引擎");
            return Optional.of(new AiV2Models.NarrativeDraft(
                    "本周期共 100 条负向反馈，问题主要集中在物流配送时效。",
                    "结论：共 100 条负向反馈，集中在物流时效。",
                    "v2-corrected",
                    Set.of("100"),
                    Set.of("OVERVIEW"),
                    null,
                    List.of()));
        };

        AiRequestService service = new AiRequestService(base.store, base.journal, base.sessionGate, pinnedGate,
                base.drafts, base.pinner, base.sink, base.registry);
        AiExecutionKernel kernel = new AiExecutionKernel(base.store, base.journal, base.sink, base.engine, base.facts,
                pinnedGate, new AnswerGate(), base.drafts, base.pinner, base.registry, Instant::now,
                Duration.ofMinutes(15), 1, null, corrector, 3);
        var executor = new com.xiaomi.eagle.ai.v2.AiRequestExecutor(
                base.store, kernel, base.journal, base.sessionGate, base.workers,
                new com.xiaomi.eagle.ai.v2.AiWorkerIdentity(), 60, 10);
        service.setDispatcher(executor::run);

        service.submit(AiV2Harness.OWNER, new AiV2Models.SubmitCommand(
                "s-cor-1", "req-cor-001", "最近的负向反馈的原因是什么", "zh-CN",
                AiV2Harness.BUSINESS_DATE, "SKU-1", null, "", null, null));

        AiV2Models.RequestView view = service.view(service.require(AiV2Harness.OWNER, "req-cor-001"));
        assertEquals(1, correctorCalls.get(), "G4 不通过应调用 1 次有限模型纠正");
        assertEquals("SUCCEEDED", view.state());
        assertEquals(Boolean.FALSE, view.answer().get("degraded"), "模型纠正后通过五层验收不应降级");
        assertTrue(base.sink.completedText.contains("100 条负向反馈"));
        assertFalse(AiV2Harness.events(base.journal, service.require(AiV2Harness.OWNER, "req-cor-001").getId())
                .contains("gate_failed"));
    }

    @Test
    void fallsBackToDeterministicCorrectionWhenModelCorrectionFails() {
        AiV2Harness base = new AiV2Harness();
        harnesses.add(base);
        base.engine.text = "87% 的用户对物流不满意";
        base.engine.conclusion = "结论：差评偏高";

        AiNarrativeCorrector failingCorrector = (route, facts, prev, report, ctx, state) -> Optional.empty();

        AiRequestService service = new AiRequestService(base.store, base.journal, base.sessionGate, base.routeGate,
                base.drafts, base.pinner, base.sink, base.registry);
        AiExecutionKernel kernel = new AiExecutionKernel(base.store, base.journal, base.sink, base.engine, base.facts,
                base.routeGate, new AnswerGate(), base.drafts, base.pinner, base.registry, Instant::now,
                Duration.ofMinutes(15), 1, null, failingCorrector, 3);
        var executor = new com.xiaomi.eagle.ai.v2.AiRequestExecutor(
                base.store, kernel, base.journal, base.sessionGate, base.workers,
                new com.xiaomi.eagle.ai.v2.AiWorkerIdentity(), 60, 10);
        service.setDispatcher(executor::run);

        service.submit(AiV2Harness.OWNER, new AiV2Models.SubmitCommand(
                "s-cor-2", "req-cor-002", "整体最近的负向反馈怎么样", "zh-CN",
                AiV2Harness.BUSINESS_DATE, null, null, "", null, null));

        AiV2Models.RequestView view = service.view(service.require(AiV2Harness.OWNER, "req-cor-002"));
        assertEquals(Boolean.TRUE, view.answer().get("degraded"));
        assertTrue(base.sink.completedText.contains("按统计结果更正"));
        assertTrue(AiV2Harness.events(base.journal, service.require(AiV2Harness.OWNER, "req-cor-002").getId())
                .contains("gate_failed"));
    }
}
