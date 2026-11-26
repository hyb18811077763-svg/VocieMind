package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.projection.OfficialEsDocumentMapper;
import com.xiaomi.eagle.official.projection.OfficialIndexProjector;
import com.xiaomi.eagle.official.projection.OfficialProjectionProperties;
import com.xiaomi.eagle.official.projection.OfficialProjectionReport;
import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import com.xiaomi.eagle.official.projection.OfficialProjectionStore;
import com.xiaomi.eagle.official.projection.OfficialProjectionTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 发送租约 / 投影租约彻底分离。
 *
 * <p>上一轮的线上事故：通知器为了"一条消息只发一次"把文档写成 {@code PROJ_CLAIMED + claimId=off-notifier-*}，
 * 但它并不写 ES；投影器只能靠"能接管 off-notifier-* 租约"这条兜底才不丢消息。兜底一旦失效
 * （租约被当成有效占用），消息到了却写不进 ES，两条任务永远卡在 PROJ_CLAIMED（ES 404）。
 *
 * <p>拆开之后两套 CAS 各管各的字段：发送只动 {@code sendClaimId/sendLeaseUntil/sendVersion/sendToken}，
 * 投影只动 {@code state/claimId/leaseUntil}。本用例逐条钉住"互不误伤"这件事。
 */
class OfficialProjectionDualLeaseTest {

    private static final String KEY = "off:douyin:c1";
    private static final long NOW = 1_800_000_000_000L;
    private static final long V1 = 1000L;

    private OfficialProjectionProperties properties;
    private InMemoryOfficialProjectionStore store;
    private FakeOfficialEsSink sink;
    private FakeOfficialCarrier carrier;
    private AtomicLong clock;
    private OfficialIndexProjector projector;

    @BeforeEach
    void setUp() {
        properties = new OfficialProjectionProperties();
        properties.setMaxAttempts(6);
        properties.setBulkRetryRounds(2);
        store = new InMemoryOfficialProjectionStore();
        sink = new FakeOfficialEsSink();
        carrier = new FakeOfficialCarrier();
        clock = new AtomicLong(NOW);
        projector = new OfficialIndexProjector(properties, store, carrier, sink,
                new OfficialEsDocumentMapper(properties), clock::get);
    }

    @Test
    @DisplayName("发送只占发送资格：state 仍 PENDING、claimId/leaseUntil 一个字都没动")
    void dispatchClaimLeavesProjectionStateUntouched() {
        store.put(ProjectionFixtures.doc(KEY).build());

        assertTrue(store.claimDispatch(KEY, KEY + ":v1", V1, "send-A", NOW + 120_000, NOW));

        OfficialProjectionTask after = store.get(KEY);
        assertEquals(OfficialProjectionStates.PENDING, after.state(), "发送资格不是投影资格，state 必须还是 PENDING");
        assertNull(after.task().claimId(), "通知器不得再写 claimId（这正是上轮事故的根因）");
        assertNull(after.task().leaseUntil(), "通知器不得再写投影租约");
        assertEquals("send-A", after.task().sendClaimId());
        assertEquals("send-A", after.task().sendToken());
        assertEquals(V1, after.task().sendVersion().longValue());
        assertEquals(NOW + 120_000, after.task().sendLeaseUntil().longValue());
    }

    @Test
    @DisplayName("发送中投影可独立认领并投影成功；旧发送回执随后到达也不得把状态改回已认领")
    void projectionRunsUnderActiveSendLeaseAndLateReceiptKeepsProjected() {
        store.put(ProjectionFixtures.doc(KEY).build());
        assertTrue(store.claimDispatch(KEY, KEY + ":v1", V1, "send-A", NOW + 120_000, NOW));

        // 投影器完全不必等发送租约：它看的是 state/claimId 这套字段
        OfficialProjectionReport report = projector.projectKeys(List.of(KEY));

        assertEquals(1, report.count(OfficialProjectionReport.Outcome.PROJECTED),
                "发送资格占用中不应妨碍投影: " + report.items());
        assertTrue(sink.bulkCallsCount > 0, "必须真的写了 ES");
        assertEquals(OfficialProjectionStates.PROJECTED, store.get(KEY).state());

        // 旧发送回执到达（消息确实发出去了），只能落回执字段
        assertTrue(store.markDispatched(KEY, KEY + ":v1", V1, "send-A", "msg-1", NOW + 500),
                "版本没变、令牌对得上，回执照常落库");

        OfficialProjectionTask after = store.get(KEY);
        assertEquals(OfficialProjectionStates.PROJECTED, after.state(), "回执绝不能把已投影状态打回 PROJ_CLAIMED");
        assertNull(after.task().claimId(), "投影租约已清，回执不得重新写 claimId");
        assertEquals("msg-1", after.task().mqMsgId());
        assertNotNull(after.task().dispatchedAt());
        assertNull(after.task().sendClaimId(), "回执落库后发送资格必须归还");
        assertNull(after.task().sendLeaseUntil());
    }

    @Test
    @DisplayName("旧版本回执（version 已推进）写不进任何字段")
    void staleVersionReceiptWritesNothing() {
        store.put(ProjectionFixtures.doc(KEY).build());
        assertTrue(store.claimDispatch(KEY, KEY + ":v1", V1, "send-A", NOW + 120_000, NOW));

        // 期间上游改判：文档升到 v2
        store.put(ProjectionFixtures.doc(KEY).version(2000L).taskId(KEY + ":v2").build());

        assertFalse(store.markDispatched(KEY, KEY + ":v1", V1, "send-A", "msg-1", NOW + 500),
                "旧版本回执不得写新版本");

        OfficialProjectionTask after = store.get(KEY);
        assertEquals(2000L, after.version());
        assertEquals(KEY + ":v2", after.taskId());
        assertNull(after.task().mqMsgId(), "一个字段都不能写");
        assertNull(after.task().dispatchedAt());
        assertNull(after.task().sendClaimId());
        assertEquals(OfficialProjectionStates.PENDING, after.state());
    }

    @Test
    @DisplayName("发送租约过期后另一个发送者可重新占用；未过期时拒绝")
    void expiredSendLeaseCanBeRepossessed() {
        store.put(ProjectionFixtures.doc(KEY).build());
        assertTrue(store.claimDispatch(KEY, KEY + ":v1", V1, "send-A", NOW + 10_000, NOW));

        assertFalse(store.claimDispatch(KEY, KEY + ":v1", V1, "send-B", NOW + 50_000, NOW + 1000),
                "租约有效期内别人不能抢（一条任务只发一次）");
        assertEquals("send-A", store.get(KEY).task().sendClaimId());

        assertTrue(store.claimDispatch(KEY, KEY + ":v1", V1, "send-B", NOW + 120_000, NOW + 20_000),
                "租约过期即视为发送者已死，允许补投");
        assertEquals("send-B", store.get(KEY).task().sendClaimId());
        assertEquals(NOW + 120_000, store.get(KEY).task().sendLeaseUntil().longValue());

        // A 的迟到回执不能顶替 B
        assertFalse(store.markDispatched(KEY, KEY + ":v1", V1, "send-A", "msg-a", NOW + 30_000));
        assertNull(store.get(KEY).task().mqMsgId());
    }

    @Test
    @DisplayName("已投影文档不会被执行发送者重新占用（已无同步义务）")
    void projectedDocIsNotRepossessedBySender() {
        store.put(ProjectionFixtures.doc(KEY).state(OfficialProjectionStates.PROJECTED).build());

        assertFalse(store.claimDispatch(KEY, KEY + ":v1", V1, "send-A", NOW + 120_000, NOW));
        OfficialProjectionTask after = store.get(KEY);
        assertEquals(OfficialProjectionStates.PROJECTED, after.state());
        assertNull(after.task().sendClaimId());
        assertNull(after.task().sendLeaseUntil());
    }

    @Test
    @DisplayName("隔离文档同样不再发送（避免自动覆盖另一个写入者的内容）")
    void quarantinedDocIsNotDispatched() {
        store.put(ProjectionFixtures.doc(KEY).state(OfficialProjectionStates.QUARANTINED).build());
        assertFalse(store.claimDispatch(KEY, KEY + ":v1", V1, "send-A", NOW + 120_000, NOW));
    }

    @Test
    @DisplayName("同一发送令牌重入是幂等的；不同版本不得占发送资格")
    void sameTokenReentryIsIdempotentAndVersionMustMatch() {
        store.put(ProjectionFixtures.doc(KEY).build());
        assertTrue(store.claimDispatch(KEY, KEY + ":v1", V1, "send-A", NOW + 10_000, NOW));
        assertTrue(store.claimDispatch(KEY, KEY + ":v1", V1, "send-A", NOW + 30_000, NOW + 1000),
                "同一令牌续租不该被自己的租约挡住");
        assertEquals(NOW + 30_000, store.get(KEY).task().sendLeaseUntil().longValue());

        assertFalse(store.claimDispatch(KEY, KEY + ":v1", 2000L, "send-B", NOW + 60_000, NOW + 2000),
                "版本不匹配不得发（否则会把旧内容当成新版本发出去）");
        assertEquals("send-A", store.get(KEY).task().sendClaimId());
    }

    @Test
    @DisplayName("发送失败释放资格：只清发送字段、state 不变，下一轮立刻可重发")
    void releaseDispatchKeepsStateAndAllowsImmediateResend() {
        store.put(ProjectionFixtures.doc(KEY).build());
        assertTrue(store.claimDispatch(KEY, KEY + ":v1", V1, "send-A", NOW + 120_000, NOW));

        assertTrue(store.releaseDispatch(KEY, KEY + ":v1", V1, "send-A", NOW + 10));
        OfficialProjectionTask after = store.get(KEY);
        assertEquals(OfficialProjectionStates.PENDING, after.state(), "state 不能因为发送失败而变化");
        assertNull(after.task().sendClaimId());
        assertNull(after.task().sendLeaseUntil());
        assertNull(after.task().mqMsgId(), "没发出去就不该有回执");

        assertTrue(store.claimDispatch(KEY, KEY + ":v1", V1, "send-B", NOW + 120_000, NOW + 20),
                "释放后立即可被（同一或另一个）发送者重发，不必等租约过期");

        assertFalse(store.releaseDispatch(KEY, KEY + ":v1", V1, "send-A", NOW + 30),
                "换手之后旧令牌不能再释放别人的资格");
    }
}
