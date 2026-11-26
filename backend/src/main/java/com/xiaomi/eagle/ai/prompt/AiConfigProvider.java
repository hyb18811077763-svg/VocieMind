package com.xiaomi.eagle.ai.prompt;

/** 配置快照读取入口。生产实现是 {@link AiConfigManager}，测试可注入固定快照。 */
public interface AiConfigProvider {

    AiConfigSnapshot current();
}
