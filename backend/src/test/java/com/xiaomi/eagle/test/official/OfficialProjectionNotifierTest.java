package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.projection.OfficialProjectCodec;
import com.xiaomi.eagle.official.projection.OfficialProjectionNotifier;
import com.xiaomi.eagle.official.projection.OfficialProjectionProperties;
import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 通知派发：占发送资格 → 发送 → 回执 的时序。
 *
 * <p>先占资格再发（同一条任务只有一个实例在发）；先发再写回执（回执存在 ⇒ 消息确实发出）。
 * 发送资格独占 {@code sendClaimId/sendLeaseUntil}，<b>完全不碰 state/claimId</b>；
 * 发送失败只交还发送资格，state 保持不变，下一轮立刻补投——否则 broker 抖一次就会把
 * 文档卡在一个"看起来被认领、其实没人写 ES"的状态里（上轮线上事故）。
 */
class OfficialProjectionNotifierTest {

    private static final long NOW = 1_800_000_000_000L;

    private OfficialProjectionProperties properties;
    private InMemoryOfficialProjectionStore store;
    private RecordingNotifyPort notify;
    private AtomicLong clock;
    private OfficialProjectionNotifier notifier;

    @BeforeEach
    void setUp() {
        properties = new OfficialProjectionProperties();
        properties.setLeaseSeconds(120);
        store = new InMemoryOfficialProjectionStore();
        notify = new RecordingNotifyPort();
        clock = new AtomicLong(NOW);
        notifier = new OfficialProjectionNotifier(properties, store, notify, new OfficialProjectCodec(),
                clock::get);
    }

    @Test
    @DisplayName("扫描 → 占发送资格 → 发送 → 回执：state 仍 PENDING、版本不变、mqMsgId 落库")
    void scanClaimsSendsAndRecordsReceipt() throws Exception {
        store.put(ProjectionFixtures.doc("k1").build());

        assertEquals(1, notifier.scanOnce(10));

        assertEquals(1, notify.sent.size());
        var sent = notify.sent.get(0);
        assertEquals("k1", sent.key());
        var message = new OfficialProjectCodec().decode(sent.body());
        assertEquals("k1:v1", message.taskId());
        assertEquals(1000L, message.version());

        var after = store.get("k1");
        assertEquals(OfficialProjectionStates.PENDING, after.state(),
                "发送不认领投影：state 必须留在 PENDING 等投影器处理");
        assertNull(after.task().claimId(), "通知器不得写投影 claimId（上轮事故的根因）");
        assertNull(after.task().leaseUntil(), "通知器不得写投影租约");
        assertEquals(1000L, after.version(), "回执不得改版本");
        assertEquals("msg-1", after.task().mqMsgId());
        assertNotNull(after.task().dispatchedAt());
        assertNull(after.task().sendClaimId(), "回执落库后发送资格归还");
        assertNull(after.task().sendLeaseUntil());
    }

    @Test
    @DisplayName("发送资格租约内重复扫描不会重复发送")
    void noDuplicateSendWithinLease() {
        store.put(ProjectionFixtures.doc("k1").build());
        assertEquals(1, notifier.scanOnce(10));
        assertEquals(0, notifier.scanOnce(10), "一个租约窗口内不重发（消息已经在 broker 里）");
        assertEquals(1, notify.sent.size());
    }

    @Test
    @DisplayName("窗口过后仍未投影：补发一次（消息丢了也有人兜底），此后按窗口继续")
    void pendingTaskIsRenotifiedAfterLeaseWindow() {
        store.put(ProjectionFixtures.doc("k1").build());
        assertEquals(1, notifier.scanOnce(10));

        clock.addAndGet(130_000L);
        assertEquals(1, notifier.scanOnce(10), "state 仍 PENDING = 还没人投影完，需要再通知一次");
        assertEquals(2, notify.sent.size());
        assertEquals(OfficialProjectionStates.PENDING, store.get("k1").state(),
                "补发同样不得改投影状态");
    }

    @Test
    @DisplayName("发送失败：不写回执、释放发送资格、state 仍 PENDING；无需等租约即可补投")
    void sendFailureKeepsTaskRetryable() {
        store.put(ProjectionFixtures.doc("k1").build());
        notify.fail = true;

        assertEquals(0, notifier.scanOnce(10));
        var afterFail = store.get("k1");
        assertEquals(OfficialProjectionStates.PENDING, afterFail.state(), "broker 故障不得改变投影状态");
        assertNull(afterFail.task().sendClaimId(), "失败要立刻交还发送资格");
        assertNull(afterFail.task().mqMsgId(), "没发出去就不能有回执");
        assertEquals(0, afterFail.task().attempts(), "broker 故障不该抬高 attempts");

        notify.fail = false;
        // 不用等租约过期：释放后下一轮扫描立刻能看到它
        assertEquals(1, notifier.scanOnce(10));
        assertEquals(1, notify.sent.size(), "释放发送资格后必须能立刻重发");
        assertEquals("msg-1", store.get("k1").task().mqMsgId());
    }

    @Test
    @DisplayName("已投影文档不进派发（已无同步义务）")
    void projectedDocIsNotDispatched() {
        store.put(ProjectionFixtures.doc("k1").state(OfficialProjectionStates.PROJECTED).build());
        assertEquals(0, notifier.scanOnce(10), "已投影文档无同步义务，不进派发");
        assertNull(store.get("k1").task().sendClaimId());
    }

    @Test
    @DisplayName("对账/人工派发单条：taskId 已变化时按最新任务派发并说明")
    void dispatchByKeyUsesLatestTask() {
        store.put(ProjectionFixtures.doc("k1").version(2000L).taskId("k1:v2").build());
        var result = notifier.dispatch("k1", "k1:v1", 1000L, "reconcile");

        assertTrue(result.claimed());
        assertTrue(result.sent());
        assertEquals("k1:v2", result.taskId());
        assertEquals(2000L, result.version());
    }

    @Test
    @DisplayName("文档不存在时派发不报错（幂等，返回 notFound 说明）")
    void dispatchMissingKeyIsNoop() {
        var result = notifier.dispatch("nope", "nope:v1", 1L, "reconcile");
        assertEquals(false, result.sent());
        assertEquals(0, notify.sent.size());
    }
}
