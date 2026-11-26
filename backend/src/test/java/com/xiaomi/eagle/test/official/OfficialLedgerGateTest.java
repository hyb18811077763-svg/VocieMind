package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.collect.caifeng.CollectCoverageRepository;
import com.xiaomi.eagle.metrics.MetricStatus;
import com.xiaomi.eagle.official.OfficialNlpProperties;
import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import com.xiaomi.eagle.official.readiness.JpaOfficialScopeCoveragePort;
import com.xiaomi.eagle.official.readiness.OfficialGovernanceRevisionPort;
import com.xiaomi.eagle.official.readiness.OfficialReadinessCodes;
import com.xiaomi.eagle.official.readiness.OfficialReadinessScope;
import com.xiaomi.eagle.official.readiness.OfficialReadinessSearchPort;
import com.xiaomi.eagle.official.readiness.OfficialReadinessService;
import com.xiaomi.eagle.official.readiness.OfficialReadinessState;
import com.xiaomi.eagle.official.readiness.OfficialReadinessView;
import com.xiaomi.eagle.official.readiness.OfficialScopeCoveragePort;
import com.xiaomi.eagle.query.ProductCatalogPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 采集台账闸门：<b>台账缺失/未跟踪绝不能放行报告</b>。
 *
 * <p>真机缺陷：SKU 7002（商品 ID 7）在 {@code collect_coverage} 里 0 行，请求
 * 官方数据集 + SKU 7002 + 2026-11-01 日报就绪，接口却回 READY / zeroComments=true，
 * 理由是「台账已覆盖」。根因是把「没有台账（不知道上游该交什么）」当成了
 * 「确实没数据」。本类把四种情况分别钉住：
 * <ul>
 *   <li>NOT_TRACKED / 跟踪了但本窗口无记录 → NOT_READY + LEDGER_MISSING；</li>
 *   <li>有台账但某天某平台未完成 → NOT_READY + COLLECT_GAP，点名平台与日期；</li>
 *   <li>台账读取失败 → UNKNOWN + STORE_UNAVAILABLE（不 500）；</li>
 *   <li>台账完整（含真零）→ READY，且只有这时 0 条才是 zero。</li>
 * </ul>
 * 投影/搜索可见只作为辅助证据：即使 ES 可见数等于投影数，台账不完整一律 NOT_READY。
 */
class OfficialLedgerGateTest {

    private static final String DS = "ds:美妆:official";
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalDate DAY = LocalDate.of(2026, 11, 1);
    private static final LocalDate DAY_23 = LocalDate.of(2026, 11, 23);
    private static final LocalDate DAY_24 = LocalDate.of(2026, 11, 24);

    private InMemoryOfficialProjectionStore store;
    private FakeSearch search;
    private FakeCoverage coverage;
    private FakeGovernance governance;
    private OfficialReadinessService service;

    @BeforeEach
    void setUp() {
        store = new InMemoryOfficialProjectionStore();
        search = new FakeSearch();
        coverage = new FakeCoverage();
        governance = new FakeGovernance();
        service = serviceWith(coverage);
    }

    private OfficialReadinessService serviceWith(OfficialScopeCoveragePort port) {
        OfficialNlpProperties nlp = new OfficialNlpProperties();
        nlp.setDatasetKey(DS);
        return new OfficialReadinessService(store, (datasetKey, limit) -> List.of(), search,
                new RecordingReconcileAuditStore(), port, governance, nlp);
    }

    // ------------------------------------------------------- 1) 台账 0 条 = 未跟踪

    @Test
    @DisplayName("SKU 7002 / 2026-11-01 台账 0 条（NOT_TRACKED）：NOT_READY + LEDGER_MISSING，点名数据集/SKU/日期")
    void untrackedSkuIsNotReadyEvenWhenSearchLooksZero() {
        // ES 与投影都说 0：旧逻辑正是靠这一条判 READY/真零
        coverage.returns(OfficialScopeCoveragePort.Ledger.notTracked("sku=7002|not-in-catalog"));

        OfficialReadinessView view = service.check(scope("7002", DAY));

        assertEquals(OfficialReadinessState.NOT_READY, view.state(), view.reasons().toString());
        assertEquals(OfficialReadinessCodes.LEDGER_MISSING, view.firstCode());
        assertFalse(view.ready());
        assertFalse(view.zero(), "没有台账证据就不许说真零");
        String message = view.reasons().get(0).message();
        assertTrue(message.contains(DS), "must name dataset: " + message);
        assertTrue(message.contains("7002"), "must name SKU: " + message);
        assertTrue(message.contains("2026-11-01"), "must name date: " + message);
        assertTrue(message.contains("NOT_TRACKED"), message);
        assertNotNull(view.ledgerRevision(), "台账结论必须留下凭据");
    }

    @Test
    @DisplayName("跟踪过但本窗口无台账（只有窗口外记录）：NOT_READY + LEDGER_MISSING，不得借用前一天")
    void trackedButNoWindowLedgerIsNotReady() {
        coverage.returns(OfficialScopeCoveragePort.Ledger.missing("sku=7002|days=2026-11-01..2026-11-01|rows=0"));

        OfficialReadinessView view = service.check(scope("7002", DAY));

        assertEquals(OfficialReadinessState.NOT_READY, view.state(), view.reasons().toString());
        assertEquals(OfficialReadinessCodes.LEDGER_MISSING, view.firstCode());
        assertTrue(view.reasons().get(0).message().contains("没有本窗口"), view.reasons().get(0).message());
        assertFalse(view.zero());
    }

    // ------------------------------------------------------- 2) 台账完整 → READY

    @Test
    @DisplayName("台账完整 + 真零：READY + zero，指标按 ZERO 语义、比率 N/A")
    void completeLedgerWithTrueZeroIsReady() {
        coverage.returns(completeLedger("weibo"));

        OfficialReadinessView view = service.check(scope("7002", DAY));

        assertEquals(OfficialReadinessState.READY, view.state(), view.reasons().toString());
        assertTrue(view.ready());
        assertTrue(view.zero(), "台账完整 + 0 条 = 真零");
        assertEquals(0L, view.projectedCount());
        assertEquals(0L, view.esVisibleCount());
        assertNotNull(view.ledgerRevision());
        // 报告侧必须按 ZERO 出指标：0 条可用、差评率是 N/A 而不是 0%
        assertTrue(MetricStatus.ZERO.usable(), "真零是可用口径");
        assertFalse(MetricStatus.N_A.usable(), "分母 0 的比率是 N/A");
    }

    @Test
    @DisplayName("台账完整 + 有数据：READY 可发布，zero=false")
    void completeLedgerWithDataIsReady() {
        project("7002", DAY, 2);
        search.visible = 2L;
        coverage.returns(completeLedger("weibo"));

        OfficialReadinessView view = service.check(scope("7002", DAY));

        assertEquals(OfficialReadinessState.READY, view.state(), view.reasons().toString());
        assertFalse(view.zero());
        assertEquals(2L, view.projectedCount());
        assertEquals(2L, view.esVisibleCount());
    }

    // --------------------------------------------- 3) 同日两平台，一个平台缺

    @Test
    @DisplayName("同日两个平台，一个缺：NOT_READY + COLLECT_GAP，点名缺的平台与日期（另一个完成也不能掩盖）")
    void onePlatformGapCannotBeMaskedByAnotherPlatform() {
        project("7002", DAY, 1);
        search.visible = 1L;   // 有数据、搜索也可见，旧逻辑会放行
        coverage.returns(OfficialScopeCoveragePort.Ledger.present(
                "sku=7002|platforms=[weibo,xhs]",
                List.of(DAY), List.of(), Set.of("weibo", "xhs"),
                List.of(new OfficialScopeCoveragePort.Ledger.PlatformGap("xhs", List.of(DAY)))));

        OfficialReadinessView view = service.check(scope("7002", DAY));

        assertEquals(OfficialReadinessState.NOT_READY, view.state(),
                "另一个平台完成不能掩盖同日 xhs 的缺口: " + view.reasons());
        assertEquals(OfficialReadinessCodes.COLLECT_GAP, view.firstCode());
        assertFalse(view.zero());
        String message = view.reasons().get(0).message();
        assertTrue(message.contains("xhs"), "must name missing platform: " + message);
        assertTrue(message.contains("2026-11-01"), "must name missing day: " + message);
    }

    // --------------------------------------- 4) 窗口 11-24 但只有 11-23 台账

    @Test
    @DisplayName("窗口 2026-11-24，但台账只有 11-23：NOT_READY(LEDGER_MISSING)，不得借前一天")
    void previousDayLedgerDoesNotCoverTheWindow() {
        CollectCoverageRepository repository = mock(CollectCoverageRepository.class);
        ProductCatalogPort catalog = mock(ProductCatalogPort.class);
        when(catalog.products()).thenReturn(List.of(
                new ProductCatalogPort.Row(7L, "7002", "测试商品", "ON", null, null, null)));
        when(repository.findDistinctPlatformsByProductId(7L)).thenReturn(List.of("weibo"));
        // 台账里只有 11-23；本窗口 11-24 查不到任何行
        when(repository.findByProductIdAndBizDateBetweenOrderByBizDateAsc(7L, DAY_24, DAY_24))
                .thenReturn(List.of());
        JpaOfficialScopeCoveragePort port = new JpaOfficialScopeCoveragePort(repository, catalog);
        OfficialReadinessService jpaService = serviceWith(port);

        OfficialReadinessView view = jpaService.check(scope("7002", DAY_24));

        assertEquals(OfficialReadinessState.NOT_READY, view.state(), view.reasons().toString());
        assertEquals(OfficialReadinessCodes.LEDGER_MISSING, view.firstCode());
        assertTrue(view.reasons().get(0).message().contains("没有本窗口"), view.reasons().get(0).message());
        assertFalse(view.zero());
        verify(repository).findByProductIdAndBizDateBetweenOrderByBizDateAsc(7L, DAY_24, DAY_24);
    }

    @Test
    @DisplayName("台账表查询抛异常：UNKNOWN + STORE_UNAVAILABLE，不冒 500、不当成没缺口")
    void ledgerReadFailureIsUnknownNotReady() {
        coverage.failWith(new IllegalStateException("Communications link failure"));

        OfficialReadinessView view = service.check(scope("7002", DAY));

        assertEquals(OfficialReadinessState.UNKNOWN, view.state());
        assertEquals(OfficialReadinessCodes.STORE_UNAVAILABLE, view.firstCode());
        assertFalse(view.ready(), "台账不可达绝不能放行，哪怕投影/可见都说 0");
        assertFalse(view.zero());
    }

    // ---------------------------------------------------- 5) 迟到治理修订

    @Test
    @DisplayName("迟到修订：治理版本变化必须重新判定，旧凭据不复用；预期版本不符则 NOT_READY")
    void lateGovernanceRevisionForcesReevaluation() {
        coverage.returns(completeLedger("weibo"));
        governance.revision = "7";

        OfficialReadinessView before = service.check(scope("7002", DAY, "7"));
        assertEquals(OfficialReadinessState.READY, before.state(), before.reasons().toString());
        assertTrue(before.zero());
        String oldRevision = before.revision();
        String oldLedgerRevision = before.ledgerRevision();

        // 上游迟到重跑治理：版本 7 → 8，同一份预期版本（7）的请求必须重新判定
        governance.revision = "8";
        OfficialReadinessView stale = service.check(scope("7002", DAY, "7"));
        assertEquals(OfficialReadinessState.NOT_READY, stale.state(), stale.reasons().toString());
        assertEquals(OfficialReadinessCodes.GOVERNANCE_REVISION_MISMATCH, stale.firstCode());
        assertNotEquals(oldRevision, stale.revision(), "治理修订变化必须换凭据");
        assertNotEquals(oldLedgerRevision, stale.ledgerRevision(), "台账凭据里也要体现治理修订");

        // 预期改到新版本后重新判定为 READY，且凭据与旧版本不同（不能借旧凭据发布）
        OfficialReadinessView after = service.check(scope("7002", DAY, "8"));
        assertEquals(OfficialReadinessState.READY, after.state(), after.reasons().toString());
        assertNotEquals(oldRevision, after.revision());
    }

    // ---------------------------------------------------------------- helpers

    private static OfficialReadinessScope scope(String sku, LocalDate day) {
        return new OfficialReadinessScope(DS, sku, null, day, day, ZONE.getId(), null);
    }

    private static OfficialReadinessScope scope(String sku, LocalDate day, String governanceRevision) {
        return new OfficialReadinessScope(DS, sku, null, day, day, ZONE.getId(), governanceRevision);
    }

    private static OfficialScopeCoveragePort.Ledger completeLedger(String platform) {
        return OfficialScopeCoveragePort.Ledger.present("sku=7002|platforms=[" + platform + "]|complete",
                List.of(), List.of(), Set.of(platform), List.of());
    }

    private void project(String sku, LocalDate day, int count) {
        for (int i = 0; i < count; i++) {
            long epochMs = day.atTime(LocalTime.of(9, 0)).atZone(ZONE).toInstant().toEpochMilli() + i * 60_000L;
            store.put(ProjectionFixtures.doc("off:" + sku + ":" + i)
                    .sku(sku).publishEpochMs(epochMs)
                    .state(OfficialProjectionStates.PROJECTED).build());
        }
    }

    private static final class FakeSearch implements OfficialReadinessSearchPort {

        private long visible;
        private RuntimeException failure;

        @Override
        public long visibleCount(String datasetKey) {
            if (failure != null) {
                throw failure;
            }
            return visible;
        }

        @Override
        public long visibleCount(String datasetKey, String sku, Long fromEpochMs, Long toEpochMs) {
            return visibleCount(datasetKey);
        }
    }

    private static final class FakeCoverage implements OfficialScopeCoveragePort {

        private Ledger next;
        private RuntimeException failure;

        void returns(Ledger ledger) {
            this.next = ledger;
        }

        void failWith(RuntimeException error) {
            this.failure = error;
        }

        @Override
        public Ledger ledger(OfficialReadinessScope scope) {
            if (failure != null) {
                throw failure;
            }
            return next == null ? Ledger.missing() : next;
        }
    }

    private static final class FakeGovernance implements OfficialGovernanceRevisionPort {

        private String revision;
        private RuntimeException failure;

        @Override
        public String currentRevision(String datasetKey) {
            if (failure != null) {
                throw failure;
            }
            return revision;
        }
    }
}
