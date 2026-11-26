package com.xiaomi.eagle.ai.prompt;

import java.time.Instant;

/**
 * 一次请求使用的完整配置快照：提示词 + 运行参数 + 两份内容哈希 + 生效版本。
 *
 * <p>不可变；请求开始后即使远端推送新版本，本对象也不变。
 * {@code effectiveConfigVersion} 是写进缓存与运行记录的唯一标识，等价于
 * 「实际用了哪份提示词和哪组参数」。
 *
 * @param promptsSource 提示词来源：LOCAL / NACOS_CLIENT
 * @param runtimeSource 运行参数来源：LOCAL / NACOS_CLIENT
 */
public record AiConfigSnapshot(AiPromptBundle promptBundle,
                               AiRuntimeSettings runtimeSettings,
                               String promptContentHash,
                               String runtimeContentHash,
                               String effectiveConfigVersion,
                               String promptsSource,
                               String runtimeSource,
                               Instant appliedAt) {

    public static final String SOURCE_LOCAL = "LOCAL";
    public static final String SOURCE_NACOS = "NACOS_CLIENT";

    public String promptDeclaredVersion() {
        return promptBundle == null ? null : promptBundle.version();
    }

    public String runtimeDeclaredVersion() {
        return runtimeSettings == null ? null : runtimeSettings.version();
    }

    public boolean promptsFromNacos() {
        return SOURCE_NACOS.equals(promptsSource);
    }

    public boolean runtimeFromNacos() {
        return SOURCE_NACOS.equals(runtimeSource);
    }
}
