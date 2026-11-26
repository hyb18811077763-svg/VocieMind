package com.xiaomi.eagle.test.nlp;

import com.xiaomi.eagle.nlp.NlpProperties;
import com.xiaomi.eagle.nlp.NlpPublishService;
import com.xiaomi.eagle.nlp.NlpTask;
import com.xiaomi.eagle.official.OfficialNlpDtos;
import com.xiaomi.eagle.official.OfficialNlpIngestService;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.search.sync.ReviewSyncService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 发布路由：正式评论只能走正式通道（与 open-api 同一接收逻辑）。
 *
 * <p>这条如果退化，正式评论会重新走旧的「直接写 comment + ReviewSyncService」，
 * 与官方通道抢同一个 ES 文档：两边都报成功、内容互相覆盖，事后无法判定谁对。
 */
class NlpPublishRoutingTest {

    private NlpProperties properties;
    private CommentRepository comments;
    private ObjectProvider<ReviewSyncService> syncProvider;
    private ObjectProvider<OfficialNlpIngestService> officialProvider;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        properties = new NlpProperties();
        comments = mock(CommentRepository.class);
        syncProvider = mock(ObjectProvider.class);
        officialProvider = mock(ObjectProvider.class);
    }

    @Test
    @DisplayName("正式通道未启用：拒绝发布，绝不退回旧导入写入")
    void officialChannelDisabledIsRejected() {
        when(officialProvider.getIfAvailable()).thenReturn(null);
        NlpPublishService service = new NlpPublishService(properties, comments, syncProvider, officialProvider);

        NlpPublishService.PublishUnavailable e = assertThrows(NlpPublishService.PublishUnavailable.class,
                () -> service.publish(task("PROD")));
        assertTrue(e.getMessage().contains("正式通道未启用"), e.getMessage());
        verify(officialProvider).getIfAvailable();
        verify(syncProvider, never()).getIfAvailable();
    }

    @Test
    @DisplayName("正式发布：请求带 SKU/原发布时间/评论身份/标签，成功记官方文档键")
    void officialPublishCarriesGovernedFields() {
        OfficialNlpIngestService ingest = mock(OfficialNlpIngestService.class);
        when(officialProvider.getIfAvailable()).thenReturn(ingest);
        when(ingest.ingest(any())).thenReturn(result(
                new OfficialNlpDtos.ItemResult(0, "c-1", "off:ds:美妆:official:abc", "off:ds:美妆:official:abc:v2",
                        2, OfficialNlpIngestService.OUTCOME_OK, "新建 v2")));

        NlpTask task = task("PROD");
        NlpPublishService service = new NlpPublishService(properties, comments, syncProvider, officialProvider);
        String key = service.publish(task);

        assertEquals("off:ds:美妆:official:abc", key);
        assertEquals("off:ds:美妆:official:abc", task.getMongoDocId());
        assertEquals("QUEUED", task.getPublishStatus());

        ArgumentCaptor<OfficialNlpDtos.BatchRequest> captor =
                ArgumentCaptor.forClass(OfficialNlpDtos.BatchRequest.class);
        verify(ingest).ingest(captor.capture());
        OfficialNlpDtos.Item item = captor.getValue().results().get(0);
        assertEquals("7002", item.sku(), "SKU 必须从治理结果传下来，不能丢");
        assertEquals("2026-11-24 20:20:03", item.publishTime());
        assertEquals("nlp:HTTP:c-1", item.platformCommentId());
        assertEquals(-1, item.sentiment());
        assertEquals("差评", item.sentimentLabel());
        assertEquals(1, item.tags().size());
        assertEquals("做工质感", item.tags().get(0).name());
        assertEquals(2, captor.getValue().resultVersion());
    }

    @Test
    @DisplayName("同版异内容冲突：抛可重试异常，不落库、不返回成功")
    void conflictIsRetryable() {
        OfficialNlpIngestService ingest = mock(OfficialNlpIngestService.class);
        when(officialProvider.getIfAvailable()).thenReturn(ingest);
        when(ingest.ingest(any())).thenReturn(result(new OfficialNlpDtos.ItemResult(0, "c-1", "k", "t",
                2, OfficialNlpIngestService.OUTCOME_CONFLICT, "同版异内容")));
        NlpPublishService service = new NlpPublishService(properties, comments, syncProvider, officialProvider);

        NlpTask task = task("PROD");
        assertThrows(NlpPublishService.PublishUnavailable.class, () -> service.publish(task));
        assertNull(task.getPublishedVersion(), "冲突时不能把版本记成已发布");
    }

    @Test
    @DisplayName("未知情感：按 UNKNOWN 交上去，sentiment 保持 null，不伪装成中评")
    void unknownSentimentStaysUnknown() {
        OfficialNlpIngestService ingest = mock(OfficialNlpIngestService.class);
        when(officialProvider.getIfAvailable()).thenReturn(ingest);
        when(ingest.ingest(any())).thenReturn(result(new OfficialNlpDtos.ItemResult(0, "c-1", "k", "t",
                1, OfficialNlpIngestService.OUTCOME_OK, "新建 v1")));
        NlpTask task = task("PROD");
        task.setBaiduSentiment(null);

        new NlpPublishService(properties, comments, syncProvider, officialProvider).publish(task);

        ArgumentCaptor<OfficialNlpDtos.BatchRequest> captor =
                ArgumentCaptor.forClass(OfficialNlpDtos.BatchRequest.class);
        verify(ingest).ingest(captor.capture());
        assertNull(captor.getValue().results().get(0).sentiment());
        assertEquals("UNKNOWN", captor.getValue().results().get(0).sentimentLabel());
    }

    @Test
    @DisplayName("TEST 来源仍走隔离旧路径，不进正式通道")
    void testKindDoesNotUseOfficialChannel() {
        OfficialNlpIngestService ingest = mock(OfficialNlpIngestService.class);
        when(officialProvider.getIfAvailable()).thenReturn(ingest);
        NlpPublishService service = new NlpPublishService(properties, comments, syncProvider, officialProvider);

        // 未配置 Mongo → 旧路径立刻报不可用；若误走正式通道会返回成功或抛别的信息
        NlpPublishService.PublishUnavailable e = assertThrows(NlpPublishService.PublishUnavailable.class,
                () -> service.publish(task("TEST")));
        assertTrue(e.getMessage().contains("MongoDB 未配置"), e.getMessage());
        verify(ingest, never()).ingest(any());
    }

    @Test
    @DisplayName("真实调度保存的逗号标签必须完整发布，不能因不是 JSON 被清空")
    void commaSeparatedGateTagsArePreserved() {
        OfficialNlpIngestService ingest = mock(OfficialNlpIngestService.class);
        when(officialProvider.getIfAvailable()).thenReturn(ingest);
        when(ingest.ingest(any())).thenReturn(result(new OfficialNlpDtos.ItemResult(0, "c-1", "k", "t",
                2, OfficialNlpIngestService.OUTCOME_OK, "新建 v2")));
        NlpTask task = task("PROD");
        task.setTags("包装保护,客服服务");
        new NlpPublishService(properties, comments, syncProvider, officialProvider).publish(task);
        var captor = ArgumentCaptor.forClass(OfficialNlpDtos.BatchRequest.class);
        verify(ingest).ingest(captor.capture());
        var tags = captor.getValue().results().get(0).tags();
        assertEquals(2, tags.size());
        assertEquals("包装保护", tags.get(0).name());
        assertEquals("NEGATIVE", tags.get(0).polarity());
        assertEquals("销售服务/物流配送/包装保护", tags.get(0).path());
    }

    private OfficialNlpDtos.IngestResult result(OfficialNlpDtos.ItemResult item) {
        return new OfficialNlpDtos.IngestResult("b-1", "ds:美妆:official", "DONE", 1, 1, 0, 0, 0, 0, 0, 1,
                List.of(), List.of(item));
    }

    private NlpTask task(String kind) {
        NlpTask task = new NlpTask();
        task.setTaskKey("tk-1");
        task.setSource("HTTP");
        task.setSourceCommentId("c-1");
        task.setSourceKind(kind);
        task.setGovVersion(12);
        task.setResultVersion(2);
        task.setSku("7002");
        task.setContent("屏幕有划痕，客服不回");
        task.setPublishTime("2026-11-24 20:20:03");
        task.setScore(1);
        task.setBaiduSentiment("差评");
        task.setTags("[{\"name\":\"做工质感\",\"level\":3,\"polarity\":\"negative\",\"path\":\"外观/做工/做工质感\"}]");
        return task;
    }
}
