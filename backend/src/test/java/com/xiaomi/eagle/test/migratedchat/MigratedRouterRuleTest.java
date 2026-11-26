package com.xiaomi.eagle.test.migratedchat;

import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RouteDraft;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Template;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatProperties;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatPrompts;
import com.xiaomi.eagle.ai.migratedchat.MigratedRouter;
import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.repository.ProductRepository;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 规则路由：模型不可用时的兜底路径。
 *
 * <p>只测「能明确识别」的问法。识别不出来的必须返回 null（交给原引擎），
 * 而不是猜一个模板——猜错的代价是答非所问，比拒答更糟。
 */
class MigratedRouterRuleTest {

    private final MigratedRouter router = router();

    private MigratedRouter router() {
        ProductRepository repository = mock(ProductRepository.class);
        Product product = new Product();
        product.setId(1L);
        product.setTitle("演示护肤精华A");
        product.setSku("beauty-demo-0-a");
        when(repository.findAll()).thenReturn(List.of(product));
        return new MigratedRouter(null, new MigratedChatPrompts(), new MigratedChatProperties(), repository);
    }

    @Test
    void parsesDaysFromNaturalLanguage() {
        assertEquals(7, router.daysOf("最近7天差评率是多少"));
        assertEquals(14, router.daysOf("近14天差评率比前14天高吗"));
        assertEquals(7, router.daysOf("最近七天差评多吗"));
        assertNull(router.daysOf("今天怎么样"));
    }

    @Test
    void routesComparisonQuestionWithProduct() {
        RouteDraft draft = router.routeByRule("精华A最近7天差评率比前7天高吗");
        assertEquals(Template.COMPARISON, draft.template());
        assertEquals("演示护肤精华A", draft.slots().get("product"));
        assertEquals(7, draft.slots().get("days"));
        assertEquals(Boolean.TRUE, draft.slots().get("compare"));
    }

    @Test
    void routesDualDeliveryAsUnconditional() {
        RouteDraft draft = router.routeByRule("精华A最近7天的负面评论趋势，以及主要质量问题及占比");
        assertEquals(Template.TREND_THEN_REASONS, draft.template());
        assertEquals(Boolean.FALSE, draft.slots().get("conditional"));
    }

    @Test
    void routesConditionalReasonQuestion() {
        RouteDraft draft = router.routeByRule("精华A最近7天差评率比前7天高吗？如果恶化，再分析原因");
        assertEquals(Template.TREND_THEN_REASONS, draft.template());
        assertEquals(Boolean.TRUE, draft.slots().get("conditional"));
        assertEquals(Boolean.TRUE, draft.slots().get("compare"));
    }

    @Test
    void detectsConditionalPhrasingOnly() {
        assertTrue(router.conditionalOf("如果恶化，再查原因"));
        assertTrue(router.conditionalOf("要是变差了才分析原因"));
        assertTrue(!router.conditionalOf("给我看趋势和原因"));
        assertTrue(!router.conditionalOf("最近7天差评率比前7天高吗"));
    }

    @Test
    void routesTagQuestionToBreakdown() {
        RouteDraft draft = router.routeByRule("口红差评都在抱怨什么原因");
        assertEquals(Template.TAG_BREAKDOWN, draft.template());
    }

    @Test
    void returnsNullForUnrelatedQuestion() {
        assertNull(router.routeByRule("帮我写一首诗"));
    }

    @Test
    void extractsOnlyKnownKeywords() {
        assertEquals("包装", router.keywordOf("帮我找几条关于包装的差评"));
        assertTrue(router.keywordOf("这个商品怎么样") == null);
    }
}
