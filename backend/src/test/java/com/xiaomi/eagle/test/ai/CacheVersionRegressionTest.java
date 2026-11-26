package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.AiCacheStore;
import com.xiaomi.eagle.ai.AiDemoModels;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.AiExplainCache;
import com.xiaomi.eagle.entity.AiQaCache;
import com.xiaomi.eagle.entity.AiReportCache;
import com.xiaomi.eagle.repository.AiExplainCacheRepository;
import com.xiaomi.eagle.repository.AiQaCacheRepository;
import com.xiaomi.eagle.repository.AiReportCacheRepository;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 缓存版本回归：GET 兼容旧行，POST 只在 engine/prompt/dataset 三版本一致时复用。
 *
 * <p>对应修复书 D6：新实现误命中旧缓存会把真实模型链路整段掩盖掉。
 */
class CacheVersionRegressionTest {

    private AiReportCacheRepository reportRepository;
    private AiQaCacheRepository qaRepository;
    private AiExplainCacheRepository explainRepository;
    private AiCacheStore store;
    private final LocalDate day = LocalDate.of(2026, 11, 12);

    @BeforeEach
    void setUp() {
        reportRepository = mock(AiReportCacheRepository.class);
        qaRepository = mock(AiQaCacheRepository.class);
        explainRepository = mock(AiExplainCacheRepository.class);
        AiProperties properties = new AiProperties();
        BeautyDemoDatasetService datasetService = mock(BeautyDemoDatasetService.class);
        ViewModels.DatasetView dataset = mock(ViewModels.DatasetView.class);
        when(dataset.getDatasetVersion()).thenReturn("dataset-v1");
        when(datasetService.current()).thenReturn(dataset);
        store = new AiCacheStore(reportRepository, qaRepository, explainRepository, properties, datasetService);
    }

    private AiReportCache row(String payload, String engine, String prompt, String dataset) {
        AiReportCache row = new AiReportCache();
        row.setReportType("DAILY");
        row.setCacheDate(day);
        row.setPayload(payload);
        row.setStatus("OK");
        row.setGeneratedAt(LocalDateTime.of(2026, 11, 12, 9, 0));
        row.setEngineVersion(engine);
        row.setPromptVersion(prompt);
        row.setDatasetVersion(dataset);
        return row;
    }

    private String payload() {
        AiDemoModels.ReportResponse response = new AiDemoModels.ReportResponse();
        response.setStatus("OK");
        response.setType("DAILY");
        response.setGeneratedAt(LocalDateTime.of(2026, 11, 12, 9, 0));
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                    .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .writeValueAsString(response);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void legacyRowIsReadableButNotReusable() {
        when(reportRepository.findByReportTypeAndCacheDate("DAILY", day))
                .thenReturn(Optional.of(row(payload(), null, null, null)));

        assertTrue(store.readReport("DAILY", day).isPresent(), "GET 必须能读旧数据");
        assertFalse(store.readReportReusable("DAILY", day).isPresent(),
                "POST 不得复用没有版本号的旧行");
    }

    @Test
    void sameVersionsReuseAndDifferentPromptRegenerates() {
        when(reportRepository.findByReportTypeAndCacheDate("DAILY", day))
                .thenReturn(Optional.of(row(payload(), "agentscope-2.0.4-fix-v2", "fix-v2", "dataset-v1")));
        assertTrue(store.readReportReusable("DAILY", day).isPresent());

        when(reportRepository.findByReportTypeAndCacheDate("DAILY", day))
                .thenReturn(Optional.of(row(payload(), "agentscope-2.0.4-fix-v2", "old-prompt", "dataset-v1")));
        assertFalse(store.readReportReusable("DAILY", day).isPresent(), "提示词版本变化必须重新生成");

        when(reportRepository.findByReportTypeAndCacheDate("DAILY", day))
                .thenReturn(Optional.of(row(payload(), "agentscope-2.0.4-fix-v2", "fix-v2", "dataset-v0")));
        assertFalse(store.readReportReusable("DAILY", day).isPresent(), "数据版本变化必须重新生成");
    }

    @Test
    void saveStampsCurrentVersions() {
        when(reportRepository.findByReportTypeAndCacheDate(eq("DAILY"), eq(day))).thenReturn(Optional.empty());
        AiDemoModels.ReportResponse response = new AiDemoModels.ReportResponse();
        response.setStatus("OK");
        store.saveReport("DAILY", day, response);

        org.mockito.ArgumentCaptor<AiReportCache> captor =
                org.mockito.ArgumentCaptor.forClass(AiReportCache.class);
        verify(reportRepository).save(captor.capture());
        assertEquals("agentscope-2.0.4-fix-v2", captor.getValue().getEngineVersion());
        assertEquals("fix-v2", captor.getValue().getPromptVersion());
        assertEquals("dataset-v1", captor.getValue().getDatasetVersion());
    }

    @Test
    void qaAndExplainUseSameVersionRule() {
        AiQaCache qa = new AiQaCache();
        qa.setQuestionId("Q1");
        qa.setCacheDate(day);
        qa.setPayload("{\"status\":\"OK\",\"questionId\":\"Q1\"}");
        when(qaRepository.findByQuestionIdAndCacheDate("Q1", day)).thenReturn(Optional.of(qa));
        assertFalse(store.readQaReusable("Q1", day).isPresent(), "旧行无版本不得复用");

        AiExplainCache explain = new AiExplainCache();
        explain.setTargetType("SKU");
        explain.setTargetKey("demo-a");
        explain.setCacheDate(day);
        explain.setChartKey("");
        explain.setPayload("{\"status\":\"OK\"}");
        when(explainRepository.findByTargetTypeAndTargetKeyAndCacheDateAndChartKey(
                any(), any(), any(), any())).thenReturn(Optional.of(explain));
        assertFalse(store.readExplainReusable("SKU", "demo-a", day, "").isPresent());
    }
}
