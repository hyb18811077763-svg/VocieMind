package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.projection.OfficialProjectionProperties;
import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import com.xiaomi.eagle.official.reconcile.OfficialIndexReconciler;
import com.xiaomi.eagle.official.reconcile.OfficialReconcileAnalyzer;
import com.xiaomi.eagle.official.reconcile.OfficialReconcileAuditStore;
import com.xiaomi.eagle.official.reconcile.OfficialReconcileFinding;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 对账补偿：<b>只重登，不重写</b>。
 *
 * <p>补偿唯一被允许的动作是把 Mongo 的 syncTask 改回 PENDING（attempts 归零、版本不动），
 * 然后让正常链路（扫描器 + 投影器）去写 ES。这样人工介入和自动投递走的是同一条路径，
 * 不存在"补偿脚本绕过 409 覆盖正式索引"的可能。
 */
class OfficialReconcileCompensationTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final String IDX = "eagle-mvp-reviews-official-v2-sandbox-202611";

    private OfficialProjectionProperties properties;
    private InMemoryOfficialProjectionStore store;
    private FakeOfficialIndexSnapshot snapshot;
    private RecordingReconcileAuditStore audit;
    private AtomicLong clock;
    private OfficialIndexReconciler reconciler;

    @BeforeEach
    void setUp() {
        properties = new OfficialProjectionProperties();
        properties.setReconcileLimit(100);
        store = new InMemoryOfficialProjectionStore();
        snapshot = new FakeOfficialIndexSnapshot();
        audit = new RecordingReconcileAuditStore();
        clock = new AtomicLong(NOW);
        reconciler = new OfficialIndexReconciler(properties, store, snapshot, new OfficialReconcileAnalyzer(),
                audit, clock::get);
    }

    @Test
    @DisplayName("落后 → 重登为 PENDING（版本/摘要不动），审计留痕")
    void versionLagIsRequeued() {
        store.put(ProjectionFixtures.doc("k1").state(OfficialProjectionStates.PROJECTED).commentId(1L)
                .version(2000L).payloadHash("h2").esVersion(1000L).build());
        snapshot.add(1L, 1000L, "h1", "k1", IDX);

        OfficialIndexReconciler.Report report = reconciler.run("ds:美妆:official", true, "ops:张三");

        assertEquals(1, report.findings().size());
        assertEquals(1, report.requeued());
        var after = store.get("k1");
        assertEquals(OfficialProjectionStates.PENDING, after.state());
        assertEquals(2000L, after.version(), "重登不得改版本");
        assertEquals(0, after.task().attempts(), "补偿要清空 attempts");
        assertEquals(1000L, after.task().esVersion().longValue(), "ES 侧记录不变（没写过 ES）");
        assertTrue(audit.entries.stream().anyMatch(e -> "REQUEUE".equals(e.action())
                && "REQUEUED".equals(e.result()) && "ops:张三".equals(e.operator())));
        assertTrue(audit.entries.stream().anyMatch(e -> "SCAN".equals(e.action())));
    }

    @Test
    @DisplayName("补偿只重登：不产生任何 ES 写入（版本/摘要/索引都没碰）")
    void compensationNeverWritesEs() {
        store.put(ProjectionFixtures.doc("k1").state(OfficialProjectionStates.PROJECTED).commentId(1L)
                .version(1000L).payloadHash("h1").build());
        // ES 里没有这条文档 → MISSING_DOC
        OfficialIndexReconciler.Report report = reconciler.run("ds:美妆:official", true, "ops");

        assertEquals(1, report.findings().size());
        var after = store.get("k1");
        assertEquals(OfficialProjectionStates.PENDING, after.state());
        assertNull(after.task().esVersion(), "重登前没有任何 esVersion，重登后也不该凭空出现");
        assertEquals("h1", after.payloadHash(), "内容摘要不得被补偿改写");
    }

    @Test
    @DisplayName("CAS 不匹配（巡检后版本又变了）：放弃重登，记 CAS_MISMATCH")
    void casMismatchIsRecorded() {
        store.put(ProjectionFixtures.doc("k1").state(OfficialProjectionStates.PROJECTED).commentId(1L)
                .version(3000L).payloadHash("h3").build());
        OfficialReconcileFinding finding = new OfficialReconcileFinding(
                OfficialReconcileFinding.Category.VERSION_LAG, "k1", 1L, "k1:v1", 1000L, 900L,
                List.of(IDX), "ES v900 < Mongo v1000");

        OfficialIndexReconciler.Compensation compensation = reconciler.compensate(List.of(finding), "ops",
                "测试", false);

        assertEquals(0, compensation.requeued());
        assertEquals(1, compensation.skipped());
        assertEquals(OfficialProjectionStates.PROJECTED, store.get("k1").state(), "不能把当前状态打回");
        assertTrue(audit.entries.stream().anyMatch(e -> "CAS_MISMATCH".equals(e.result())));
    }

    @Test
    @DisplayName("孤立 / 跨月重复：只审计不重登（删哪个月份必须人工判断）")
    void orphanAndCrossMonthAreNotRequeued() {
        OfficialReconcileFinding orphan = new OfficialReconcileFinding(
                OfficialReconcileFinding.Category.ORPHAN, "k-orphan", 6L, null, null, 1000L,
                List.of(IDX), "ES 有、Mongo 无");
        OfficialReconcileFinding cross = new OfficialReconcileFinding(
                OfficialReconcileFinding.Category.CROSS_MONTH_DUPLICATE, "k-cross", 7L, null, null, 1000L,
                List.of(IDX, IDX.replace("202611", "202612")), "跨月");

        OfficialIndexReconciler.Compensation compensation = reconciler.compensate(List.of(orphan, cross),
                "ops", "测试", false);

        assertEquals(0, compensation.requeued());
        assertEquals(2, compensation.skipped());
        assertEquals(2, audit.entries.stream().filter(e -> "SKIP".equals(e.action())).count());
    }

    @Test
    @DisplayName("ES 不可读：这轮不判（绝不把「查不到」当成「全缺失」）")
    void esUnreadableDoesNotProduceFindings() {
        store.put(ProjectionFixtures.doc("k1").state(OfficialProjectionStates.PROJECTED).commentId(1L)
                .version(1000L).payloadHash("h1").build());
        snapshot.fail = true;

        OfficialIndexReconciler.Report report = reconciler.run("ds:美妆:official", true, "ops");

        assertTrue(report.findings().isEmpty());
        assertFalse(report.errors().isEmpty());
        assertEquals(0, report.requeued());
        assertEquals(OfficialProjectionStates.PROJECTED, store.get("k1").state());
    }
}
