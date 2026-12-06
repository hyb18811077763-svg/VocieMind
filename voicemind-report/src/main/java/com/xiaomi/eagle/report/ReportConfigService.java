package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Locale;

/**
 * 报告执行配置冻结与恢复服务（独立微服务版，无 Nacos/Monolith AiConfigManager 强耦合）。
 */
@Slf4j
@Service
public class ReportConfigService {

    private final ReportProperties properties;
    private final ObjectMapper objectMapper;
    private final String defaultModel;
    private final String deepseekApiKey;
    private final String deepseekBaseUrl;

    public ReportConfigService(
            ReportProperties properties,
            ObjectMapper objectMapper,
            @Value("${eagle.ai.deepseek-model:deepseek-chat}") String defaultModel,
            @Value("${eagle.ai.deepseek-api-key:}") String deepseekApiKey,
            @Value("${eagle.ai.deepseek-base-url:https://api.deepseek.com}") String deepseekBaseUrl) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.defaultModel = defaultModel;
        this.deepseekApiKey = deepseekApiKey;
        this.deepseekBaseUrl = deepseekBaseUrl;
    }

    public String getDeepseekApiKey() {
        return deepseekApiKey;
    }

    public String getDeepseekBaseUrl() {
        return deepseekBaseUrl;
    }

    public ReportConfig freeze() {
        String model = hasText(properties.getAnalysisModel()) ? properties.getAnalysisModel().trim() : defaultModel;
        double temperature = properties.getAnalysisTemperature() >= 0 ? properties.getAnalysisTemperature() : 0.2d;
        int maxTokens = properties.getAnalysisMaxTokens() > 0 ? properties.getAnalysisMaxTokens() : 1600;
        String promptVersion = hasText(properties.getPromptVersion())
                ? properties.getPromptVersion().trim() : ReportAnalysisService.PROMPT_VERSION;
        String promptSource = hasText(properties.getPromptSystem()) ? "OVERRIDE" : "LOCAL";
        String prompt = (hasText(properties.getPromptSystem()) ? properties.getPromptSystem() : ReportPrompts.SYSTEM_PROMPT)
                .replace("%MIN_SAMPLE%", String.valueOf(properties.getMinSample()))
                .replace("%DELTA_FLAT%", String.format(Locale.ROOT, "%.1f", properties.getDeltaFlat()));
        String runtimeVersion = "local-v21";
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

    public ReportConfig freezeFor(ReportRun run) {
        ReportConfig cached = restore(run);
        if (cached != null) {
            apply(run, cached);
            return cached;
        }
        ReportConfig fresh = freeze();
        apply(run, fresh);
        return fresh;
    }

    public ReportConfig restore(ReportRun run) {
        String json = run.getConfigSnapshot();
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, ReportConfig.class);
        } catch (Exception e) {
            return null;
        }
    }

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

    private static boolean hasText(String v) {
        return v != null && !v.isBlank();
    }

    private static String trim(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }
}
