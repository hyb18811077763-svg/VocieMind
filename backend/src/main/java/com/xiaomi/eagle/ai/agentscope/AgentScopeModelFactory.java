package com.xiaomi.eagle.ai.agentscope;

import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.prompt.AiConfigSnapshot;
import com.xiaomi.eagle.ai.prompt.AiRuntimeSettings;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekFormatter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 唯一的模型构造入口：所有 AgentScope 模型都从这里出，不散落 HttpClient。
 *
 * <p>URL 规范化只在这一处做：DeepSeek 基址可能是 {@code https://api.deepseek.com}，
 * 也可能带 {@code /v1}；endpointPath 默认 {@code /v1/chat/completions}。
 * 先把 base 末尾的 / 和 /v1 去掉，再拼 endpoint，避免出现 {@code /v1/v1/chat/completions}。
 */
@Component
@RequiredArgsConstructor
public class AgentScopeModelFactory {

    private final AiProperties properties;

    /** 没配 key 时不打模型；应用照常启动，回答走 rule。 */
    public boolean configured() {
        return StringUtils.hasText(properties.getApiKey())
                && StringUtils.hasText(properties.getBaseUrl())
                && StringUtils.hasText(properties.getModel());
    }

    /** 兼容入口：没有请求快照时用本地默认模型参数。 */
    public OpenAIChatModel create() {
        return create(null);
    }

    /**
     * 按本次请求的配置快照构造模型：model/temperature/maxOutputTokens 来自快照；
     * apiKey/baseUrl/endpointPath 仍来自环境变量与本地配置，远端不能改。
     */
    public OpenAIChatModel create(AiConfigSnapshot snapshot) {
        return create(snapshot, null);
    }

    /**
     * 按请求快照构造模型，并允许为「需求理解」等独立阶段覆盖模型名。
     * 覆盖只影响模型名，apiKey/baseUrl/endpoint 仍只来自环境变量。
     */
    public OpenAIChatModel create(AiConfigSnapshot snapshot, String modelOverride) {
        if (!configured()) {
            return null;
        }
        AiRuntimeSettings runtime = snapshot == null ? null : snapshot.runtimeSettings();
        String model = modelOverride != null && !modelOverride.isBlank()
                ? modelOverride.trim()
                : (runtime == null ? properties.getModel() : runtime.model());
        double temperature = runtime == null ? properties.getTemperature() : runtime.temperature();
        int maxTokens = runtime == null ? properties.getMaxOutputTokens() : runtime.maxOutputTokens();
        return OpenAIChatModel.builder()
                .apiKey(properties.getApiKey())
                .modelName(model)
                .baseUrl(normalizeBase(properties.getBaseUrl()))
                .endpointPath(normalizePath(properties.getEndpointPath()))
                .formatter(new DeepSeekFormatter())
                .stream(false)
                .generateOptions(GenerateOptions.builder()
                        .temperature(temperature)
                        .maxTokens(maxTokens)
                        .stream(false)
                        .build())
                .build();
    }

    /** 去掉结尾斜杠和 /v1，返回纯 host(+path 前缀)。 */
    public static String normalizeBase(String raw) {
        String base = raw == null ? "" : raw.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.endsWith("/v1")) {
            base = base.substring(0, base.length() - 3);
        }
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }

    /** endpoint 必须以 / 开头；空值时回默认 completion 路径。 */
    public static String normalizePath(String raw) {
        String path = raw == null ? "" : raw.trim();
        if (path.isEmpty()) {
            return "/v1/chat/completions";
        }
        return path.startsWith("/") ? path : "/" + path;
    }

    /** 只读状态：不暴露 key，只回模型名和是否可用。 */
    public String modelName() {
        return properties.getModel();
    }
}
