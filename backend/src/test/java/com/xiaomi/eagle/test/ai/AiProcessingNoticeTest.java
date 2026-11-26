package com.xiaomi.eagle.test.ai;
import com.xiaomi.eagle.ai.AiDemoModels;
import com.xiaomi.eagle.ai.v2.spring.LegacyAiAnswerEngine;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 尚未分析完成时，不得把已发布零样本描述成未采集或生成无依据处置建议。 */
class AiProcessingNoticeTest {
    @Test void pendingDatasetExplainsZeroPublishedResultsWithoutInventedAdvice() {
        var engine = mock(LegacyAiAnswerEngine.class, CALLS_REAL_METHODS);
        var answer = AiDemoModels.NlResponse.builder().metrics(Map.of("totalComments", 0))
                .headline("当日共 0 条评论").answerText("没有数据").impact("负向可能扩散")
                .actions(List.of(AiDemoModels.AnswerAction.builder().text("处理差评").build())).build();
        ReflectionTestUtils.invokeMethod(engine, "markProcessing", answer, true);
        assertEquals("PROCESSING", answer.getStatus());
        assertTrue(answer.getAnswerText().contains("已发布"));
        assertTrue(answer.getAnswerText().contains("分析"));
        assertTrue(answer.getActions().isEmpty());
        assertEquals("", answer.getImpact());
    }
    @Test void completedDatasetKeepsItsActualZeroResult() {
        var engine = mock(LegacyAiAnswerEngine.class, CALLS_REAL_METHODS);
        var answer = AiDemoModels.NlResponse.builder().metrics(Map.of("totalComments", 0))
                .status("NO_DATA").answerText("当前范围没有评论").build();
        ReflectionTestUtils.invokeMethod(engine, "markProcessing", answer, false);
        assertEquals("NO_DATA", answer.getStatus());
        assertEquals("当前范围没有评论", answer.getAnswerText());
    }
}
