package com.xiaomi.eagle.test.search;

import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.ReviewIndexCoverageRepository;
import com.xiaomi.eagle.repository.ReviewOutboxRepository;
import com.xiaomi.eagle.repository.ReviewSyncStateRepository;
import com.xiaomi.eagle.search.es.EsProperties;
import com.xiaomi.eagle.search.es.EsReviewSearchPort;
import com.xiaomi.eagle.search.es.ReviewDocumentMapper;
import com.xiaomi.eagle.search.es.ReviewIndexGateway;
import com.xiaomi.eagle.search.sync.ReviewIndexCoverage;
import com.xiaomi.eagle.search.sync.ReviewSyncService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 完成凭据：只有「源数据条数 = 索引可见条数 且 无待同步事件」才算这一日就绪。
 *
 * <p>这些用例来自真实事故形态：当天只同步了一半，水位却已经越过了目标日期，
 * 日报据此发布了一份「少几十条」的报告；以及索引查询异常被当成零条。
 */
class CoverageCredentialTest {

    private static final LocalDate DATE = LocalDate.of(2026, 11, 13);
    private static final String DATASET = "ds:美妆:demo";

    private ReviewOutboxRepository outbox;
    private CommentRepository comments;
    private EsReviewSearchPort port;
    private ReviewIndexCoverageRepository coverageRows;
    private ReviewSyncService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        outbox = mock(ReviewOutboxRepository.class);
        comments = mock(CommentRepository.class);
        port = mock(EsReviewSearchPort.class);
        coverageRows = mock(ReviewIndexCoverageRepository.class);
        when(coverageRows.findByDatasetKeyAndBizDate(any(), any())).thenReturn(java.util.Optional.empty());

        EsProperties properties = new EsProperties();
        properties.setEnabled(true);
        ObjectProvider<EsReviewSearchPort> portProvider = mock(ObjectProvider.class);
        when(portProvider.getIfAvailable()).thenReturn(port);
        ObjectProvider<ReviewIndexGateway> gatewayProvider = mock(ObjectProvider.class);
        when(gatewayProvider.getIfAvailable()).thenReturn(null);
        ObjectProvider<com.xiaomi.eagle.service.BeautyDemoDatasetService> datasets = mock(ObjectProvider.class);
        when(datasets.getIfAvailable()).thenReturn(null);

        service = new ReviewSyncService(outbox, mock(ReviewSyncStateRepository.class), comments,
                mock(ReviewDocumentMapper.class), properties, mock(com.xiaomi.eagle.repository.ReviewImportBatchRepository.class),
                datasets, coverageRows, portProvider, gatewayProvider, mock(TransactionTemplate.class));
    }

    @Test
    void waitsWhileEventsAreStillPending() {
        when(comments.countByPublishTimeBetween(any(), any())).thenReturn(12L);
        when(outbox.countByDatasetKeyAndBizDateAndStatus(DATASET, DATE, "PENDING")).thenReturn(3L);
        when(outbox.countByDatasetKeyAndBizDateAndStatus(DATASET, DATE, "FAILED")).thenReturn(0L);
        when(port.window(eq(DATASET), eq(DATE), any(), any()))
                .thenReturn(new EsReviewSearchPort.Watermark(9, "2026-11-13T18:00", "eagle-mvp-reviews-v1"));

        ReviewSyncService.DayCoverage coverage = service.refreshCoverage(DATASET, DATE);

        assertEquals(ReviewIndexCoverage.PENDING, coverage.status());
        assertFalse(coverage.ready());
        assertEquals(12, coverage.expected());
        assertEquals(9, coverage.indexed());
        assertEquals(3, coverage.pending());
    }

    @Test
    void readyOnlyWhenCountsMatch() {
        when(comments.countByPublishTimeBetween(any(), any())).thenReturn(12L);
        when(port.window(eq(DATASET), eq(DATE), any(), any()))
                .thenReturn(new EsReviewSearchPort.Watermark(12, "2026-11-13T19:59", "eagle-mvp-reviews-v1"));

        ReviewSyncService.DayCoverage coverage = service.refreshCoverage(DATASET, DATE);

        assertEquals(ReviewIndexCoverage.READY, coverage.status());
        assertTrue(coverage.ready());
        assertEquals("db:12|es:12", coverage.sourceVersion());
        assertEquals("eagle-mvp-reviews-v1", coverage.indexVersion());
    }

    @Test
    void fewerDocsThanSourceIsMissingNotReady() {
        when(comments.countByPublishTimeBetween(any(), any())).thenReturn(12L);
        when(port.window(eq(DATASET), eq(DATE), any(), any()))
                .thenReturn(new EsReviewSearchPort.Watermark(7, "2026-11-13T19:59", "eagle-mvp-reviews-v1"));

        ReviewSyncService.DayCoverage coverage = service.refreshCoverage(DATASET, DATE);

        assertEquals(ReviewIndexCoverage.MISSING, coverage.status());
        assertFalse(coverage.ready());
        assertTrue(coverage.message().contains("12"));
    }

    @Test
    void queryFailureIsUnknownNotZero() {
        when(comments.countByPublishTimeBetween(any(), any())).thenReturn(12L);
        when(port.window(eq(DATASET), eq(DATE), any(), any()))
                .thenThrow(new EsReviewSearchPort.SearchUnavailableException("ES 超时", null));

        ReviewSyncService.DayCoverage coverage = service.refreshCoverage(DATASET, DATE);

        assertEquals(ReviewIndexCoverage.UNKNOWN, coverage.status());
        assertFalse(coverage.ready());
        assertEquals(12, coverage.expected());
    }

    @Test
    void zeroCommentsIsConfirmedExplicitly() {
        when(comments.countByPublishTimeBetween(any(), any())).thenReturn(0L);
        when(port.window(eq(DATASET), eq(DATE), any(), any()))
                .thenReturn(new EsReviewSearchPort.Watermark(0, null, "eagle-mvp-reviews-v1"));

        ReviewSyncService.DayCoverage coverage = service.refreshCoverage(DATASET, DATE);

        assertEquals(ReviewIndexCoverage.READY, coverage.status());
        assertTrue(coverage.zeroConfirmed());
    }

    @Test
    void sourceCountOnlyCountsOwnDataset() {
        // 同一天还有别的数据集导进来的评论：源条数必须扣掉它们，否则「索引 180 / 源 260」
        // 永远对不上，这一天的日报会被永久卡在等待。
        when(comments.countByPublishTimeBetween(any(), any())).thenReturn(260L);
        when(comments.countForeignDatasetBetween(eq(DATASET), eq("beauty-demo"), any(), any())).thenReturn(80L);
        when(port.window(eq(DATASET), eq(DATE), any(), any()))
                .thenReturn(new EsReviewSearchPort.Watermark(180, null, "eagle-mvp-reviews-v1"));

        ReviewSyncService.DayCoverage coverage = service.refreshCoverage(DATASET, DATE);

        assertEquals(ReviewIndexCoverage.READY, coverage.status());
        assertEquals(180L, coverage.expected());
        assertEquals(180L, coverage.indexed());
    }

    @Test
    void missingDatasetKeyNeverBecomesReady() {
        ReviewSyncService.DayCoverage coverage = service.coverage("", DATE);

        assertEquals(ReviewIndexCoverage.UNKNOWN, coverage.status());
        assertFalse(coverage.ready());
    }

    @Test
    void commentWithoutBatchUsesDefaultDatasetKey() {
        Comment comment = new Comment();
        comment.setId(1L);
        assertEquals(null, service.resolveDatasetKey(comment, null));
    }
}
