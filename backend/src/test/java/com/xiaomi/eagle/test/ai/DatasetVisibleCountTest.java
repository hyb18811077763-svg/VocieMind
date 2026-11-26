package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.controller.DemoDatasetController;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.service.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 页面元信息必须显示当前可查询评论数，不能一直使用首次导入的历史条数。 */
class DatasetVisibleCountTest {
    @Test void visibleCountFollowsTheSameStatisticsAsDashboard() {
        var dataset = mock(BeautyDemoDatasetService.class);
        var statistics = mock(StatisticsService.class);
        when(dataset.current()).thenReturn(ViewModels.DatasetView.builder().commentCount(28L).build());
        when(statistics.overview(any())).thenReturn(ViewModels.Overview.builder().totalComments(38L).build());
        var controller = new DemoDatasetController(dataset, statistics);
        assertEquals(38L, controller.dataset().getData().getCommentCount());
    }
}
