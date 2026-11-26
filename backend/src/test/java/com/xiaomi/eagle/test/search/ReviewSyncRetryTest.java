package com.xiaomi.eagle.test.search;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.ReviewOutboxRepository;
import com.xiaomi.eagle.repository.ReviewSyncStateRepository;
import com.xiaomi.eagle.search.es.EsProperties;
import com.xiaomi.eagle.search.es.ReviewDocument;
import com.xiaomi.eagle.search.es.ReviewDocumentMapper;
import com.xiaomi.eagle.search.es.ReviewIndexGateway;
import com.xiaomi.eagle.search.sync.ReviewOutbox;
import com.xiaomi.eagle.search.sync.ReviewSyncService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

/**
 * 同步账本：失败要重试而不是丢事件，耗尽要留痕，重放能把失败项捞回来。
 */
class ReviewSyncRetryTest {

    private final ReviewOutboxRepository outboxRepository = mock(ReviewOutboxRepository.class);
    private final ReviewSyncStateRepository stateRepository = mock(ReviewSyncStateRepository.class);
    private final CommentRepository commentRepository = mock(CommentRepository.class);
    private final ReviewDocumentMapper mapper = mock(ReviewDocumentMapper.class);
    private final ReviewIndexGateway gateway = mock(ReviewIndexGateway.class);
    private final TransactionTemplate transactionTemplate = mock(TransactionTemplate.class);
    private final EsProperties properties = new EsProperties();
    private ReviewSyncService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        properties.setEnabled(true);
        properties.setSyncMaxAttempts(2);
        properties.setSyncRetryDelaySeconds(10);
        ObjectProvider<ReviewIndexGateway> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(gateway);
        when(mapper.nextVersion()).thenReturn(1000L);
        when(mapper.toDocument(any(Comment.class), any(), anyLong())).thenAnswer(invocation -> {
            Comment comment = invocation.getArgument(0);
            return new ReviewDocument(comment.getId(), comment.getPlatformCommentId(), "ds:美妆:demo",
                    "美妆", true, comment.getSku(), null, null, null, null, null, "demo", -1, "差评", 1,
                    comment.getPublishTime(), null, comment.getContent(), false, false,
                    invocation.getArgument(2), List.of());
        });
        // 事务模板直接执行回调：本测试只关心记账结果
        doAnswer(invocation -> {
            java.util.function.Consumer<Object> callback = invocation.getArgument(0);
            callback.accept(null);
            return null;
        }).when(transactionTemplate).executeWithoutResult(any());
        ObjectProvider<com.xiaomi.eagle.service.BeautyDemoDatasetService> datasets = mock(ObjectProvider.class);
        when(datasets.getIfAvailable()).thenReturn(null);
        ObjectProvider<com.xiaomi.eagle.search.es.EsReviewSearchPort> esPorts = mock(ObjectProvider.class);
        when(esPorts.getIfAvailable()).thenReturn(null);
        service = new ReviewSyncService(outboxRepository, stateRepository, commentRepository, mapper,
                properties, mock(com.xiaomi.eagle.repository.ReviewImportBatchRepository.class), datasets,
                mock(com.xiaomi.eagle.repository.ReviewIndexCoverageRepository.class), esPorts,
                provider, transactionTemplate);
    }

    @Test
    void failedBulkKeepsEventPendingWithBackoff() throws IOException {
        ReviewOutbox row = new ReviewOutbox();
        row.setId(1L);
        row.setCommentId(7L);
        row.setAction(ReviewOutbox.UPSERT);
        row.setDocVersion(1000L);
        when(outboxRepository.findDispatchable(any(), any())).thenReturn(List.of(row));
        Comment comment = new Comment();
        comment.setId(7L);
        comment.setContent("包装破损");
        when(commentRepository.findAllById(any())).thenReturn(List.of(comment));
        when(gateway.bulkUpsert(anyList())).thenThrow(new IOException("bulk 超时"));

        var result = service.flushOnce(10);

        assertEquals(1, result.get("failed"));
        ArgumentCaptor<List<ReviewOutbox>> captor = ArgumentCaptor.forClass(List.class);
        verify(outboxRepository).saveAll(captor.capture());
        ReviewOutbox saved = captor.getValue().get(0);
        assertEquals(1, saved.getAttempts());
        assertEquals(ReviewOutbox.PENDING, saved.getStatus(), "未到上限必须留在待同步");
        assertNotNull(saved.getNextAttemptAt(), "失败要有退避时间");
        assertTrue(saved.getLastError().contains("bulk 超时"));
    }

    @Test
    void exhaustingAttemptsMarksFailedAndReplayRequeues() throws IOException {
        ReviewOutbox row = new ReviewOutbox();
        row.setId(2L);
        row.setCommentId(8L);
        row.setAction(ReviewOutbox.UPSERT);
        row.setDocVersion(1000L);
        row.setAttempts(1);
        when(outboxRepository.findDispatchable(any(), any())).thenReturn(List.of(row));
        when(commentRepository.findAllById(any())).thenReturn(List.of());
        when(gateway.bulkUpsert(anyList())).thenReturn(
                new ReviewIndexGateway.BulkResult(0, 1, 0, List.of("8 -> 400 bad_request"), 5));

        var result = service.flushOnce(10);
        assertEquals(1, result.get("failed"));

        ArgumentCaptor<List<ReviewOutbox>> captor = ArgumentCaptor.forClass(List.class);
        verify(outboxRepository).saveAll(captor.capture());
        assertEquals(ReviewOutbox.FAILED, captor.getValue().get(0).getStatus());

        when(outboxRepository.findTop200ByStatusOrderByIdAsc(ReviewOutbox.FAILED))
                .thenReturn(List.of(captor.getValue().get(0)));
        assertEquals(1, service.replayFailed());
        verify(outboxRepository, times(2)).saveAll(anyList());
    }

    @Test
    void successfulBulkMarksDoneAndCountsStaleAsIndexed() throws IOException {
        ReviewOutbox row = new ReviewOutbox();
        row.setId(3L);
        row.setCommentId(9L);
        row.setAction(ReviewOutbox.UPSERT);
        row.setDocVersion(1000L);
        when(outboxRepository.findDispatchable(any(), any())).thenReturn(List.of(row));
        Comment comment = new Comment();
        comment.setId(9L);
        comment.setContent("漏液");
        when(commentRepository.findAllById(any())).thenReturn(List.of(comment));
        // stale=1：迟到的旧版本被 ES 拒绝，也算这次事件处理完了
        when(gateway.bulkUpsert(anyList())).thenReturn(new ReviewIndexGateway.BulkResult(0, 0, 1, List.of(), 3));

        var result = service.flushOnce(10);
        assertEquals(1, result.get("indexed"));
        assertEquals(0, result.get("failed"));

        ArgumentCaptor<List<ReviewOutbox>> captor = ArgumentCaptor.forClass(List.class);
        verify(outboxRepository).saveAll(captor.capture());
        assertEquals(ReviewOutbox.DONE, captor.getValue().get(0).getStatus());
    }
}
