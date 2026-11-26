package com.xiaomi.eagle.test.ai;
import com.xiaomi.eagle.ai.*;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.LocalDate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 页面选择超出可分析日期时，先解释覆盖范围，不能跑模型后再返回接口异常。 */
class AiDateCoverageTest {
    @Test void unavailableWeekReturnsClearCoverageBeforeModelExecution() {
        var service = mock(AiDemoService.class, CALLS_REAL_METHODS);
        var dataset = mock(BeautyDemoDatasetService.class);
        when(dataset.current()).thenReturn(ViewModels.DatasetView.builder()
                .startDate(LocalDate.of(2026,11,25)).endDate(LocalDate.of(2026,11,26)).build());
        ReflectionTestUtils.setField(service, "datasetService", dataset);
        var context = new AiDemoModels.AskContext();
        context.setFrom(LocalDate.of(2026,11,20));context.setTo(LocalDate.of(2026,11,26));
        var answer = service.nlAsk("数码品类近七天的表现怎么样", LocalDate.of(2026,11,26), context, "", null, null);
        assertEquals("NEEDS_CLARIFICATION", answer.getStatus());
        assertTrue(answer.getAnswerText().contains("2026-11-25"));
        assertTrue(answer.getAnswerText().contains("2026-11-26"));
        assertTrue(answer.getMetrics().isEmpty());
    }
}
