package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.projection.OfficialEsDocumentMapper;
import com.xiaomi.eagle.official.projection.OfficialIndexProjector;
import com.xiaomi.eagle.official.projection.OfficialProjectMessage;
import com.xiaomi.eagle.official.projection.OfficialProjectCodec;
import com.xiaomi.eagle.official.projection.OfficialProjectionMessageHandler;
import com.xiaomi.eagle.official.projection.OfficialProjectionProperties;
import com.xiaomi.eagle.official.projection.OfficialProjectionReport;
import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import com.xiaomi.eagle.official.projection.OfficialProjectionTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 投影主链路：乱序、合并、部分失败、409 核实、永久失败、月度分区。
 *
 * <p>全部断言落在"生产策略代码"上（{@link OfficialIndexProjector} + {@link OfficialProjectionMessageHandler}），
 * ES/Mongo/载体都是内存替身，但替身模拟的是真实语义（external 严格版本、CAS、载体 id 单调）。
 */
class OfficialProjectionProjectTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final String SANDBOX_PREFIX = "eagle-mvp-reviews-official-v2-sandbox";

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
        properties.setLeaseSeconds(120);
        properties.setSandbox(true);

        store = new InMemoryOfficialProjectionStore();
        sink = new FakeOfficialEsSink();
        carrier = new FakeOfficialCarrier();
        clock = new AtomicLong(NOW);

        projector = new OfficialIndexProjector(properties, store, carrier, sink,
                new OfficialEsDocumentMapper(properties), clock::get);
        handler = new OfficialProjectionMessageHandler(properties, new OfficialProjectCodec(), projector);
    }

    private String message(String key, String taskId, long version) {
        return new OfficialProjectCodec().encode(new OfficialProjectMessage(taskId, key,
                "ds:美妆:official", version, 1, "claim-x", "scan", "2026-11-25T09:00:00"));
    }

    @Test
    @DisplayName("通知乱序：消息版本低但 Mongo 已更新 → 投影的是 Mongo 新版本")
    void lowerVersionNotificationProjectsMongoNewest() {
        store.put(ProjectionFixtures.doc("off:douyin:c1")
                .taskId("off:douyin:c1:v3").version(3000L).payloadHash("hash-v3").build());

        OfficialProjectionMessageHandler.Result result = handler.handleBodies(List.of(
                message("off:douyin:c1", "off:douyin:c1:v2", 2000L)));

        assertTrue(result.ack(), "ACK 必须发生");
        assertEquals(1, sink.submitted.size());
        assertEquals(3000L, sink.submitted.get(0).version(), "写的是 Mongo 的 v3000，不是消息里的 v2000");
        assertEquals("hash-v3", sink.submitted.get(0).digest());
        OfficialProjectionTask after = store.get("off:douyin:c1");
        assertEquals(OfficialProjectionStates.PROJECTED, after.state());
        assertEquals(3000L, after.task().esVersion().longValue());
    }

    @Test
    @DisplayName("同一 commentKey 多条通知（乱序重复）合并成一次 Bulk")
    void duplicateNotificationsForSameKeyAreMerged() {
        store.put(ProjectionFixtures.doc("off:douyin:c1").version(3001L).taskId("off:douyin:c1:v3001").build());

        OfficialProjectionMessageHandler.Result result = handler.handleBodies(List.of(
                message("off:douyin:c1", "off:douyin:c1:v3001", 3001L),
                message("off:douyin:c1", "off:douyin:c1:v2999", 2999L),
                message("off:douyin:c1", "off:douyin:c1:v3000", 3000L)));

        assertEquals(3, result.received());
        assertEquals(2, result.merged(), "三条通知只应剩一个 key");
        assertEquals(1, sink.bulkCallsCount, "只发一次 _bulk");
        assertEquals(1, sink.submitted.size());
    }

    @Test
    @DisplayName("Bulk 部分失败：只重试失败项，成功项不重写")
    void partialBulkFailureRetriesOnlyFailedItems() {
        store.put(ProjectionFixtures.doc("k1").build());
        store.put(ProjectionFixtures.doc("k2").build());
        store.put(ProjectionFixtures.doc("k3").build());
        // 载体按入参顺序分配 1000/1001/1002；让中间那条第一次 503
        sink.transientOnce.add(1001L);

        OfficialProjectionReport report = projector.projectKeys(List.of("k1", "k2", "k3"));

        assertEquals(2, sink.bulkCalls.size(), "两轮：整批 + 仅失败项");
        assertEquals(List.of(1000L, 1001L, 1002L), sink.bulkCalls.get(0));
        assertEquals(List.of(1001L), sink.bulkCalls.get(1), "第二轮只能重试失败的那一条");
        assertTrue(report.allSettled());
        assertEquals(3, report.count(OfficialProjectionReport.Outcome.PROJECTED));
        assertEquals(OfficialProjectionStates.PROJECTED, store.get("k2").state());
    }

    @Test
    @DisplayName("409 且同版同摘要：算成功（重复投递的正常路径）")
    void conflictWithSameVersionAndDigestIsSuccess() {
        store.put(ProjectionFixtures.doc("k1").payloadHash("hash-1").build());
        sink.seed(1000L, 1000L, "hash-1", SANDBOX_PREFIX + "-202611");

        OfficialProjectionReport report = projector.projectKeys(List.of("k1"));

        assertEquals(1, report.count(OfficialProjectionReport.Outcome.STALE_ACCEPTED));
        assertEquals(1, sink.existingCalls, "409 必须核实，不能盲判");
        OfficialProjectionTask after = store.get("k1");
        assertEquals(OfficialProjectionStates.PROJECTED, after.state());
        assertTrue(after.task().stale(), "同版重复写入应标记 stale");
        assertEquals("hash-1", sink.stored.get(1000L).digest(), "不得覆盖已有内容");
    }

    @Test
    @DisplayName("409 但同版异内容：隔离，绝不覆盖别人的文档")
    void conflictWithDifferentContentIsQuarantined() {
        store.put(ProjectionFixtures.doc("k1").payloadHash("hash-mine").build());
        sink.seed(1000L, 1000L, "hash-theirs", SANDBOX_PREFIX + "-202611");

        OfficialProjectionReport report = projector.projectKeys(List.of("k1"));

        assertEquals(1, report.count(OfficialProjectionReport.Outcome.QUARANTINED));
        assertEquals(OfficialProjectionStates.QUARANTINED, store.get("k1").state());
        assertEquals("hash-theirs", sink.stored.get(1000L).digest(), "ES 内容保持不变");
        assertTrue(report.allSettled(), "隔离也是保留义务：ACK 后由人工确认");
    }

    @Test
    @DisplayName("400 mapping 缺字段：落 FAILED（不可重试），义务保留")
    void permanentMappingErrorFailsButKeepsObligation() {
        store.put(ProjectionFixtures.doc("k1").build());
        sink.permanentError.put(1000L, "strict_dynamic_mapping_exception");

        OfficialProjectionReport report = projector.projectKeys(List.of("k1"));

        assertEquals(1, report.count(OfficialProjectionReport.Outcome.FAILED_RETAINED));
        OfficialProjectionTask after = store.get("k1");
        assertEquals(OfficialProjectionStates.FAILED, after.state());
        assertFalse(after.task().retryable(), "mapping 错误重投无用，必须标永久");
        assertEquals(1, sink.bulkCallsCount, "永久失败不应被同轮重复重试");
        assertTrue(report.allSettled());
    }

    @Test
    @DisplayName("月度索引按 publishTime 的 Asia/Shanghai 落分区（跨月一次 Bulk 也正确）")
    void monthlyIndexFollowsShanghaiPublishTime() {
        store.put(ProjectionFixtures.doc("k-nov").publishTime("2026-11-30 23:30:00").bizDate("2026-11-30").build());
        store.put(ProjectionFixtures.doc("k-dec").publishTime("2026-12-01 00:30:00").bizDate("2026-12-01").build());

        projector.projectKeys(List.of("k-nov", "k-dec"));

        List<String> indices = sink.submitted.stream().map(d -> d.index()).sorted().toList();
        assertEquals(List.of(SANDBOX_PREFIX + "-202611", SANDBOX_PREFIX + "-202612"), indices);
        assertTrue(sink.ensuredIndices.containsAll(indices), "写前必须确保索引存在");
        assertTrue(indices.stream().noneMatch(i -> i.startsWith("eagle-mvp-reviews-v1")),
                "绝不能写入旧 v1 索引");
    }

    @Test
    @DisplayName("沙箱默认 true：官方数据落隔离索引，不碰正式索引")
    void sandboxIsDefault() {
        OfficialProjectionProperties defaults = new OfficialProjectionProperties();
        assertTrue(defaults.isSandbox());
        assertEquals("eagle-mvp-reviews-official-v2-sandbox", defaults.effectiveIndexPrefix());
        assertEquals("eagle-mvp-reviews-official-sandbox", defaults.effectiveReadAlias());
    }

    @Test
    @DisplayName("载体冲突（同号属于其他引擎）：隔离而不是重试")
    void carrierConflictIsQuarantined() {
        store.put(ProjectionFixtures.doc("k1").build());
        carrier.conflict("k1");

        OfficialProjectionReport report = projector.projectKeys(List.of("k1"));

        assertEquals(1, report.count(OfficialProjectionReport.Outcome.QUARANTINED));
        assertEquals(OfficialProjectionStates.QUARANTINED, store.get("k1").state());
        assertEquals(0, sink.bulkCallsCount, "冲突时不能写 ES");
        assertNotNull(report.claimId());
    }

    @Test
    @DisplayName("409 但文档已被删（墓碑版本更高）：bump 一版重写并记为已投影")
    void conflictOnDeletedDocBumpsVersionAndProjects() {
        store.put(ProjectionFixtures.doc("k1").payloadHash("hash-1").build());
        sink.conflictOnceWithoutDoc.add(1000L);

        OfficialProjectionReport report = projector.projectKeys(List.of("k1"));

        assertEquals(1, report.count(OfficialProjectionReport.Outcome.PROJECTED));
        OfficialProjectionTask after = store.get("k1");
        assertEquals(OfficialProjectionStates.PROJECTED, after.state());
        assertTrue(sink.stored.containsKey(1000L), "bump 后必须真的写进 ES");
        assertEquals(after.task().esVersion(), sink.stored.get(1000L).version(), "记录的实际版本要与 ES 一致");
        assertEquals("hash-1", sink.stored.get(1000L).digest());
    }
}
