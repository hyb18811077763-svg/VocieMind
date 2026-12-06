package com.xiaomi.eagle.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Nacos 连接与订阅配置，前缀 {@code eagle.nacos}。
 *
 * <p>只放连接身份和两个 Data ID；提示词/运行参数正文都在 Nacos，不在本地 yml。
 * 账号密码只能来自环境变量，本类不提供默认值，也不参与状态接口输出。
 *
 * <p>默认关闭：不创建客户端、不连接任何远端，应用与完全没接 Nacos 时一致。
 */
@Data
@Component
@ConfigurationProperties(prefix = "eagle.nacos")
public class NacosAiProperties {

    private boolean enabled = false;
    /** 例如 127.0.0.1:8848；启用时必填。 */
    private String serverAddr;
    /** 专用 Namespace ID（不是显示名称）；启用时必填。 */
    private String namespace;
    private String group = "EAGLE_AI";
    private String promptsDataId = "eagle-ai-prompts.yaml";
    private String runtimeDataId = "eagle-ai-runtime.yaml";
    private String username;
    private String password;
    private long fetchTimeoutMs = 2000L;

    /**
     * 启用时的必填项检查。返回 null 表示可用，否则返回受控状态码。
     * 不允许「启用但地址为空」时悄悄连到本机 public 空间。
     */
    public String bootstrapProblem() {
        if (!enabled) {
            return null;
        }
        if (!StringUtils.hasText(serverAddr) || !StringUtils.hasText(namespace)) {
            return "LOCAL_BOOTSTRAP_INVALID";
        }
        if (fetchTimeoutMs < 500 || fetchTimeoutMs > 5000) {
            return "LOCAL_BOOTSTRAP_INVALID";
        }
        return null;
    }

    public long effectiveTimeoutMs() {
        return Math.max(500L, Math.min(5000L, fetchTimeoutMs));
    }
}
