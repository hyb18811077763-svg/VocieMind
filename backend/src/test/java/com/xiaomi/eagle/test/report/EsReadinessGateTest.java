package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.report.DataReadinessService;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportProperties;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.ReviewImportBatchRepository;
import com.xiaomi.eagle.search.es.EsProperties;
import com.xiaomi.eagle.search.es.EsReviewSearchPort;
import com.xiaomi.eagle.search.sync.ReviewIndexCoverage;
import com.xiaomi.eagle.search.sync.ReviewSyncService;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 日报就绪：索引未追平必须进 WAITING_DATA，且不能落成「零评论」。
 *
 * <p>旧实现只看水位，当天同步一半也会放行；这里按「数据集 + 业务日」的完成凭据判断。
 */
class EsReadinessGateTest {

    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 11, 13);
    private static final String DATASET = "ds:美妆:demo";

    private BeautyDemoDatasetService datasets;
    private CommentRepository comments;
    private EsReviewSearchPort port;
    private ReviewSyncService sync;
    private DataReadinessService readiness;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        datasets = mock(BeautyDemoDatasetService.class);
        ViewModels.DatasetView view = new ViewModels.DatasetView();
        view.setIndustry("美妆");
        view.setSimulated(true);
        view.setCompleted(true);
        view.setDatasetVersion("demo-v1");
        view.setCommentCount(5402L);
        view.setProductCount(6L);
        view.setStartDate(LocalDate.of(2026, 11, 1));
        view.setEndDate(LocalDate.of(2026, 11, 20));
        when(datasets.current()).thenReturn(view);

        comments = mock(CommentRepository.class);
        Comment last = new Comment();
        last.setPublishTime(LocalDateTime.of(2026, 11, 13, 19, 59));
        when(comments.findFirstByPublishTimeNotNullOrderByPublishTimeDesc()).thenReturn(Optional.of(last));
        when(comments.countByPublishTimeBetween(any(), any())).thenReturn(180L);

        EsProperties esProperties = new EsProperties();
        esProperties.setEnabled(true);
        esProperties.getRead().setReport(true);
        port = mock(EsReviewSearchPort.class);
        sync = mock(ReviewSyncService.class);

        ObjectProvider<EsReviewSearchPort> portProvider = mock(ObjectProvider.class);
        when(portProvider.getIfAvailable()).thenReturn(port);
        ObjectProvider<ReviewSyncService> syncProvider = mock(ObjectProvider.class);
        when(syncProvider.getIfAvailable()).thenReturn(sync);

        ReportProperties properties = new ReportProperties();
        readiness = new DataReadinessService(datasets, comments, mock(ReviewImportBatchRepository.class),
                properties, esProperties, portProvider, syncProvider);
    }

    @Test
    void partialIndexKeepsWaiting() {
        when(sync.coverage(eq(DATASET), eq(BIZ_DATE))).thenReturn(coverage(180L, 120L, 60L, 0L,
                ReviewIndexCoverage.PENDING, "还有 60 条变更未写入索引"));

        ReportModels.Readiness readinessResult = readiness.check(scope());

        assertFalse(readinessResult.ready());
        assertEquals(DataReadinessService.BLOCK_ES, readinessResult.blocking());
        assertTrue(readinessResult.note().contains("索引未就绪"));
    }

    @Test
    void readyIndexPassesWithCoverageInDataVersion() {
        when(sync.coverage(eq(DATASET), eq(BIZ_DATE))).thenReturn(coverage(180L, 180L, 0L, 0L,
                ReviewIndexCoverage.READY, null));

        ReportModels.Readiness readinessResult = readiness.check(scope());

        assertTrue(readinessResult.ready());
        assertTrue(readinessResult.dataVersion().contains("|es:eagle-mvp-reviews-v1@2026-11-13T19:59"),
                "快照要留住索引与水位：" + readinessResult.dataVersion());
        assertTrue(readinessResult.dataVersion().contains("|cov:READY:180"));
        assertEquals(180L, readinessResult.credential().dataCount());
    }

    @Test
    void zeroCommentsIsExplicitAndReady() {
        when(comments.countByPublishTimeBetween(any(), any())).thenReturn(0L);
        when(sync.coverage(eq(DATASET), eq(BIZ_DATE))).thenReturn(coverage(0L, 0L, 0L, 0L,
                ReviewIndexCoverage.READY, "已确认该日零评论"));

        ReportModels.Readiness readinessResult = readiness.check(scope());

        assertTrue(readinessResult.ready());
        assertTrue(readinessResult.zeroComments());
        assertTrue(readinessResult.note().contains("零评论"));
    }

    @Test
    void indexQueryFailureWaitsInsteadOfZero() {
        when(sync.coverage(eq(DATASET), eq(BIZ_DATE))).thenReturn(coverage(180L, 0L, 0L, 0L,
                ReviewIndexCoverage.UNKNOWN, "索引查询失败：timeout"));

        ReportModels.Readiness readinessResult = readiness.check(scope());

        assertFalse(readinessResult.ready());
        assertEquals(DataReadinessService.BLOCK_ES, readinessResult.blocking());
        assertFalse(readinessResult.zeroComments());
    }

    @Test
    void failedEventsNeedReplayBeforePublishing() {
        when(sync.coverage(eq(DATASET), eq(BIZ_DATE))).thenReturn(coverage(180L, 175L, 0L, 5L,
                ReviewIndexCoverage.FAILED, "有 5 条变更重试耗尽，需要重放"));

        ReportModels.Readiness readinessResult = readiness.check(scope());

        assertFalse(readinessResult.ready());
        assertTrue(readinessResult.note().contains("重放"));
    }

    private ReportModels.ReportScope scope() {
        return ReportModels.ReportScope.of(ReportModels.DAILY, BIZ_DATE, "美妆", true, null);
    }

    private ReviewSyncService.DayCoverage coverage(long expected, long indexed, long pending, long failed,
                                                   String status, String message) {
        return new ReviewSyncService.DayCoverage(BIZ_DATE, expected, indexed, pending, failed, status,
                "2026-11-13T19:59", "eagle-mvp-reviews-v1", message,
                "db:" + expected + "|es:" + indexed);
    }
}
