package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.*;
import com.xiaomi.eagle.dto.*;
import com.xiaomi.eagle.entity.Category;
import com.xiaomi.eagle.repository.*;
import com.xiaomi.eagle.service.*;
import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证电商品类来自当前目录，不能被旧美妆白名单拒绝或退回全量。 */
class AiCatalogScopeTest {
    private final CategoryRepository categories = mock(CategoryRepository.class);
    private final StatisticsService statistics = mock(StatisticsService.class);
    private final BeautyDemoDatasetService dataset = mock(BeautyDemoDatasetService.class);
    private final AiFactsService facts = mock(AiFactsService.class);
    private final AiToolService tools = new AiToolService(statistics, mock(CommentService.class), dataset,
            mock(ProductRepository.class), categories, facts, mock(ActionPlaybookService.class));

    private void prepare() {
        Category digital = new Category(2L, "数码", 1, null, "digital");
        when(categories.findAll()).thenReturn(List.of(digital));
        LocalDate day = LocalDate.of(2026, 11, 25);
        when(dataset.current()).thenReturn(ViewModels.DatasetView.builder().startDate(day).endDate(day)
                .defaultScanDate(day).build());
        when(facts.range(day, day)).thenReturn(new MetricQuery());
        doAnswer(call -> { ((MetricQuery)call.getArgument(0)).setCategoryId(2L); return null; })
                .when(facts).applyCategory(any(), eq("数码"));
        when(statistics.overview(any())).thenReturn(ViewModels.Overview.builder().totalComments(20L).build());
    }

    @Test void digitalCategoryReachesStatisticsWithItsOwnScope() {
        prepare();
        Map<String,Object> result = tools.getOverview(Map.of("category", "数码", "date", "2026-11-25"));
        assertEquals("数码", result.get("category"));
        verify(statistics).overview(argThat(q -> Long.valueOf(2).equals(q.getCategoryId())));
    }

    @Test void missingCategoryNeverFallsBackToAllProducts() {
        prepare();
        assertThrows(com.xiaomi.eagle.common.BusinessException.class,
                () -> tools.getOverview(Map.of("category", "不存在的品类", "date", "2026-11-25")));
        verifyNoInteractions(statistics);
    }
    @Test void analystCanSeeProductsBeyondTheFirstThirty() {
        var analyzer = mock(com.xiaomi.eagle.ai.agentscope.AgentScopeAiAnalyzer.class, CALLS_REAL_METHODS);
        var request = new com.xiaomi.eagle.platform.ai.AgentAskRequest();
        var products = new ArrayList<com.xiaomi.eagle.platform.ai.AgentAskRequest.ProductRef>();
        for (int i = 1; i <= 200; i++) {
            var product = new com.xiaomi.eagle.platform.ai.AgentAskRequest.ProductRef();
            product.setSkuName("测试商品" + i);
            products.add(product);
        }
        request.setProducts(products);
        request.setCategories(List.of("数码"));
        String prompt = org.springframework.test.util.ReflectionTestUtils.invokeMethod(analyzer, "agentPrompt", request);
        assertTrue(prompt.contains("测试商品200"), "第 31 个之后的商品也必须提供给分析师");
        assertTrue(prompt.contains("数码"));
    }
}
