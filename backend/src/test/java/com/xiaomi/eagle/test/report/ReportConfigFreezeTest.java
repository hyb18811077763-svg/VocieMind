package com.xiaomi.eagle.test.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.report.ReportConfig;
import com.xiaomi.eagle.report.ReportConfigService;
import com.xiaomi.eagle.report.ReportProperties;
import com.xiaomi.eagle.report.ReportRun;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ② 配置冻结：一次执行第一次调用模型前定版，重试与接管都用这一版；
 * 下一轮才读新配置。没有 Nacos 时用本地默认值兜底。
 */
class ReportConfigFreezeTest {

    private ReportProperties properties() {
        ReportProperties properties = new ReportProperties();
        properties.setAnalysisAttempts(2);
        properties.setAnalysisTimeoutMs(15_000L);
        properties.setMinSample(20);
        properties.setDeltaFlat(0.2d);
        properties.setRateTolerance(0.6d);
        return properties;
    }

    private AiProperties aiProperties() {
        AiProperties ai = new AiProperties();
        ai.setModel("deepseek-chat");
        return ai;
    }

    private ReportConfigService service(ReportProperties properties) {
        ObjectProvider<com.xiaomi.eagle.ai.prompt.AiConfigManager> provider =
                new StaticListableBeanFactory().getBeanProvider(com.xiaomi.eagle.ai.prompt.AiConfigManager.class);
        return new ReportConfigService(properties, aiProperties(), new ObjectMapper(), provider);
    }

    /** 没有配置中心时用本地默认值：模型、阈值、提示词都要能定版。 */
    @Test
    void freezesLocalDefaultsWhenConfigCenterUnavailable() {
        ReportConfig config = service(properties()).freeze();

        assertEquals("deepseek-chat", config.modelName());
        assertEquals(2, config.attempts());
        assertEquals(20, config.minSample());
        assertEquals(0.2d, config.deltaFlat());
        assertEquals("LOCAL", config.promptSource());
        assertEquals("report-analysis-v1", config.promptVersion());
        assertTrue(config.systemPrompt().contains("0.2"), "提示词里要写入冻结的持平阈值");
        assertTrue(config.systemPrompt().contains("20"), "提示词里要写入冻结的样本下限");
        assertTrue(config.configVersion().contains("model=deepseek-chat"));
        assertTrue(config.configVersion().contains("min=20"));
    }

    /** 冻结值写进执行记录，接管时取回同一份；改配置只影响下一轮。 */
    @Test
    void reusesFrozenConfigForSameRunAndUsesNewOneForNextRun() {
        ReportProperties properties = properties();
        ReportConfigService service = service(properties);
        ReportRun run = new ReportRun();
        run.setRunId("run-1");

        ReportConfig first = service.freezeFor(run);
        assertNotNull(run.getConfigSnapshot());
        assertEquals(first.configVersion(), run.getConfigVersion());
        assertEquals("report-analysis-v1", run.getPromptVersion());
        assertEquals("deepseek-chat", run.getModelVersion());

        // 模拟运维热更新：模型、阈值、提示词版本都变了
        properties.setAnalysisModel("deepseek-reasoner");
        properties.setDeltaFlat(1.0d);
        properties.setPromptVersion("report-analysis-v2");

        ReportConfig restored = service.freezeFor(run);
        assertEquals(first.configVersion(), restored.configVersion(), "同一轮重试必须用起始版本");
        assertEquals(first.modelName(), restored.modelName());
        assertEquals(first.deltaFlat(), restored.deltaFlat());

        ReportConfig next = service.freezeFor(new ReportRun());
        assertNotEquals(first.configVersion(), next.configVersion(), "新一轮才用新配置");
        assertEquals("deepseek-reasoner", next.modelName());
        assertEquals("report-analysis-v2", next.promptVersion());
    }

    /** 模型层收到的是冻结后的参数，不回读可变配置。 */
    @Test
    void modelSnapshotCarriesFrozenParameters() {
        ReportProperties properties = properties();
        properties.setAnalysisModel("deepseek-chat");
        properties.setAnalysisTemperature(0.3d);
        properties.setAnalysisMaxTokens(1024);
        ReportConfig config = service(properties).freeze();

        AiConfigSnapshot snapshot = service(properties).snapshotOf(config);
        assertEquals("deepseek-chat", snapshot.runtimeSettings().model());
        assertEquals(0.3d, snapshot.runtimeSettings().temperature());
        assertEquals(1024, snapshot.runtimeSettings().maxOutputTokens());
        assertEquals(config.configVersion(), snapshot.effectiveConfigVersion());
    }

    /** 老执行记录没有配置快照：restore 返回 null，由调用方重新冻结。 */
    @Test
    void restoreReturnsNullWhenNothingFrozen() {
        assertNull(service(properties()).restore(new ReportRun()));
    }
}
