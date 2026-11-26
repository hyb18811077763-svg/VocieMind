package com.xiaomi.eagle.test.report;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.*;
import com.xiaomi.eagle.repository.*;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import com.xiaomi.eagle.report.*;
import com.xiaomi.eagle.search.es.EsProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 当前数据集已完成的批次必须优先于另一份内置演示元信息的日期范围。 */
class ScopedDemoReadinessTest {
    @Test void completedOwnBatchCanGenerateReportOutsideLegacyDemoRange() {
        var dataset = mock(BeautyDemoDatasetService.class);
        when(dataset.current()).thenReturn(ViewModels.DatasetView.builder().industry("电商").simulated(true)
                .completed(true).startDate(LocalDate.of(2026,11,25)).endDate(LocalDate.of(2026,11,26)).build());
        var comments = mock(CommentRepository.class);
        var last = new Comment();last.setPublishTime(LocalDate.of(2026,11,26).atTime(22,0));
        when(comments.findFirstByPublishTimeNotNullOrderByPublishTimeDesc()).thenReturn(Optional.of(last));
        var batches = mock(ReviewImportBatchRepository.class);
        var batch = new ReviewImportBatch();batch.setBatchNo("demo-own");batch.setDatasetKey("ds:电商:demo");
        batch.setStatus("SUCCESS");batch.setCoveredStart(LocalDate.of(2026,11,13));batch.setCoveredEnd(LocalDate.of(2026,11,26));
        when(batches.findByDatasetKeyAndStatusIn(eq("ds:电商:demo"),any())).thenReturn(List.of(batch));
        var es = new EsProperties();es.setEnabled(false);
        var service = new DataReadinessService(dataset,comments,batches,new ReportProperties(),es,
                mock(ObjectProvider.class),mock(ObjectProvider.class));
        var scope = ReportModels.ReportScope.of(ReportModels.DAILY,LocalDate.of(2026,11,20),"电商",true,null);
        assertTrue(service.check(scope).ready(),"本数据集 11 月 20 日批次已经完成，不能被旧版本 11 月 25 日起点卡住");
        verify(batches).findByDatasetKeyAndStatusIn(eq("ds:电商:demo"),any());
    }
    @Test void unrelatedDatasetChangesCannotInvalidateReadyDemoReport() {
        var dataset = mock(BeautyDemoDatasetService.class);
        var view = ViewModels.DatasetView.builder().industry("电商").simulated(true).completed(true)
                .datasetVersion("demo-v1").commentCount(100L)
                .startDate(LocalDate.of(2026,11,13)).endDate(LocalDate.of(2026,11,26)).build();
        when(dataset.current()).thenReturn(view);
        var comments = mock(CommentRepository.class);
        var first = new Comment();first.setPublishTime(LocalDate.of(2026,11,26).atTime(22,0));
        var other = new Comment();other.setPublishTime(LocalDate.of(2026,11,30).atTime(22,0));
        when(comments.findFirstByPublishTimeNotNullOrderByPublishTimeDesc()).thenReturn(Optional.of(first),Optional.of(other));
        var batches = mock(ReviewImportBatchRepository.class);
        var batch = new ReviewImportBatch();batch.setBatchNo("own");batch.setDatasetVersion("own-v1");
        batch.setCoveredStart(LocalDate.of(2026,11,13));batch.setCoveredEnd(LocalDate.of(2026,11,26));
        when(batches.findByDatasetKeyAndStatusIn(eq("ds:电商:demo"),any())).thenReturn(List.of(batch));
        var es = new EsProperties();es.setEnabled(false);
        var service = new DataReadinessService(dataset,comments,batches,new ReportProperties(),es,
                mock(ObjectProvider.class),mock(ObjectProvider.class));
        var scope = ReportModels.ReportScope.of(ReportModels.DAILY,LocalDate.of(2026,11,20),"电商",true,null);
        String before = service.check(scope).dataVersion();
        view.setCommentCount(500L);
        assertEquals(before,service.check(scope).dataVersion(),"其他数据集的总量和水位变化不能使这份日报失效");
    }
}
