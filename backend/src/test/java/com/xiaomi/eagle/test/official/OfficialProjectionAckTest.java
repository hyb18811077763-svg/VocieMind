package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.projection.OfficialEsDocumentMapper;
import com.xiaomi.eagle.official.projection.OfficialIndexProjector;
import com.xiaomi.eagle.official.projection.OfficialProjectionMessageHandler;
import com.xiaomi.eagle.official.projection.OfficialProjectionProperties;
import com.xiaomi.eagle.official.projection.OfficialProjectionReport;
import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import com.xiaomi.eagle.official.projection.OfficialProjectCodec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ACK 契约：<b>每条退出路径都必须能证明"已写 ES"或"义务已在 Mongo"</b>。
 *
 * <p>这是整层唯一不能含糊的地方：ACK 早了会丢数据（消息没了、Mongo 还停在 PENDING 之外的假状态），
 * ACK 晚了会无限重投。所以每个出口都在这里点名。
 */
class OfficialProjectionAckTest {

    private static final long NOW = 1_800_000_000_000L;

    private OfficialProjectionProperties properties;
    private InMemoryOfficialProjectionStore store;
    private FakeOfficialEsSink sink;
    private FakeOfficialCarrier carrier;
    private AtomicLong clock;
    private OfficialIndexProjector projector;
    private OfficialProjectionMessageHandler handler;

    @BeforeEach
    void setUp() {
        properties = new OfficialProjectionProperties();
        properties.setBulkRetryRounds(2);
        properties.setMaxAttempts(6);
        properties.setRetryBackoffSeconds(15);
        store = new InMemoryOfficialProjectionStore();
        sink = new FakeOfficialEsSink();
        carrier = new FakeOfficialCarrier();
        clock = new AtomicLong(NOW);
        projector = new OfficialIndexProjector(properties, store, carrier, sink,
                new OfficialEsDocumentMapper(properties), clock::get);
        handler = new OfficialProjectionMessageHandler(properties, new OfficialProjectCodec(), projector);
    }

    @Test
    @DisplayName("可重试失败但已写退避 → 可以 ACK（义务留在 PENDING）")
    void retryScheduledIsAckable() {
        properties.setBulkRetryRounds(1);
        store.put(ProjectionFixtures.doc("k1").build());
        sink.transientOnce.add(1000L);

        OfficialProjectionReport report = projector.projectKeys(List.of("k1"));

        assertEquals(1, report.count(OfficialProjectionReport.Outcome.RETRY_SCHEDULED));
        assertTrue(report.allSettled());
        var after = store.get("k1");
        assertEquals(OfficialProjectionStates.PENDING, after.state());
        assertTrue(after.task().nextAttemptAt() > NOW, "必须写入未来退避时间");
        assertEquals(1, after.task().attempts());
    }

    @Test
    @DisplayName("ES 不可用（整批 IO 失败）→ 退避保留义务，可以 ACK")
    void esOutageIsAckable() {
        properties.setBulkRetryRounds(1);
        store.put(ProjectionFixtures.doc("k1").build());
        sink.ioFailure = true;

        OfficialProjectionReport report = projector.projectKeys(List.of("k1"));

        assertEquals(1, report.count(OfficialProjectionReport.Outcome.RETRY_SCHEDULED));
        assertTrue(report.allSettled());
        assertEquals(OfficialProjectionStates.PENDING, store.get("k1").state());
    }

    @Test
    @DisplayName("ES 写失败且 Mongo 状态也写不进去 → 禁止 ACK（两头空）")
    void stateWriteLossPreventsAck() {
        properties.setBulkRetryRounds(1);
        store.put(ProjectionFixtures.doc("k1").build());
        sink.transientOnce.add(1000L);
        store.allowWrites(1);   // 只允许第一次写入（claim）成功

        OfficialProjectionReport report = projector.projectKeys(List.of("k1"));

        assertEquals(1, report.count(OfficialProjectionReport.Outcome.STATE_UNRECORDED));
        assertFalse(report.allSettled(), "两头空必须重投");
        assertEquals(OfficialProjectionStates.CLAIMED, store.get("k1").state(), "状态没落，仍停在 CLAIMED");
    }

    @Test
    @DisplayName("别人持有有效租约 → 可以 ACK（不是我的责任）")
    void lockedByOtherIsAckable() {
        store.put(ProjectionFixtures.doc("k1").state(OfficialProjectionStates.CLAIMED)
                .claimId("other").leaseUntil(NOW + 60_000).build());

        OfficialProjectionReport report = projector.projectKeys(List.of("k1"));

        assertEquals(1, report.count(OfficialProjectionReport.Outcome.SKIPPED_LOCKED));
        assertTrue(report.allSettled());
        assertEquals(0, sink.bulkCallsCount, "抢不到就不该写 ES");
    }

    @Test
    @DisplayName("已是 PROJECTED → 可以 ACK 且不重复写")
    void alreadyProjectedIsAckable() {
        store.put(ProjectionFixtures.doc("k1").state(OfficialProjectionStates.PROJECTED).build());

        OfficialProjectionReport report = projector.projectKeys(List.of("k1"));

        assertEquals(1, report.count(OfficialProjectionReport.Outcome.SKIPPED_DONE));
        assertTrue(report.allSettled());
        assertEquals(0, sink.bulkCallsCount);
    }

    @Test
    @DisplayName("文档不存在 → 可以 ACK（上游清理，无义务）")
    void missingDocIsAckable() {
        OfficialProjectionReport report = projector.projectKeys(List.of("nope"));
        assertTrue(report.allSettled());
        assertEquals(1, report.count(OfficialProjectionReport.Outcome.NOT_FOUND));
    }

    @Test
    @DisplayName("毒丸消息（非法 JSON）：跳过并 ACK，不阻塞队列")
    void poisonMessageIsAckedAndSkipped() {
        OfficialProjectionMessageHandler.Result result =
                handler.handleBodies(List.of("not-a-json", "{\"taskId\":\"\",\"officialKey\":\"\"}"));

        assertTrue(result.ack());
        assertEquals(2, result.invalid());
        assertEquals(0, sink.bulkCallsCount);
    }

    @Test
    @DisplayName("空消息列表：直接 ACK（不产生空批）")
    void emptyBatchIsAckable() {
        assertTrue(handler.handleBodies(List.of()).ack());
        assertEquals(0, sink.bulkCallsCount);
    }

    @Test
    @DisplayName("只有 STATE_UNRECORDED 是「不可 ACK」的出口——防止以后新增出口忘记判定")
    void onlyStateUnrecordedIsUnackable() {
        Set<OfficialProjectionReport.Outcome> unackable = EnumSet.noneOf(OfficialProjectionReport.Outcome.class);
        for (OfficialProjectionReport.Outcome outcome : OfficialProjectionReport.Outcome.values()) {
            if (!outcome.obligationSettled()) {
                unackable.add(outcome);
            }
        }
        assertEquals(EnumSet.of(OfficialProjectionReport.Outcome.STATE_UNRECORDED), unackable);
    }

    @Test
    @DisplayName("通知回执不覆盖已消费状态、不回退版本")
    void dispatchReceiptNeverOverwritesConsumedState() {
        store.put(ProjectionFixtures.doc("k1").state(OfficialProjectionStates.PROJECTED).version(1000L).build());

        assertFalse(store.recordDispatch("k1", "k1:v1", 1000L, "msg-9", NOW),
                "已投影后回执必须被拒绝");
        var after = store.get("k1");
        assertEquals(OfficialProjectionStates.PROJECTED, after.state());
        assertEquals(1000L, after.version());
        assertNull(after.task().mqMsgId());
    }

    @Test
    @DisplayName("回执在消费前到达：状态保持 CLAIMED，版本不变")
    void dispatchReceiptKeepsClaimedState() {
        store.put(ProjectionFixtures.doc("k1").state(OfficialProjectionStates.CLAIMED)
                .claimId("A").leaseUntil(NOW + 60_000).build());

        assertTrue(store.recordDispatch("k1", "k1:v1", 1000L, "msg-1", NOW));
        var after = store.get("k1");
        assertEquals(OfficialProjectionStates.CLAIMED, after.state());
        assertEquals(1000L, after.version());
        assertEquals("msg-1", after.task().mqMsgId());
        assertNotNull(after.task().dispatchedAt());
    }
}
