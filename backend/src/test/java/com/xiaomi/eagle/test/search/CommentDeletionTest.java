package com.xiaomi.eagle.test.search;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.ReviewImportBatch;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.CommentTagRepository;
import com.xiaomi.eagle.repository.ReviewImportBatchRepository;
import com.xiaomi.eagle.search.sync.ReviewSyncService;
import com.xiaomi.eagle.service.CommentDeletionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 业务删除必须同时产生索引 tombstone：只删库会让搜索和聚合继续返回已删除评论。
 * 事件与删档在同一事务里写，回滚时两者一起消失。
 */
class CommentDeletionTest {

    private CommentRepository comments;
    private CommentTagRepository tags;
    private ReviewImportBatchRepository batches;
    private ReviewSyncService sync;
    private CommentDeletionService service;

    @BeforeEach
    void setUp() {
        comments = mock(CommentRepository.class);
        tags = mock(CommentTagRepository.class);
        batches = mock(ReviewImportBatchRepository.class);
        sync = mock(ReviewSyncService.class);
        service = new CommentDeletionService(comments, tags, batches, sync);
    }

    @Test
    void deleteOneWritesTombstoneInSameCall() {
        Comment comment = comment(42L, "ds:美妆:demo", LocalDateTime.of(2026, 11, 13, 9, 30));
        when(comments.findById(42L)).thenReturn(Optional.of(comment));
        when(sync.resolveDatasetKey(comment, null)).thenReturn("ds:美妆:demo");

        Map<String, Object> result = service.deleteOne(42L);

        InOrder order = inOrder(tags, comments, sync);
        order.verify(tags).deleteByCommentId(42L);
        order.verify(comments).delete(comment);
        order.verify(sync).recordDelete(42L, "ds:美妆:demo", LocalDate.of(2026, 11, 13));
        assertEquals(42L, result.get("commentId"));
        assertEquals("2026-11-13", result.get("bizDate"));
    }

    @Test
    void deleteBatchWritesOneEventPerComment() {
        Comment first = comment(1L, "ds:美妆:demo", LocalDateTime.of(2026, 11, 12, 8, 0));
        Comment second = comment(2L, "ds:美妆:demo", LocalDateTime.of(2026, 11, 12, 21, 0));
        when(comments.findByBatchNo("B-1")).thenReturn(List.of(first, second));
        when(sync.resolveDatasetKey(any(), any())).thenReturn("ds:美妆:demo");

        Map<String, Object> result = service.deleteBatch("B-1");

        verify(sync).recordDelete(1L, "ds:美妆:demo", LocalDate.of(2026, 11, 12));
        verify(sync).recordDelete(2L, "ds:美妆:demo", LocalDate.of(2026, 11, 12));
        assertEquals(2, result.get("deleted"));
    }

    @Test
    void rollbackByBatchIdResolvesBatchNo() {
        ReviewImportBatch batch = new ReviewImportBatch();
        batch.setBatchNo("B-9");
        when(batches.findById(9L)).thenReturn(Optional.of(batch));
        when(comments.findByBatchNo("B-9")).thenReturn(List.of());

        Map<String, Object> result = service.deleteBatchById(9L);

        assertEquals("B-9", result.get("batchNo"));
        assertEquals(0, result.get("deleted"));
        verify(sync, never()).recordDelete(anyLong(), any(), any());
    }

    @Test
    void unknownCommentFailsWithoutTouchingIndex() {
        when(comments.findById(7L)).thenReturn(Optional.empty());

        assertThrows(IllegalArgumentException.class, () -> service.deleteOne(7L));
        verify(sync, never()).recordDelete(anyLong(), any(), any());
    }

    private Comment comment(long id, String dataset, LocalDateTime publishTime) {
        Comment comment = new Comment();
        comment.setId(id);
        comment.setPublishTime(publishTime);
        return comment;
    }
}
