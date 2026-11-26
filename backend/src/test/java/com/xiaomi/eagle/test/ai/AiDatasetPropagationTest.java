package com.xiaomi.eagle.test.ai;
import com.xiaomi.eagle.ai.*;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.conversation.AiRunCoordinator;
import com.xiaomi.eagle.dto.*;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import com.xiaomi.eagle.platform.ai.PlatformAiFacade;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.LocalDate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 演示数据集的日期和过滤条件必须贯穿问答，不能沿用官方数据的旧范围。 */
class AiDatasetPropagationTest {
    @Test void selectedDemoUsesItsOwnFourteenDayCoverage() {
        var dataset = mock(BeautyDemoDatasetService.class);
        when(dataset.current()).thenReturn(ViewModels.DatasetView.builder()
                .startDate(LocalDate.of(2026,11,25)).endDate(LocalDate.of(2026,11,26)).build());
        when(dataset.currentForDataset("ds:电商:demo")).thenReturn(ViewModels.DatasetView.builder()
                .startDate(LocalDate.of(2026,11,13)).endDate(LocalDate.of(2026,11,26)).build());
        var service = mock(AiDemoService.class,CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service,"datasetService",dataset);
        var facade = mock(PlatformAiFacade.class);when(facade.agentEnabled(any())).thenReturn(true);
        ReflectionTestUtils.setField(service,"platformAiFacade",facade);
        ReflectionTestUtils.setField(service,"aiProperties",new AiProperties());
        var coordinator = mock(AiRunCoordinator.class);
        when(coordinator.execute(any(),any(),any())).thenReturn(AiDemoModels.NlResponse.builder().status("OK").build());
        ReflectionTestUtils.setField(service,"runCoordinator",coordinator);
        var scope = new AiDemoModels.AskContext();scope.setDatasetKey("ds:电商:demo");
        scope.setFrom(LocalDate.of(2026,11,20));scope.setTo(LocalDate.of(2026,11,26));
        var run = new AiRunContext("dataset-test","owner","session",System.currentTimeMillis(),5000,3,3,null);
        var result = service.nlAsk("差评主要集中在哪些问题上？",scope.getTo(),scope,"",run,null);
        assertEquals("OK",result.getStatus(),"演示数据已覆盖该周，不能用官方日期拒绝");
    }
    @Test void copiedEvidenceScopeKeepsDatasetAndPlatform() {
        var source = new MetricQuery();source.setDatasetKey("ds:电商:demo");source.setPlatform("模拟商城B");
        var copy = new AiFactsService(null,null,null,null,null).copy(source);
        assertEquals(source.getDatasetKey(),copy.getDatasetKey());
        assertEquals(source.getPlatform(),copy.getPlatform());
    }
    @Test void datasetBindingIsRestoredAfterNestedWorkAndFailures() {
        var facts = new AiFactsService(null,null,null,null,null);
        LocalDate day = LocalDate.of(2026,11,26);
        AiDatasetScope.withDataset("ds:电商:demo", () -> {
            assertEquals("ds:电商:demo",facts.range(day,day).getDatasetKey());
            AiDatasetScope.withDataset("ds:电商:official", () -> {
                assertEquals("ds:电商:official",facts.range(day,day).getDatasetKey());return null;
            });
            assertEquals("ds:电商:demo",AiDatasetScope.current());return null;
        });
        assertNull(AiDatasetScope.current());
        assertThrows(IllegalStateException.class, () -> AiDatasetScope.withDataset("ds:电商:demo", () -> {
            throw new IllegalStateException("模拟查询失败");
        }));
        assertNull(AiDatasetScope.current(),"请求结束后不能污染后续请求的数据集");
    }
    @Test void toolReceivesTheWholeConfirmedWeekRatherThanOnlyItsLastDay() {
        var tools = mock(AiToolService.class);
        when(tools.invoke(anyString(),anyMap())).thenReturn(java.util.Map.of(
                "windowStart","2026-11-20","windowEnd","2026-11-26"));
        var run = new AiRunContext("window-test","owner","session",System.currentTimeMillis(),5000,3,3,null);
        run.pinDatasetKey("ds:电商:demo");
        run.pinWindow(LocalDate.of(2026,11,20),LocalDate.of(2026,11,26));
        var bridge = new com.xiaomi.eagle.ai.agentscope.EagleToolBridge(tools,run,new com.fasterxml.jackson.databind.ObjectMapper());
        bridge.getNegativeReasons(null,null,"2026-11-26",null,null,5);
        verify(tools).invoke(eq("get_negative_reasons"),argThat(a ->
                "2026-11-20".equals(a.get("startDate")) && "2026-11-26".equals(a.get("endDate"))
                        && !a.containsKey("date")));
    }
    @Test void commonNegativeReasonQuestionHasAWorkingRuleFallback() {
        var result = AiIntentResolver.resolve("差评主要集中在哪些问题上？", LocalDate.of(2026,11,26),
                LocalDate.of(2026,11,13),LocalDate.of(2026,11,26),java.util.List.of(),
                new LocalDate[]{LocalDate.of(2026,11,20),LocalDate.of(2026,11,26)});
        assertEquals(AiIntentResolver.Intent.NEGATIVE_REASON,result.intent());
        assertEquals(LocalDate.of(2026,11,20),result.start());
    }
    @Test void reasonLabelShowsTheObjectInsteadOfOnlyNegativePolarity() {
        var tag = ViewModels.FocusPoint.builder().tagName("负向")
                .tagPath("销售服务 / 物流配送 / 包装保护 / 负向").build();
        AiFactsService.normalizeTagLabel(tag);
        assertEquals("包装保护",tag.getTagName());
        assertDoesNotThrow(() -> AiFactsService.normalizeTagLabel(ViewModels.FocusPoint.builder().build()));
    }
}
