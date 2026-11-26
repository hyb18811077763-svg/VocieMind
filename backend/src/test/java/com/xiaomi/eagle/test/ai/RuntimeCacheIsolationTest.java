package com.xiaomi.eagle.test.ai;

import com.xiaomi.eagle.ai.AiCacheStore;
import com.xiaomi.eagle.ai.AiDemoModels;
import com.xiaomi.eagle.ai.AiGenerationVersion;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.config.NacosAiProperties;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.entity.AiReportCache;
import com.xiaomi.eagle.repository.AiExplainCacheRepository;
import com.xiaomi.eagle.repository.AiQaCacheRepository;
import com.xiaomi.eagle.repository.AiReportCacheRepository;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 运行参数改变（模型/温度/输出上限）必须让 POST 生成缓存失效，但不清库：
 * 旧结果仍能被 GET 读到，回滚到旧配置后同版本缓存可以复用。
 */
class RuntimeCacheIsolationTest {

    private final Map<String, AiReportCache> rows = new HashMap<>();

    private AiCacheStore store() {
        AiReportCacheRepository repo = mock(AiReportCacheRepository.class);
        when(repo.findByReportTypeAndCacheDate(any(), any())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0) + "|" + invocation.getArgument(1);
            return Optional.ofNullable(rows.get(key));
        });
        when(repo.save(any(AiReportCache.class))).thenAnswer(invocation -> {
            AiReportCache row = invocation.getArgument(0);
            rows.put(row.getReportType() + "|" + row.getCacheDate(), row);
            return row;
        });
        BeautyDemoDatasetService dataset = mock(BeautyDemoDatasetService.class);
        ViewModels.DatasetView view = mock(ViewModels.DatasetView.class);
        when(view.getDatasetVersion()).thenReturn("dataset-v1");
        when(dataset.current()).thenReturn(view);
        return new AiCacheStore(repo, mock(AiQaCacheRepository.class),
                mock(AiExplainCacheRepository.class), new AiProperties(), dataset);
    }

    @Test
    void runtimeChangeInvalidatesPostCacheButKeepsOldRows() {
        AiCacheStore store = store();
        AiConfigManager manager = new AiConfigManager(new AiProperties(), new NacosAiProperties(),
                AiConfigManager.loadLocalPrompts());
        manager.applyRuntime(runtime("runtime-v1", 0.0, 512));
        AiGenerationVersion v1 = store.currentVersion(manager.current());
        LocalDate day = LocalDate.of(2026, 11, 13);
        store.saveReport("DAILY", day, AiDemoModels.ReportResponse.builder().status("OK").build(), v1);

        // 只改 temperature/maxOutputTokens：内容哈希变化 → effective 版本变化 → 保守失效
        manager.applyRuntime(runtime("runtime-v2", 0.8, 2048));
        AiGenerationVersion v2 = store.currentVersion(manager.current());
        assertNotEquals(v1.promptVersion(), v2.promptVersion());
        assertTrue(store.readReportReusable("DAILY", day, v2).isEmpty());
        assertTrue(store.readReport("DAILY", day).isPresent(), "旧行不删，GET 仍可展示");

        // 回滚到旧配置：同版本缓存重新可复用
        manager.applyRuntime(runtime("runtime-v1", 0.0, 512));
        AiGenerationVersion rolledBack = store.currentVersion(manager.current());
        assertTrue(store.readReportReusable("DAILY", day, rolledBack).isPresent());
    }

    private String runtime(String version, double temperature, int maxTokens) {
        return """
                schemaVersion: 1
                version: "%s"
                runtime:
                  provider: agentscope
                  agentEnabled: true
                  model: deepseek-chat
                  temperature: %.1f
                  maxOutputTokens: %d
                  modelBudgetMs: 20000
                  requestTimeoutMs: 25000
                  maxToolCalls: 3
                  maxModelCalls: 4
                  historyTurns: 10
                  historyChars: 20000
                """.formatted(version, temperature, maxTokens);
    }
}
