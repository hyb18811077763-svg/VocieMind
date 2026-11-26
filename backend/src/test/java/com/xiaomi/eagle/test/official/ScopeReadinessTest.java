package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.metrics.MetricStatus;
import com.xiaomi.eagle.official.OfficialNlpProperties;
import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import com.xiaomi.eagle.official.readiness.OfficialReadinessCodes;
import com.xiaomi.eagle.official.readiness.OfficialReadinessScope;
import com.xiaomi.eagle.official.readiness.OfficialReadinessSearchPort;
import com.xiaomi.eagle.official.readiness.OfficialReadinessService;
import com.xiaomi.eagle.official.readiness.OfficialReadinessState;
import com.xiaomi.eagle.official.readiness.OfficialReadinessView;
import com.xiaomi.eagle.official.readiness.OfficialScopeCoveragePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 范围级就绪：同一个数据集里，<b>不同 SKU / 不同日期</b>的就绪结论必须互不干扰。
 *
 * <p>钉住真机缺陷（{@code OfficialReadinessScope} javadoc 里有完整现场）：
 * 报告指定 SKU 7002、业务日 2026-11-25，判定却回 READY，理由「整个官方数据集已投影 3 条」，
 * 而当天该 SKU 一条都没有（唯一命中落在 11-24）。全数据集可见 ≠ 本范围就绪。
 *
 * <p>三类结论各有一个可证伪的用例：
 * <ul>
 *   <li>READY + 真零：台账证明那几天都采过、范围内确实 0 条 → 可以发「0 条」的报告；</li>
 *   <li>NOT_READY：台账断档 → 原因必须点名 SKU 与具体日期；</li>
 *   <li>UNKNOWN：Mongo 不可达 → STORE_UNAVAILABLE，绝不 500，也绝不降级成 0。</li>
 * </ul>
 */
class ScopeReadinessTest {

    private static final String DS = "ds:美妆:official";
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalDate DAY_24 = LocalDate.of(2026, 11, 24);
    private static final LocalDate DAY_25 = LocalDate.of(2026, 11, 25);

    private InMemoryOfficialProjectionStore store;
    private FakeSearch search;
    private FakeCoverage coverage;
    private OfficialReadinessService service;

    @BeforeEach
    void setUp() {
        store = new InMemoryOfficialProjectionStore();
        search = new FakeSearch();
        coverage = new FakeCoverage();
        OfficialNlpProperties nlp = new OfficialNlpProperties();
        nlp.setDatasetKey(DS);
        // 不带 official_ingest_batch 端口：范围判定不该被批次表（只有数据集粒度）阻塞
        service = new OfficialReadinessService(store, (datasetKey, limit) -> List.of(), search,
                new RecordingReconcileAuditStore(), coverage, nlp);
    }

    // ------------------------------------------------------------------ 两个 SKU × 两个日期

    @Test
    @DisplayName("两个 SKU × 两个日期：只有范围内齐备的那份 READY，其余 NOT_READY 且原因点名 SKU 与日期")
    void onlyTheReadyRangeMayPublish() {
        // 7001 两天都有 2 条；7002 只有 11-24 有 2 条，11-25 确实没有（真零）
        publish("7001", DAY_24, 2);
        publish("7001", DAY_25, 2);
        publish("7002", DAY_24, 2);

        // 台账：7001 两天都完整；7002 的 11-24 采集中断（GAP），11-25 完整（采完确实 0 条）
        coverage.complete("7001", DAY_24, DAY_25);
        coverage.complete("7002", DAY_25);
        coverage.gap("7002", DAY_24);

        OfficialReadinessView d7001 = service.check(scope("7001", DAY_25));
        OfficialReadinessView d7002Zero = service.check(scope("7002", DAY_25));
        OfficialReadinessView d7002Gap = service.check(scope("7002", DAY_24));
        OfficialReadinessView d7001Prev = service.check(scope("7001", DAY_24));

        assertEquals(OfficialReadinessState.READY, d7001.state(), "7001 / 11-25 数据齐备: " + d7001.reasons());
        assertEquals(OfficialReadinessState.READY, d7001Prev.state(), "7001 / 11-24 数据齐备: " + d7001Prev.reasons());
        assertEquals(OfficialReadinessState.READY, d7002Zero.state(), "7002 / 11-25 是真零: " + d7002Zero.reasons());
        assertTrue(d7002Zero.zero(), "范围内 0 条 + 台账完整 = 真零，必须打 zero 标记");
        assertFalse(d7001.zero(), "有数据就不是零");

        assertEquals(OfficialReadinessState.NOT_READY, d7002Gap.state(),
                "7002 / 11-24 采集断档，不能因为「别的范围有数据」而放行");
        assertEquals(OfficialReadinessCodes.COLLECT_GAP, d7002Gap.firstCode(), d7002Gap.reasons().toString());
        String gapMessage = d7002Gap.reasons().get(0).message();
        assertTrue(gapMessage.contains("7002"), "原因必须点名 SKU: " + gapMessage);
        assertTrue(gapMessage.contains("2026-11-24"), "原因必须点名日期: " + gapMessage);

        // 发布门禁：READY 才发；NOT_READY 只能 WAITING_DATA，且 errorMessage 带 SKU/日期
        assertTrue(publishable(d7001), "范围内齐备的日报可以发布");
        assertTrue(publishable(d7002Zero), "真零也是可以发布的（按 ZERO 语义出，不是缺数据）");
        assertFalse(publishable(d7002Gap), "断档的那份必须停在 WAITING_DATA");
        assertTrue(d7002Gap.reasons().get(0).message().contains("2026-11-24"));
    }

    @Test
    @DisplayName("真零：READY + zero，指标按 ZERO/N-A 语义表达（0 条、差评率 N/A 而不是 0%）")
    void trueZeroIsReadyButCarriesZeroSemantics() {
        coverage.complete("7002", DAY_25);

        OfficialReadinessView view = service.check(scope("7002", DAY_25));

        assertEquals(OfficialReadinessState.READY, view.state(), view.reasons().toString());
        assertTrue(view.zero(), "范围内确认为零");
        assertEquals(0L, view.projectedCount());
        assertEquals(0L, view.esVisibleCount());
        // 结论自带范围：任务保存凭据（dataset+sku+from/to+revision）就是从这里取的
        assertEquals("7002", view.scope().sku());
        assertEquals(DAY_25, view.scope().from());
        assertEquals(DAY_25, view.scope().to());
        assertTrue(MetricStatus.ZERO.usable(), "真零是可用的口径结论（ZERO），不是缺数据");
        assertFalse(MetricStatus.N_A.usable(), "分母 0 的比率是 N/A：不可用，不能当 0% 展示");
    }

    @Test
    @DisplayName("缺预期台账：只能 NOT_READY(LEDGER_MISSING)，不能把 0 条说成真零")
    void missingLedgerIsNotZero() {
        // 台账里根本没有 7003 这个商品：不知道上游该交付什么
        OfficialReadinessView view = service.check(scope("7003", DAY_25));

        assertEquals(OfficialReadinessState.NOT_READY, view.state());
        assertEquals(OfficialReadinessCodes.LEDGER_MISSING, view.firstCode(), view.reasons().toString());
        assertFalse(view.zero(), "没有台账证据就不许说真零");
    }

    @Test
    @DisplayName("基建不可达：UNKNOWN + STORE_UNAVAILABLE，不抛异常、不返回 0")
    void storeUnavailableIsUnknownNotZero() {
        coverage.complete("7002", DAY_25);
        store.setFailReads(true);

        OfficialReadinessView view = service.check(scope("7002", DAY_25));

        assertEquals(OfficialReadinessState.UNKNOWN, view.state());
        assertEquals("STORE_UNAVAILABLE", view.firstCode(), view.reasons().toString());
        assertEquals(-1L, view.projectedCount(), "读不到就用 -1，0 会被误读成「确认没有」");
        assertNull(view.esVisibleCount(), "ES 也要跟着标未知，不能拿 0 顶");
        assertFalse(view.zero());
    }

    @Test
    @DisplayName("台账不可达：降级 UNKNOWN，绝不当作「没有缺口」")
    void coverageUnavailableDegradesToUnknown() {
        coverage.failWith(new IllegalStateException("模拟 collect_coverage 查询失败"));

        OfficialReadinessView view = service.check(scope("7002", DAY_25));

        assertEquals(OfficialReadinessState.UNKNOWN, view.state());
        assertEquals("STORE_UNAVAILABLE", view.firstCode(), view.reasons().toString());
    }

    @Test
    @DisplayName("revision 绑定范围：换 SKU / 换日期必然换凭据，不能借别的范围的结论发布")
    void revisionIsBoundToScope() {
        publish("7001", DAY_25, 2);
        publish("7002", DAY_25, 2);
        coverage.complete("7001", DAY_25);
        coverage.complete("7002", DAY_25);

        String skuA = service.check(scope("7001", DAY_25)).revision();
        String skuB = service.check(scope("7002", DAY_25)).revision();
        String dayA = service.check(scope("7001", DAY_24)).revision();

        assertNotEquals(skuA, skuB, "同一天不同 SKU 的凭据必须不同");
        assertNotEquals(skuA, dayA, "同一 SKU 不同日期的凭据必须不同");
        assertTrue(skuA.matches("[0-9a-f]{16}"), skuA);
    }

    // ------------------------------------------------------------------ 工具

    private static OfficialReadinessScope scope(String sku, LocalDate day) {
        return new OfficialReadinessScope(DS, sku, null, day, day, ZONE.getId(), null);
    }

    /** 发布门禁的最小模型：READY 才发，其余停在 WAITING_DATA（与 ReportJobService 的结论一致）。 */
    private static boolean publishable(OfficialReadinessView view) {
        return view.ready();
    }

    /** 造 n 条「已投影且搜索可见」的文档。 */
    private void publish(String sku, LocalDate day, int count) {
        for (int i = 0; i < count; i++) {
            long epochMs = day.atTime(LocalTime.of(9, 0)).atZone(ZONE).toInstant().toEpochMilli() + i * 60_000L;
            store.put(ProjectionFixtures.doc("off:" + sku + ":" + day + ":" + i)
                    .sku(sku)
                    .publishEpochMs(epochMs)
                    .state(OfficialProjectionStates.PROJECTED)
                    .build());
            search.docs.add(new Doc(sku, epochMs));
        }
    }

    private record Doc(String sku, long epochMs) {
    }

    /** 按 dataset + sku + 窗口过滤的可见性替身：模拟 ES 的范围查询，而不是只回一个总数。 */
    private static final class FakeSearch implements OfficialReadinessSearchPort {

        private final List<Doc> docs = new ArrayList<>();

        @Override
        public long visibleCount(String datasetKey) {
            return docs.size();
        }

        @Override
        public long visibleCount(String datasetKey, String sku, Long fromEpochMs, Long toEpochMs) {
            long count = 0;
            for (Doc doc : docs) {
                if (sku != null && !sku.isBlank() && !sku.equals(doc.sku())) {
                    continue;
                }
                if (fromEpochMs != null && doc.epochMs() < fromEpochMs) {
                    continue;
                }
                if (toEpochMs != null && doc.epochMs() >= toEpochMs) {
                    continue;
                }
                count++;
            }
            return count;
        }
    }

    /**
     * 台账替身：按 {@code sku -> 已完整覆盖的日期} 与 {@code sku -> 断档日期} 配置。
     *
     * <p>只做接口语义的镜像（present / uncoveredDays），规则本身在生产实现
     * {@code JpaOfficialScopeCoveragePort} 里，测试断言的是「就绪服务如何解读台账」。
     */
    private static final class FakeCoverage implements OfficialScopeCoveragePort {

        private final Map<String, List<LocalDate>> covered = new LinkedHashMap<>();
        private final Map<String, List<LocalDate>> gaps = new LinkedHashMap<>();
        private RuntimeException failure;

        void complete(String sku, LocalDate... days) {
            covered.computeIfAbsent(sku, key -> new ArrayList<>()).addAll(List.of(days));
        }

        void gap(String sku, LocalDate... days) {
            gaps.computeIfAbsent(sku, key -> new ArrayList<>()).addAll(List.of(days));
        }

        void failWith(RuntimeException error) {
            this.failure = error;
        }

        @Override
        public Ledger ledger(OfficialReadinessScope scope) {
            if (failure != null) {
                throw failure;
            }
            String sku = scope.sku();
            if (sku == null) {
                return Ledger.missing();
            }
            List<LocalDate> uncovered = new ArrayList<>();
            for (LocalDate day = scope.from(); !day.isAfter(scope.to()); day = day.plusDays(1)) {
                List<LocalDate> gapDays = gaps.getOrDefault(sku, List.of());
                List<LocalDate> coveredDays = covered.getOrDefault(sku, List.of());
                if (gapDays.contains(day) || !coveredDays.contains(day)) {
                    uncovered.add(day);
                }
            }
            boolean tracked = covered.containsKey(sku) || gaps.containsKey(sku);
            if (!tracked) {
                return Ledger.missing();
            }
            return Ledger.present(sku + ":" + covered.getOrDefault(sku, List.of()), uncovered, List.of());
        }
    }
}
