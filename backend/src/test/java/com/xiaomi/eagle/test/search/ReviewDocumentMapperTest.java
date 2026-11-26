package com.xiaomi.eagle.test.search;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.entity.CommentTag;
import com.xiaomi.eagle.entity.Tag;
import com.xiaomi.eagle.repository.CommentTagRepository;
import com.xiaomi.eagle.repository.TagRepository;
import com.xiaomi.eagle.search.es.ReviewDocument;
import com.xiaomi.eagle.search.es.ReviewDocumentMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 评论 → 索引文档的字段与版本语义。 */
class ReviewDocumentMapperTest {

    private final CommentTagRepository commentTagRepository = mock(CommentTagRepository.class);
    private final TagRepository tagRepository = mock(TagRepository.class);
    private final ReviewDocumentMapper mapper = new ReviewDocumentMapper(commentTagRepository, tagRepository);

    @Test
    void mapsFieldsAndBuildsTagPath() {
        Comment comment = new Comment();
        comment.setId(42L);
        comment.setPlatformCommentId("P-42");
        comment.setContent("包装破损，精华漏了一半");
        comment.setSentiment(-1);
        comment.setSentimentLabel("差评");
        comment.setScore(1);
        comment.setSku("护肤精华A");
        comment.setProductId(7L);
        comment.setAppended(true);
        comment.setPublishTime(LocalDateTime.of(2026, 11, 13, 23, 59, 59));

        Tag l1 = new Tag("产品", 1, null, "NONE");
        l1.setId(1L);
        Tag l2 = new Tag("包装", 2, 1L, "NONE");
        l2.setId(2L);
        Tag l3 = new Tag("外包装", 3, 2L, "NONE");
        l3.setId(3L);
        Tag l4 = new Tag("外包装负向评价", 4, 3L, "NEGATIVE");
        l4.setId(4L);
        when(commentTagRepository.findByCommentId(42L)).thenReturn(List.of(new CommentTag(42L, 4L)));
        when(tagRepository.findAll()).thenReturn(List.of(l1, l2, l3, l4));

        ReviewDocument doc = mapper.toDocument(comment, "ds:美妆:demo", 123L);

        assertEquals(42L, doc.commentId());
        assertEquals("ds:美妆:demo", doc.datasetKey());
        assertEquals("美妆", doc.industry());
        assertTrue(doc.simulated());
        assertFalse(doc.deleted());
        assertTrue(doc.appended());
        assertEquals(123L, doc.docVersion());
        // 零点归属：23:59:59 属于 11-13，而不是次日
        assertEquals(java.time.LocalDate.of(2026, 11, 13), doc.bizDate());
        assertEquals(1, doc.tags().size());
        assertEquals(4L, doc.tags().get(0).tagId());
        assertEquals("产品 / 包装 / 外包装 / 外包装负向评价", doc.tags().get(0).path());
        assertEquals("NEGATIVE", doc.tags().get(0).polarity());
    }

    @Test
    void versionsAreMonotonicSoLateEventsCannotWin() {
        long first = mapper.nextVersion();
        long second = mapper.nextVersion();
        assertTrue(second > first, "后写入的事件必须有更大的版本号");
    }

    @Test
    void tombstoneCarriesDatasetAndVersionOnly() {
        ReviewDocument tombstone = ReviewDocument.tombstone(9L, "ds:美妆:demo", 55L);
        assertTrue(tombstone.deleted());
        assertEquals(55L, tombstone.docVersion());
        assertTrue(tombstone.tags().isEmpty());
        assertNull(tombstone.content());
    }
}
