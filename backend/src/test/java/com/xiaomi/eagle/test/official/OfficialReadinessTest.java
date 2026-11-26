package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.official.OfficialNlpProperties;
import com.xiaomi.eagle.official.OfficialTimes;
import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import com.xiaomi.eagle.official.readiness.OfficialReadinessBatchPort;
import com.xiaomi.eagle.official.readiness.OfficialReadinessCodes;
import com.xiaomi.eagle.official.readiness.OfficialReadinessController;
import com.xiaomi.eagle.official.readiness.OfficialReadinessReason;
import com.xiaomi.eagle.official.readiness.OfficialReadinessSearchPort;
import com.xiaomi.eagle.official.readiness.OfficialReadinessService;
import com.xiaomi.eagle.official.readiness.OfficialReadinessState;
import com.xiaomi.eagle.official.readiness.OfficialReadinessView;
import com.xiaomi.eagle.official.reconcile.OfficialReconcileAuditStore;
import com.xiaomi.eagle.official.reconcile.OfficialReconcileFinding;
import com.xiaomi.eagle.security.AdminGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 范围就绪判定：每条门槛单独可证伪，且"ES 不可达"绝不能被读成"可见 0 条"。
 *
 * <p>测试策略：投影状态用内存状态机（与 Mongo 条件更新语义对齐），批次与 ES 可见性用
 * 两个可编程端口。这样"数量对不上"、"查不到"、"批次成员缺口"都能离线造出来，
 * 不需要真实 ES/MySQL，也不会因为环境抖动把结论变成偶发失败。
 */
class OfficialReadinessTest {

    private static final String DS = "ds:美妆:official";

    private InMemoryOfficialProjectionStore store;
    private RecordingReconcileAuditStore audit;
    private FakeSearchPort search;
    private FakeBatchPort batches;
    private OfficialReadinessService service;
    private OfficialReadinessController controller;

    @BeforeEach
    void setUp() {
        store = new InMemoryOfficialProjectionStore();
        audit = new RecordingReconcileAuditStore();
        search = new FakeSearchPort();
        batches = new FakeBatchPort();

        OfficialNlpProperties nlp = new OfficialNlpProperties();
        nlp.setDatasetKey(DS);
        service = new OfficialReadinessService(store, batches, search, audit, nlp);

        AdminGuard guard = new AdminGuard();
        ReflectionTestUtils.setField(guard, "adminToken", "tok-123");
        ReflectionTestUtils.setField(guard, "writeEnabled", true);
        controller = new OfficialReadinessController(guard, service);
    }

    // ------------------------------------------------------------------ 通过

    @Test
    @DisplayName("全部门槛满足：READY，且同一份数据两次判定 revision 完全一致（可复现）")
    void readyWhenAllGatesPass() {
        projected("off:1", 1L);
        projected("off:2", 2L);
        search.visible = 2L;

        OfficialReadinessView view = service.check((String) null);

        assertEquals(OfficialReadinessState.READY, view.state());
        assertTrue(view.ready());
        assertTrue(view.reasons().isEmpty(), "READY 不应带原因: " + view.reasons());
        assertEquals(DS, view.datasetKey(), "不传 datasetKey 必须落到配置的官方数据集");
        assertEquals(2L, view.projectedCount());
        assertEquals(2L, view.esVisibleCount());
        assertNotNull(view.revision());
        assertTrue(view.revision().matches("[0-9a-f]{16}"), "revision 必须是 sha256 前 16 位: " + view.revision());
        assertNotNull(view.checkedAt());

        OfficialReadinessView again = service.check(DS);
        assertEquals(view.revision(), again.revision(), "数据没变，revision 必须稳定（下游靠它复验）");
        assertEquals(OfficialReadinessState.READY, again.state());
    }

    // ------------------------------------------------------- a) 未完成批次

    @Test
    @DisplayName("存在未 DONE 批次（含成员未登记）：NOT_READY + INGEST_PENDING，并点名前 3 个批次号")
    void openBatchBlocksReadiness() {
        batches.lags.add(new OfficialReadinessBatchPort.BatchLag("ING-20261125-0001", "PARTIAL", 5, 3));
        batches.lags.add(new OfficialReadinessBatchPort.BatchLag("ING-20261125-0002", "RECEIVED", 2, 2));
        batches.lags.add(new OfficialReadinessBatchPort.BatchLag("ING-20261125-0003", "RECEIVED", 1, 0));
        batches.lags.add(new OfficialReadinessBatchPort.BatchLag("ING-20261125-0004", "RECEIVED", 1, 0));

        OfficialReadinessView view = service.check(DS);

        assertEquals(OfficialReadinessState.NOT_READY, view.state());
        OfficialReadinessReason reason = reason(view, OfficialReadinessCodes.INGEST_PENDING);
        assertNotNull(reason, "必须有 INGEST_PENDING: " + view.reasons());
        assertEquals(4L, reason.count(), "count 是未完成批次总数");
        assertEquals(4, view.openBatches());
        assertTrue(reason.message().contains("ING-20261125-0001"), "要点名批次号: " + reason.message());
        assertTrue(reason.message().contains("ING-20261125-0003"), "前 3 个都要点名: " + reason.message());
        assertFalse(reason.message().contains("ING-20261125-0004"), "第 4 个用「等」收尾: " + reason.message());
        assertTrue(reason.message().contains("成员未登记 3 个"), "成员缺口要单独给出: " + reason.message());
    }

    // ------------------------------------------------------- b) 投影未完成

    @Test
    @DisplayName("仍有 PENDING/CLAIMED 投影：NOT_READY + PROJECTION_PENDING（两个状态合计计数）")
    void projectionPendingBlocksReadiness() {
        store.put(ProjectionFixtures.doc("off:1").state(OfficialProjectionStates.PENDING).build());
        store.put(ProjectionFixtures.doc("off:2").state(OfficialProjectionStates.CLAIMED)
                .claimId("claim-1").leaseUntil(9_999_999_999_999L).build());
        search.visible = 0L;

        OfficialReadinessView view = service.check(DS);

        assertEquals(OfficialReadinessState.NOT_READY, view.state());
        OfficialReadinessReason reason = reason(view, OfficialReadinessCodes.PROJECTION_PENDING);
        assertNotNull(reason, "必须有 PROJECTION_PENDING: " + view.reasons());
        assertEquals(2L, reason.count());
        assertTrue(reason.message().contains("PENDING 1"), reason.message());
        assertTrue(reason.message().contains("PROJ_CLAIMED 1"), reason.message());
    }

    // ---------------------------------------------------- c) 永久失败/隔离

    @Test
    @DisplayName("FAILED 与 PROJ_QUARANTINED 分开报（处置动作不同），且都能独立阻塞发布")
    void failedAndQuarantinedReportedSeparately() {
        projected("off:1", 1L);
        store.put(ProjectionFixtures.doc("off:2").state(OfficialProjectionStates.FAILED)
                .lastError("strict_dynamic_mapping_exception").retryable(false).build());
        store.put(ProjectionFixtures.doc("off:3").state(OfficialProjectionStates.QUARANTINED)
                .lastError("409 同版异内容").build());
        search.visible = 1L;

        OfficialReadinessView view = service.check(DS);

        assertEquals(OfficialReadinessState.NOT_READY, view.state());
        OfficialReadinessReason failed = reason(view, OfficialReadinessCodes.PROJECTION_FAILED);
        OfficialReadinessReason quarantined = reason(view, OfficialReadinessCodes.PROJECTION_QUARANTINED);
        assertNotNull(failed, "必须有 PROJECTION_FAILED: " + view.reasons());
        assertNotNull(quarantined, "必须有 PROJECTION_QUARANTINED: " + view.reasons());
        assertEquals(1L, failed.count());
        assertEquals(1L, quarantined.count());
        assertNull(reason(view, OfficialReadinessCodes.SEARCH_NOT_VISIBLE), "可见数与已投影数一致，不该报不可见");
    }

    // ------------------------------------------------------- d) 搜索可见性

    @Test
    @DisplayName("ES 不可达：UNKNOWN + SEARCH_UNAVAILABLE，可见数为 null（绝不当作 0 条）")
    void esUnavailableIsUnknownNotZero() {
        projected("off:1", 1L);
        projected("off:2", 2L);
        search.failure = new IOException("Connection refused");

        OfficialReadinessView view = service.check(DS);

        assertEquals(OfficialReadinessState.UNKNOWN, view.state());
        assertFalse(view.ready());
        assertNull(view.esVisibleCount(), "查不到就是查不到，不能填 0");
        OfficialReadinessReason unavailable = reason(view, OfficialReadinessCodes.SEARCH_UNAVAILABLE);
        assertNotNull(unavailable, "必须有 SEARCH_UNAVAILABLE: " + view.reasons());
        assertEquals(-1L, unavailable.count(), "未知数量用 -1 表示，不用 0");
        assertEquals(2L, view.projectedCount(), "已投影数照常报出，方便对照");
        assertNull(reason(view, OfficialReadinessCodes.SEARCH_NOT_VISIBLE),
                "可见数未知时不能判「不可见」，否则等于把未知当 0 比较");
    }

    // ------------------------------------------- d2) 基础设施不可达 = UNKNOWN

    @Test
    @DisplayName("Mongo 读失败：UNKNOWN + STORE_UNAVAILABLE（点名 Mongo），已投影数为 -1 而不是 0")
    void mongoUnavailableIsUnknownNotZero() {
        store.setFailReads(true);
        search.visible = 0L;   // ES 还活着：仍然照实报出可见数，但不做等值比较

        OfficialReadinessView view = service.check(DS);

        assertEquals(OfficialReadinessState.UNKNOWN, view.state(), "不可达只能得出未知，不能冒 500 或判 NOT_READY");
        assertFalse(view.ready());
        OfficialReadinessReason unavailable = reason(view, OfficialReadinessCodes.STORE_UNAVAILABLE);
        assertNotNull(unavailable, "必须有 STORE_UNAVAILABLE: " + view.reasons());
        assertTrue(unavailable.message().contains("Mongo"), "说明里要点名组件: " + unavailable.message());
        assertEquals(-1L, unavailable.count(), "未知数量用 -1 表示，不用 0");
        assertEquals(-1L, view.projectedCount(), "读不到已投影数就不能填 0");
        assertTrue(view.counts().isEmpty(), "没有可信计数就不要编一份出来");
        assertNull(reason(view, OfficialReadinessCodes.SEARCH_NOT_VISIBLE),
                "已投影数未知时不能拿它跟可见数比较");
    }

    @Test
    @DisplayName("接收台账（MySQL）读失败：UNKNOWN + STORE_UNAVAILABLE，未完成批次数为 -1")
    void batchStoreUnavailableIsUnknownNotZero() {
        projected("off:1", 1L);
        search.visible = 1L;
        batches.failure = new IllegalStateException("Communications link failure");

        OfficialReadinessView view = service.check(DS);

        assertEquals(OfficialReadinessState.UNKNOWN, view.state());
        OfficialReadinessReason unavailable = reason(view, OfficialReadinessCodes.STORE_UNAVAILABLE);
        assertNotNull(unavailable, "必须有 STORE_UNAVAILABLE: " + view.reasons());
        assertTrue(unavailable.message().contains("MySQL"), "说明里要点名组件: " + unavailable.message());
        assertEquals(-1, view.openBatches(), "读不到就是未知，不能当成 0 个未完成批次");
        assertNull(reason(view, OfficialReadinessCodes.INGEST_PENDING));
    }

    @Test
    @DisplayName("对账审计（MySQL）读失败：UNKNOWN + STORE_UNAVAILABLE，未修复差异数为 -1")
    void auditStoreUnavailableIsUnknownNotZero() {
        projected("off:1", 1L);
        search.visible = 1L;
        audit.failReads = true;

        OfficialReadinessView view = service.check(DS);

        assertEquals(OfficialReadinessState.UNKNOWN, view.state());
        OfficialReadinessReason unavailable = reason(view, OfficialReadinessCodes.STORE_UNAVAILABLE);
        assertNotNull(unavailable, "必须有 STORE_UNAVAILABLE: " + view.reasons());
        assertTrue(unavailable.message().contains("对账审计"), unavailable.message());
        assertEquals(-1, view.unrepairedDrift(), "读不到差异数不能当作 0 条");
    }

    @Test
    @DisplayName("控制器兜底：服务抛出的任何异常都变成 HTTP 200 + UNKNOWN(INTERNAL_ERROR)")
    void controllerFallsBackToUnknownOnUnexpectedError() {
        OfficialNlpProperties nlp = new OfficialNlpProperties();
        nlp.setDatasetKey(DS);
        OfficialReadinessService exploding = new OfficialReadinessService(store, batches, search, audit, nlp) {
            @Override
            public OfficialReadinessView check(String datasetKey) {
                throw new IllegalStateException("boom: 未预期异常");
            }
        };
        AdminGuard guard = new AdminGuard();
        ReflectionTestUtils.setField(guard, "adminToken", "tok-123");
        ReflectionTestUtils.setField(guard, "writeEnabled", true);
        OfficialReadinessController fallback = new OfficialReadinessController(guard, exploding);

        OfficialReadinessView view = fallback.readiness("tok-123", "ops", DS).getData();

        assertEquals(OfficialReadinessState.UNKNOWN, view.state());
        OfficialReadinessReason reason = reason(view, OfficialReadinessCodes.INTERNAL_ERROR);
        assertNotNull(reason, "必须有 INTERNAL_ERROR: " + view.reasons());
        assertEquals(-1L, reason.count());
        assertEquals(DS, view.datasetKey());
        assertFalse(view.ready());
    }

    @Test
    @DisplayName("ES 可见数与已投影数不等：NOT_READY + SEARCH_NOT_VISIBLE，两边数量都带上")
    void searchNotVisibleBlocksReadiness() {
        projected("off:1", 1L);
        projected("off:2", 2L);
        search.visible = 1L;

        OfficialReadinessView view = service.check(DS);

        assertEquals(OfficialReadinessState.NOT_READY, view.state());
        OfficialReadinessReason reason = reason(view, OfficialReadinessCodes.SEARCH_NOT_VISIBLE);
        assertNotNull(reason, "必须有 SEARCH_NOT_VISIBLE: " + view.reasons());
        assertEquals(1L, reason.count(), "count 是缺口条数");
        assertTrue(reason.message().contains("可见 1 条"), reason.message());
        assertTrue(reason.message().contains("已投影 2 条"), reason.message());
    }

    // ------------------------------------------------- e) 对账差异

    @Test
    @DisplayName("对账有未修复的严重差异：NOT_READY + RECONCILE_DRIFT；已成功重登的不再计入")
    void reconcileDriftBlocksReadiness() {
        projected("off:1", 1L);
        search.visible = 1L;

        audit.record(scan(DS, "off:9", OfficialReconcileFinding.Category.MISSING_DOC));
        audit.record(scan(DS, "off:8", OfficialReconcileFinding.Category.VERSION_LAG));
        audit.record(scan(DS, "off:7", OfficialReconcileFinding.Category.ORPHAN));

        OfficialReadinessView view = service.check(DS);
        assertEquals(OfficialReadinessState.NOT_READY, view.state());
        OfficialReadinessReason drift = reason(view, OfficialReadinessCodes.RECONCILE_DRIFT);
        assertNotNull(drift, "必须有 RECONCILE_DRIFT: " + view.reasons());
        assertEquals(2L, drift.count(), "缺失+落后=2；孤立不该计入严重差异");
        assertEquals(2, view.unrepairedDrift());

        // 重登成功 = 义务交还投影链路，后续由 PROJECTED / 可见性反映，不再阻塞
        audit.record(requeue(DS, "off:9", OfficialReconcileFinding.Category.MISSING_DOC, "REQUEUED"));
        OfficialReadinessView afterRequeue = service.check(DS);
        assertEquals(1L, reason(afterRequeue, OfficialReadinessCodes.RECONCILE_DRIFT).count());
        assertNotEquals(view.revision(), afterRequeue.revision(), "差异数变化必须换 revision");
    }

    // ------------------------------------------------------------- revision

    @Test
    @DisplayName("数据一变 revision 就变（下游发布前复验靠它）")
    void revisionChangesWhenDataChanges() {
        projected("off:1", 1L);
        projected("off:2", 2L);
        search.visible = 2L;
        String ready = service.check(DS).revision();

        // 多一条已投影（且可见数跟上）：仍是 READY，但凭据必须换
        projected("off:3", 3L);
        search.visible = 3L;
        String afterMore = service.check(DS).revision();
        assertEquals(OfficialReadinessState.READY, service.check(DS).state());
        assertNotEquals(ready, afterMore);

        // 只有可见数变了（ES 落后）：也必须换
        search.visible = 2L;
        String afterVisibilityChange = service.check(DS).revision();
        assertNotEquals(afterMore, afterVisibilityChange);
        assertNotEquals(ready, afterVisibilityChange);

        // 批次出现缺口：也必须换
        batches.lags.add(new OfficialReadinessBatchPort.BatchLag("ING-X", "RECEIVED", 1, 0));
        assertNotEquals(afterVisibilityChange, service.check(DS).revision());
    }

    // ------------------------------------------------------- 多原因同时返回

    @Test
    @DisplayName("多个门槛同时不满足：一次返回多条结构化 reason（运维不必逐条试）")
    void multipleReasonsReturnedTogether() {
        store.put(ProjectionFixtures.doc("off:1").state(OfficialProjectionStates.PENDING).build());
        store.put(ProjectionFixtures.doc("off:2").state(OfficialProjectionStates.FAILED).build());
        store.put(ProjectionFixtures.doc("off:3").state(OfficialProjectionStates.PROJECTED).commentId(3L).build());
        search.visible = 1L;
        batches.lags.add(new OfficialReadinessBatchPort.BatchLag("ING-20261125-9", "PARTIAL", 3, 1));
        audit.record(scan(DS, "off:8", OfficialReconcileFinding.Category.SAME_VERSION_DIFF_CONTENT));

        OfficialReadinessView view = service.check(DS);

        assertEquals(OfficialReadinessState.NOT_READY, view.state());
        assertTrue(view.reasons().size() >= 4, "应同时给出多条原因: " + view.reasons());
        assertNotNull(reason(view, OfficialReadinessCodes.INGEST_PENDING));
        assertNotNull(reason(view, OfficialReadinessCodes.PROJECTION_PENDING));
        assertNotNull(reason(view, OfficialReadinessCodes.PROJECTION_FAILED));
        assertNotNull(reason(view, OfficialReadinessCodes.RECONCILE_DRIFT));
    }

    // ---------------------------------------------------------------- 权限

    @Test
    @DisplayName("就绪接口走 AdminGuard：无令牌 401、错令牌 403，令牌正确才返回结论")
    void readinessRequiresAdminToken() {
        projected("off:1", 1L);
        search.visible = 1L;

        BusinessException noToken = assertThrows(BusinessException.class,
                () -> controller.readiness(null, "ops", null));
        assertEquals(401, noToken.getCode());

        BusinessException wrong = assertThrows(BusinessException.class,
                () -> controller.readiness("wrong", "ops", null));
        assertEquals(403, wrong.getCode());

        OfficialReadinessView ok = controller.readiness("tok-123", "ops", DS).getData();
        assertEquals(OfficialReadinessState.READY, ok.state());
        assertEquals(DS, ok.datasetKey());
    }

    // -------------------------------------------------------------- helpers

    private void projected(String key, long commentId) {
        store.put(ProjectionFixtures.doc(key).state(OfficialProjectionStates.PROJECTED)
                .commentId(commentId).esVersion(1000L).build());
    }

    private static OfficialReadinessReason reason(OfficialReadinessView view, String code) {
        return view.reasons().stream().filter(r -> code.equals(r.code())).findFirst().orElse(null);
    }

    private static OfficialReconcileAuditStore.Entry scan(String datasetKey, String key,
                                                          OfficialReconcileFinding.Category category) {
        return new OfficialReconcileAuditStore.Entry(null, datasetKey, key, 1L, category.name(), key + ":v1",
                1000L, 1000L, "SCAN", "system:reconcile", "月度巡检", "FOUND",
                category.label() + " 测试数据", LocalDateTime.now(OfficialTimes.ZONE));
    }

    private static OfficialReconcileAuditStore.Entry requeue(String datasetKey, String key,
                                                             OfficialReconcileFinding.Category category,
                                                             String result) {
        // 与 OfficialIndexReconciler.compensate 一致：补偿审计不带 datasetKey
        return new OfficialReconcileAuditStore.Entry(null, null, key, 1L, category.name(), key + ":v1",
                1000L, 1000L, "REQUEUE", "system:reconcile", "月度巡检自动重登", result,
                "重登后 state=PENDING", LocalDateTime.now(OfficialTimes.ZONE));
    }

    /** 可编程的可见性探针：{@code failure} 非空时模拟 ES 不可达。 */
    private static final class FakeSearchPort implements OfficialReadinessSearchPort {

        private long visible = 0L;
        private IOException failure;

        @Override
        public long visibleCount(String datasetKey) throws IOException {
            if (failure != null) {
                throw failure;
            }
            return visible;
        }
    }

    /** 可编程的批次端口。 */
    private static final class FakeBatchPort implements OfficialReadinessBatchPort {

        private final List<BatchLag> lags = new ArrayList<>();
        /** 非空时模拟 MySQL 不可达。 */
        private RuntimeException failure;

        @Override
        public List<BatchLag> openBatches(String datasetKey, int limit) {
            if (failure != null) {
                throw failure;
            }
            return lags.size() > limit ? lags.subList(0, limit) : lags;
        }
    }
}
