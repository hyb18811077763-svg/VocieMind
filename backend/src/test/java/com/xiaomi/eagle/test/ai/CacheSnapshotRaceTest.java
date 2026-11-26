package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.AiCacheStore;
import com.xiaomi.eagle.ai.AiDemoModels;
import com.xiaomi.eagle.ai.AiGenerationVersion;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.config.NacosAiProperties;
import com.xiaomi.eagle.entity.AiReportCache;
import com.xiaomi.eagle.repository.AiExplainCacheRepository;
import com.xiaomi.eagle.repository.AiQaCacheRepository;
import com.xiaomi.eagle.repository.AiReportCacheRepository;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import com.xiaomi.eagle.dto.ViewModels;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 缓存版本竞态：生成期间切版本时，旧请求写回的仍是旧版本；
 * 新版本不能命中旧行；GET 展示接口仍可读旧缓存（不触发模型）。
 */
class CacheSnapshotRaceTest {

    private final Map<String, AiReportCache> rows = new HashMap<>();
    private final AtomicReference<String> currentRowKey = new AtomicReference<>();

    private AiCacheStore store() {
        AiReportCacheRepository repo = mock(AiReportCacheRepository.class);
        when(repo.findByReportTypeAndCacheDate(any(), any())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0) + "|" + invocation.getArgument(1);
            return Optional.ofNullable(rows.get(key));
        });
        when(repo.save(any(AiReportCache.class))).thenAnswer(invocation -> {
            AiReportCache row = invocation.getArgument(0);
            String key = row.getReportType() + "|" + row.getCacheDate();
            rows.put(key, row);
            currentRowKey.set(key);
            return row;
        });
        BeautyDemoDatasetService dataset = mock(BeautyDemoDatasetService.class);
        ViewModels.DatasetView view = mock(ViewModels.DatasetView.class);
        when(view.getDatasetVersion()).thenReturn("dataset-v1");
        when(dataset.current()).thenReturn(view);
        return new AiCacheStore(repo, mock(AiQaCacheRepository.class),
                mock(AiExplainCacheRepository.class), new AiProperties(), dataset);
    }

    private AiConfigManager manager() {
        return new AiConfigManager(new AiProperties(), new NacosAiProperties(),
                AiConfigManager.loadLocalPrompts());
    }

    @Test
    void rowIsWrittenWithRequestVersionNotLaterGlobalVersion() {
        AiCacheStore store = store();
        AiConfigManager manager = manager();
        manager.applyPrompts(prompts("prompt-v1", "角色V1"));
        var snapshotV1 = manager.current();
        AiGenerationVersion v1 = store.currentVersion(snapshotV1);

        manager.applyPrompts(prompts("prompt-v2", "角色V2"));
        AiGenerationVersion v2 = store.currentVersion(manager.current());

        AiDemoModels.ReportResponse payload = AiDemoModels.ReportResponse.builder()
                .status("OK").build();
        store.saveReport("DAILY", LocalDate.of(2026, 11, 13), payload, v1);

        AiReportCache row = rows.get("DAILY|2026-11-13");
        assertEquals(v1.promptVersion(), row.getPromptVersion(), "必须写请求使用的版本");
        assertEquals("dataset-v1", row.getDatasetVersion());

        assertTrue(store.readReportReusable("DAILY", LocalDate.of(2026, 11, 13), v2).isEmpty(),
                "V2 不能命中 V1 生成的缓存");
        assertTrue(store.readReportReusable("DAILY", LocalDate.of(2026, 11, 13), v1).isPresent(),
                "同一版本仍可复用");
        assertTrue(store.readReport("DAILY", LocalDate.of(2026, 11, 13)).isPresent(),
                "GET 展示不校验版本，仍能读旧缓存");
    }

    private String prompts(String version, String role) {
        return """
                schemaVersion: 1
                version: "%s"
                prompts:
                  agent: {role: "%s", guidance: "指导", examples: ""}
                  analysis: {role: "分析", guidance: "分析指导", examples: ""}
                """.formatted(version, role);
    }
}
