package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.prompt.AiConfigManager;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.prompt.AiPromptBundle;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Locale;

/**
 * 冻结 / 取回日报执行配置。
 *
 * <p>规则：
 * <ul>
 *   <li>每轮第一次分析前冻结一次，写入 {@code report_run}；</li>
 *   <li>同一轮的重试直接用内存里的冻结值，不回读 Nacos；</li>
 *   <li>任务被接管后继续跑同一执行时，从 {@code report_run.config_snapshot} 取回原版本；</li>
 *   <li>Nacos 关闭或初始化失败时，用本地 {@code application.yml} + 内置提示词兜底，不会因为配置中心不可用而跑不出日报。</li>
 * </ul>
 *
 * <p>模型参数以「冻结值」构造 {@link AiConfigSnapshot} 传给模型层，
 * 这样即使热更新把 model 从 deepseek-chat 换成别的，本轮重试仍然用起始版本。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportConfigService {

    private final ReportProperties properties;
    private final AiProperties aiProperties;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<AiConfigManager> configManager;

    /** 新冻结一份配置（不落库；调用方随后 {@link #apply}）。 */
    public ReportConfig freeze() {
        AiConfigSnapshot live = live();
        AiRuntimeSettings runtime = live == null ? null : live.runtimeSettings();

        String model = hasText(properties.getAnalysisModel())
                ? properties.getAnalysisModel().trim()
                : runtime != null ? runtime.model() : aiProperties.getModel();
        double temperature = properties.getAnalysisTemperature() >= 0
                ? properties.getAnalysisTemperature()
                : runtime != null ? runtime.temperature() : aiProperties.getTemperature();
        int maxTokens = properties.getAnalysisMaxTokens() > 0
                ? properties.getAnalysisMaxTokens()
                : runtime != null ? runtime.maxOutputTokens() : aiProperties.getMaxOutputTokens();

        String promptVersion = hasText(properties.getPromptVersion())
                ? properties.getPromptVersion().trim() : ReportAnalysisService.PROMPT_VERSION;
        String promptSource;
        String prompt;
        if (hasText(properties.getPromptSystem())) {
            prompt = properties.getPromptSystem();
            promptSource = "OVERRIDE";
        } else {
            prompt = ReportPrompts.SYSTEM_PROMPT;
            promptSource = live == null ? "LOCAL" : live.promptsSource();
        }
        prompt = prompt.replace("%MIN_SAMPLE%", String.valueOf(properties.getMinSample()))
                .replace("%DELTA_FLAT%", String.format(Locale.ROOT, "%.1f", properties.getDeltaFlat()));

        String runtimeVersion = runtime == null ? AiRuntimeSettings.LOCAL_VERSION : runtime.version();
        String configVersion = "rptcfg-" + promptVersion
                + "|model=" + model
                + "|t=" + trim(temperature)
                + "|mt=" + maxTokens
                + "|timeout=" + properties.getAnalysisTimeoutMs()
                + "|att=" + Math.max(properties.getAnalysisAttempts(), 1)
                + "|min=" + properties.getMinSample()
                + "|trend=" + properties.getTrendDays()
                + "|delta=" + trim(properties.getDeltaFlat())
                + "|tol=" + trim(properties.getRateTolerance())
                + "|rt=" + runtimeVersion;

        return new ReportConfig(configVersion, promptVersion, promptSource, model, temperature, maxTokens,
                properties.getAnalysisTimeoutMs(), Math.max(properties.getAnalysisAttempts(), 1),
                properties.getMinSample(), properties.getTrendDays(), properties.getDeltaFlat(),
                properties.getRateTolerance(), prompt, runtimeVersion);
    }

    /** 已有冻结配置就取回（接管/续跑），否则冻结并落库。 */
    public ReportConfig freezeFor(ReportRun run) {
        ReportConfig cached = restore(run);
        if (cached != null) {
            log.info("report run {} reuse frozen config {}", run.getRunId(), cached.configVersion());
            apply(run, cached);
            return cached;
        }
        ReportConfig fresh = freeze();
        apply(run, fresh);
        log.info("report run {} freeze config {} prompt={}", run.getRunId(), fresh.configVersion(),
                fresh.promptVersion());
        return fresh;
    }

    /** 从执行记录取回冻结配置；老执行没有这一列时返回 null。 */
    public ReportConfig restore(ReportRun run) {
        String json = run.getConfigSnapshot();
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, ReportConfig.class);
        } catch (Exception e) {
            log.warn("report run {} config snapshot unreadable: {}", run.getRunId(), e.getMessage());
            return null;
        }
    }

    /** 把冻结配置写进执行记录字段（调用方负责保存）。 */
    public void apply(ReportRun run, ReportConfig config) {
        run.setConfigVersion(config.configVersion());
        run.setPromptVersion(config.promptVersion());
        run.setModelVersion(config.modelName());
        try {
            run.setConfigSnapshot(objectMapper.writeValueAsString(config));
        } catch (Exception e) {
            throw new IllegalStateException("日报配置序列化失败", e);
        }
    }

    /**
     * 冻结配置 → 模型层快照。
     *
     * <p>提示词是显式传参的，这里的 bundle 只为让模型层拿到 model/temperature/maxTokens。
     */
    public AiConfigSnapshot snapshotOf(ReportConfig config) {
        AiPromptBundle bundle = new AiPromptBundle(AiPromptBundle.SCHEMA_VERSION, config.promptVersion(),
                "", "", "", "", "", "");
        AiRuntimeSettings runtime = new AiRuntimeSettings(
                config.runtimeVersion(), "agentscope", true, config.modelName(),
                config.temperature(), config.maxOutputTokens(), config.timeoutMs(),
                config.timeoutMs() + 5_000L, 0, 1, 1, 2_000);
        return new AiConfigSnapshot(bundle, runtime, null, null, config.configVersion(),
                config.promptSource(), "FROZEN", Instant.now());
    }

    private AiConfigSnapshot live() {
        AiConfigManager manager = configManager.getIfAvailable();
        if (manager == null) {
            return null;
        }
        try {
            return manager.current();
        } catch (RuntimeException e) {
            log.warn("report config fallback to local: {}", e.getMessage());
            return null;
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String trim(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }
}
