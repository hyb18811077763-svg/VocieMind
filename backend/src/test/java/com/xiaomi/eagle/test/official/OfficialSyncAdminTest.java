package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.official.projection.OfficialProjectCodec;
import com.xiaomi.eagle.official.projection.OfficialProjectionNotifier;
import com.xiaomi.eagle.official.projection.OfficialProjectionProperties;
import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import com.xiaomi.eagle.official.reconcile.OfficialIndexReconciler;
import com.xiaomi.eagle.official.reconcile.OfficialReconcileAnalyzer;
import com.xiaomi.eagle.official.reconcile.OfficialSyncAdminController;
import com.xiaomi.eagle.official.reconcile.OfficialSyncAdminService;
import com.xiaomi.eagle.security.AdminGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 管理端入口：权限、必填校验、幂等、审计（操作者 + 原因 + 复验结果）。
 *
 * <p>为什么连 Controller 一起测：补偿是"会写状态"的接口，鉴权与参数校验如果只写在文档里，
 * 上线后第一个 curl 就能绕过。这里直接打 controller，证明 401/403/400 由代码保证。
 */
class OfficialSyncAdminTest {

    private static final long NOW = 1_800_000_000_000L;

    private InMemoryOfficialProjectionStore store;
    private RecordingReconcileAuditStore audit;
    private RecordingNotifyPort notify;
    private AdminGuard guard;
    private OfficialSyncAdminService service;
    private OfficialSyncAdminController controller;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        OfficialProjectionProperties properties = new OfficialProjectionProperties();
        properties.setLeaseSeconds(120);
        store = new InMemoryOfficialProjectionStore();
        audit = new RecordingReconcileAuditStore();
        notify = new RecordingNotifyPort();
        LongSupplier clock = System::currentTimeMillis;
        OfficialProjectionNotifier notifier = new OfficialProjectionNotifier(properties, store, notify,
                new OfficialProjectCodec(), clock);
        OfficialIndexReconciler reconciler = new OfficialIndexReconciler(properties, store,
                new FakeOfficialIndexSnapshot(), new OfficialReconcileAnalyzer(), audit,
                System::currentTimeMillis);

        ObjectProvider<OfficialProjectionNotifier> notifierProvider = mock(ObjectProvider.class);
        when(notifierProvider.getIfAvailable()).thenReturn(notifier);
        ObjectProvider<OfficialIndexReconciler> reconcilerProvider = mock(ObjectProvider.class);
        when(reconcilerProvider.getIfAvailable()).thenReturn(reconciler);

        guard = new AdminGuard();
        ReflectionTestUtils.setField(guard, "adminToken", "tok-123");
        ReflectionTestUtils.setField(guard, "writeEnabled", true);

        com.xiaomi.eagle.official.OfficialNlpProperties nlp = new com.xiaomi.eagle.official.OfficialNlpProperties();
        nlp.setDatasetKey("ds:美妆:official");
        service = new OfficialSyncAdminService(store, audit, notifierProvider, reconcilerProvider, nlp);
        controller = new OfficialSyncAdminController(guard, service, properties);
    }

    @Test
    @DisplayName("无令牌 401、错令牌 403、无原因 400：补偿接口不能裸奔")
    void compensateRequiresAdminTokenAndReason() {
        store.put(ProjectionFixtures.doc("k1").build());
        var body = new OfficialSyncAdminController.CompensateRequest("k1", "ES 丢文档");

        BusinessException noToken = assertThrows(BusinessException.class,
                () -> controller.compensate(null, "ops", body));
        assertEquals(401, noToken.getCode());

        BusinessException wrong = assertThrows(BusinessException.class,
                () -> controller.compensate("wrong", "ops", body));
        assertEquals(403, wrong.getCode());

        BusinessException noReason = assertThrows(BusinessException.class,
                () -> controller.compensate("tok-123", "ops",
                        new OfficialSyncAdminController.CompensateRequest("k1", " ")));
        assertEquals(400, noReason.getCode());

        assertEquals(0, notify.sent.size(), "被拒的请求不得产生任何副作用");
        assertEquals(OfficialProjectionStates.PENDING, store.get("k1").state());
    }

    @Test
    @DisplayName("补偿幂等：连点两次只发一条通知，第二次返回 ALREADY_IN_FLIGHT")
    void compensateIsIdempotent() {
        store.put(ProjectionFixtures.doc("k1").state(OfficialProjectionStates.FAILED).attempts(6)
                .retryable(false).build());
        var body = new OfficialSyncAdminController.CompensateRequest("k1", "mapping 已修复");

        var first = controller.compensate("tok-123", "ops", body).getData();
        assertEquals("REQUEUED_AND_DISPATCHED", first.action());
        assertEquals(1, notify.sent.size());

        var second = controller.compensate("tok-123", "ops", body).getData();
        assertEquals("ALREADY_IN_FLIGHT", second.action());
        assertEquals(1, notify.sent.size(), "第二次不得重复派发");
        // 两套租约分离后通知器不再改 state：派发完仍是 PENDING，靠"发送槽/重发窗口"判在飞
        assertEquals(OfficialProjectionStates.PENDING, second.stateAfter());
    }

    @Test
    @DisplayName("补偿记录操作者、原因与复验结果（审计可追溯）")
    void compensateRecordsOperatorReasonAndRecheck() {
        store.put(ProjectionFixtures.doc("k1").state(OfficialProjectionStates.QUARANTINED).build());
        var view = controller.compensate("tok-123", "%E5%BC%A0%E4%B8%89", // 张三
                new OfficialSyncAdminController.CompensateRequest("k1", "确认是同一内容，重投")).getData();

        assertEquals("REQUEUED_AND_DISPATCHED", view.action());
        assertTrue(view.detail().contains("复验 state="), "必须带复验结果: " + view.detail());
        var entry = audit.entries.stream().filter(e -> "REQUEUE".equals(e.action())).findFirst().orElseThrow();
        assertEquals("张三", entry.operator(), "X-Operator 需 URL 解码后留痕");
        assertEquals("确认是同一内容，重投", entry.reason());
        assertEquals("REQUEUED_AND_DISPATCHED", entry.result());
    }

    @Test
    @DisplayName("已投影且版本一致：不重投（避免无意义覆盖），返回 ALREADY_PROJECTED")
    void alreadyProjectedIsNotRequeued() {
        store.put(ProjectionFixtures.doc("k1").state(OfficialProjectionStates.PROJECTED).version(1000L)
                .esVersion(1000L).build());

        var view = controller.compensate("tok-123", "ops",
                new OfficialSyncAdminController.CompensateRequest("k1", "例行检查")).getData();

        assertEquals("ALREADY_PROJECTED", view.action());
        assertEquals(0, notify.sent.size());
        assertEquals(OfficialProjectionStates.PROJECTED, store.get("k1").state());
    }

    @Test
    @DisplayName("状态总览：给出各状态计数、投影率与异常明细")
    void statusReportsCountsAndFailures() {
        store.put(ProjectionFixtures.doc("k1").state(OfficialProjectionStates.PROJECTED).build());
        store.put(ProjectionFixtures.doc("k2").state(OfficialProjectionStates.PROJECTED).build());
        store.put(ProjectionFixtures.doc("k3").state(OfficialProjectionStates.FAILED)
                .lastError("strict_dynamic_mapping_exception").build());

        var status = controller.status("tok-123", "ops", null, 20).getData();

        assertEquals(3L, status.total());
        assertEquals(2L, status.counts().get(OfficialProjectionStates.PROJECTED));
        assertEquals(1L, status.counts().get(OfficialProjectionStates.FAILED));
        assertEquals(1, status.failed().size());
        assertTrue(status.projectedRate() > 0.6 && status.projectedRate() < 0.7);
    }

    @Test
    @DisplayName("不存在的 officialKey：404，且不产生通知")
    void compensateUnknownKeyIs404() {
        BusinessException e = assertThrows(BusinessException.class, () -> controller.compensate("tok-123",
                "ops", new OfficialSyncAdminController.CompensateRequest("nope", "测试")));
        assertEquals(404, e.getCode());
        assertEquals(0, notify.sent.size());
    }

    @Test
    @DisplayName("配置视图：暴露真实写入前缀与沙箱开关（避免「以为写的是正式索引」）")
    void configShowsEffectiveTargets() {
        var config = controller.config("tok-123", "ops").getData();
        assertEquals("eagle-mvp-reviews-official-v2-sandbox", config.get("indexPrefix"));
        assertEquals("eagle-mvp-reviews-official-sandbox", config.get("readAlias"));
        assertEquals(true, config.get("sandbox"));
    }

    @Test
    @DisplayName("管理端不传 datasetKey：按配置的官方数据集查，不把 null 送进 ES")
    void reconcileDefaultsToConfiguredDataset() {
        OfficialSyncAdminService.ReconcileView view = service.runReconcile(null, "tester");
        assertEquals("ds:美妆:official", view.datasetKey(), "缺省数据集必须是配置里的官方数据集");
    }
}
