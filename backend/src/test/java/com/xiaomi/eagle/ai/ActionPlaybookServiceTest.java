package com.xiaomi.eagle.ai;

import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.service.StatisticsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 选择器的验收锚点：精华A 在 2026-11-12 的 9 个负向标签各 2 条，
 * 必须选出规则库第 9.1 节那 5 个 actionId，且顺序一致。
 *
 * <p>这里用 mock 的取数层而不是真库：单测要的是「排序 / 截断 / 安全类优先」这套逻辑，
 * 真库里的数字由 curl 验收兜底，避免单测依赖 H2 数据导入状态。
 */
class ActionPlaybookServiceTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 12);
    private static final String SKU = "演示护肤精华A";

    private StatisticsService statisticsService;
    private AiDemoService aiDemoService;
    private ActionPlaybookService service;

    @BeforeEach
    void setUp() throws Exception {
        ActionPlaybookLoader loader = new ActionPlaybookLoader();
        set(loader, "location", "classpath:ai/action-playbook.yml");
        set(loader, "strict", true);
        loader.afterPropertiesSet();

        statisticsService = mock(StatisticsService.class);
        aiDemoService = mock(AiDemoService.class);
        when(aiDemoService.range(any(), any())).thenReturn(new MetricQuery());
        when(aiDemoService.skuScope(any(), any(), any())).thenReturn(new MetricQuery());
        when(aiDemoService.alertsCovering(any(), any())).thenReturn(List.of());
        when(aiDemoService.isDispersion(anyList(), anyLong())).thenReturn(true);
        when(statisticsService.overview(any())).thenReturn(overview(30, 9, 3, 18, 60.0, -33.33));
        service = new ActionPlaybookService(loader, statisticsService, aiDemoService);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static ViewModels.Overview overview(long total, long good, long mid, long bad,
                                               double badRate, double psi) {
        return ViewModels.Overview.builder()
                .totalComments(total).goodCount(good).midCount(mid).badCount(bad)
                .badRate(badRate).psi(psi).build();
    }

    private static ViewModels.FocusPoint tag(String name, long negative) {
        return ViewModels.FocusPoint.builder().tagName(name).negativeCount(negative).total(negative).build();
    }

    /** 精华A 当日的 9 个负向标签，各 2 条。 */
    private static List<ViewModels.FocusPoint> nineTags() {
        List<ViewModels.FocusPoint> tags = new ArrayList<>();
        for (String name : List.of("使用耐受负向", "美妆包装负向", "保湿体验负向", "物流运输负向",
                "售后服务负向", "肤感质地负向", "气味体验负向", "价格体验负向", "品牌信任负向")) {
            tags.add(tag(name, 2));
        }
        return tags;
    }

    private static List<String> ids(ActionPlaybookService.PlaybookResult result) {
        return result.actions().stream().map(AiDemoModels.AnswerAction::getActionId).toList();
    }

    @Test
    void picksTheFiveAnchoredActionIdsInOrder() {
        when(aiDemoService.negativeTags(any(), anyInt())).thenReturn(nineTags());

        ActionPlaybookService.PlaybookResult result = service.select(DAY, DAY, SKU, null);

        assertTrue(result.available());
        assertTrue(result.sampleOk());
        assertTrue(result.tagDispersion());
        assertTrue(result.alertOpen());
        assertEquals(30L, result.totalComments());
        assertEquals(18L, result.badCount());
        assertEquals(60.0, result.badRate(), 0.001);
        assertEquals(-33.33, result.psi(), 0.001);
        assertEquals(List.of(
                "tolerance-cs-callback-24h",
                "tolerance-qc-batch-24h",
                "packaging-seal-improve-2w",
                "efficacy-detail-rewrite-2w",
                "sku-watch-badrate-3d"), ids(result));
        assertEquals("P0", result.actions().get(0).getPriority());
        assertEquals("客服", result.actions().get(0).getOwner());
        assertEquals("immediate", result.actions().get(0).getLayer());
        assertEquals("立即处理", result.actions().get(0).getLayerLabel());
        // 5 条动作对应 5 张跟进卡，前端不用再自己拼
        assertEquals(5, result.followups().size());
        assertTrue(result.omitted().stream()
                .anyMatch(item -> "packaging-return-24h".equals(item.actionId())));
    }

    @Test
    void safetyCategoriesOnlyOccupyTheImmediateLayer() {
        when(aiDemoService.negativeTags(any(), anyInt())).thenReturn(nineTags());

        ActionPlaybookService.PlaybookResult result = service.select(DAY, DAY, SKU, null);

        // 安全类的 2 周详情页提示、观察项不许挤进短期 / 观察层
        assertTrue(result.actions().stream()
                .noneMatch(action -> "tolerance-detail-warning-2w".equals(action.getActionId())));
        assertTrue(result.actions().stream()
                .noneMatch(action -> "tolerance-watch-3d".equals(action.getActionId())));
    }

    @Test
    void withoutToleranceTagTheImmediateLayerHasNoSafetyP0() {
        List<ViewModels.FocusPoint> tags = nineTags().stream()
                .filter(item -> !"使用耐受负向".equals(item.getTagName()))
                .toList();
        when(aiDemoService.negativeTags(any(), anyInt())).thenReturn(tags);

        ActionPlaybookService.PlaybookResult result = service.select(DAY, DAY, SKU, null);

        assertTrue(result.actions().stream().noneMatch(action -> action.getActionId().startsWith("tolerance-")));
        assertEquals("packaging-return-24h", result.actions().get(0).getActionId());
    }

    @Test
    void categoryThresholdAloneTriggersActionsEvenWithoutWarningLine() {
        // 差评率 20% 未达 40%，但包装类 3 条（占差评 30%）达到条数与占比门槛
        when(statisticsService.overview(any())).thenReturn(overview(50, 30, 10, 10, 20.0, 60.0));
        when(aiDemoService.negativeTags(any(), anyInt())).thenReturn(List.of(
                tag("美妆包装负向", 3), tag("气味体验负向", 1)));
        when(aiDemoService.isDispersion(anyList(), anyLong())).thenReturn(false);

        ActionPlaybookService.PlaybookResult result = service.select(DAY, DAY, SKU, null);

        assertFalse(result.alertOpen());
        assertTrue(result.actions().stream().anyMatch(action -> "packaging-return-24h".equals(action.getActionId())));
        // 未达预警线也没有商品级补入 → 不出商品级观察
        assertTrue(result.actions().stream().noneMatch(action -> "sku-watch-badrate-3d".equals(action.getActionId())));
    }

    @Test
    void noBadCommentsMeansNoActions() {
        when(statisticsService.overview(any())).thenReturn(overview(30, 30, 0, 0, 0.0, 100.0));
        when(aiDemoService.negativeTags(any(), anyInt())).thenReturn(List.of());

        ActionPlaybookService.PlaybookResult result = service.select(DAY, DAY, SKU, null);

        assertTrue(result.actions().isEmpty());
        assertTrue(result.followups().isEmpty());
    }

    @Test
    void badCommentsWithoutTagsOnlyGiveTheSkuWatchAction() {
        when(aiDemoService.negativeTags(any(), anyInt())).thenReturn(List.of());

        ActionPlaybookService.PlaybookResult result = service.select(DAY, DAY, SKU, null);

        assertEquals(List.of("sku-watch-badrate-3d"), ids(result));
        assertTrue(result.alertOpen());
    }
}
