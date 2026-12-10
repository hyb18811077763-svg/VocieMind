package com.xiaomi.eagle.test.query;

import com.xiaomi.eagle.query.QueryService;
import com.xiaomi.eagle.query.SearchReadinessService;
import com.xiaomi.eagle.query.SearchView;
import com.xiaomi.eagle.search.sync.ReviewIndexCoverage;
import com.xiaomi.eagle.search.sync.ReviewSyncService;
import org.springframework.beans.factory.ObjectProvider;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** ES 读目标缺失时不能只凭 H2 导入完成就报 READY。 */
class SearchReadinessServiceTest {

    @Test
    void missingAliasIsNotReady() {
        QueryService queryService = mock(QueryService.class);
        when(queryService.resolveSearchView(any())).thenReturn(new SearchView(
                "eagle-mvp-reviews", "eagle-mvp-reviews", false,
                List.of(YearMonth.of(2026, 11)), List.of(), List.of("eagle-mvp-reviews")));
        SearchReadinessService service = new SearchReadinessService(queryService);
        ReflectionTestUtils.setField(service, "esEnabled", true);

        var result = service.check(LocalDate.of(2026, 11, 7), LocalDate.of(2026, 11, 13));
        assertFalse(result.ready());
        assertTrue(result.reason().contains("eagle-mvp-reviews"));
    }

    @Test
    void partialProjectionIsNotReadyEvenWhenAliasExists() {
        QueryService queryService = mock(QueryService.class);
        when(queryService.resolveSearchView(any())).thenReturn(new SearchView(
                "eagle-mvp-reviews", "eagle-mvp-reviews", false,
                List.of(YearMonth.of(2026, 11)), List.of("eagle-mvp-reviews"), List.of()));
        ReviewSyncService sync = mock(ReviewSyncService.class);
        when(sync.enabled()).thenReturn(true);
        when(sync.coverage(any(), any())).thenReturn(new ReviewSyncService.DayCoverage(
                LocalDate.of(2026, 11, 7), 261, 201, 0, 0,
                ReviewIndexCoverage.MISSING, null, null, "索引可见 201 条，源数据 261 条", "db:261|es:201"));
        ObjectProvider<ReviewSyncService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(sync);

        SearchReadinessService service = new SearchReadinessService(queryService);
        ReflectionTestUtils.setField(service, "esEnabled", true);
        ReflectionTestUtils.setField(service, "reviewSyncProvider", provider);

        var result = service.check("ds:美妆:demo", LocalDate.of(2026, 11, 7), LocalDate.of(2026, 11, 7));
        assertFalse(result.ready());
        assertTrue(result.reason().contains("201"));
        assertTrue(result.reason().contains("261"));
    }

    @Test
    void existingTargetIsReady() {
        QueryService queryService = mock(QueryService.class);
        when(queryService.resolveSearchView(any())).thenReturn(new SearchView(
                "eagle-mvp-reviews", "eagle-mvp-reviews", false,
                List.of(YearMonth.of(2026, 11)), List.of("eagle-mvp-reviews"), List.of()));
        SearchReadinessService service = new SearchReadinessService(queryService);
        ReflectionTestUtils.setField(service, "esEnabled", true);
        assertTrue(service.check(LocalDate.of(2026, 11, 7), LocalDate.of(2026, 11, 13)).ready());
    }
}
