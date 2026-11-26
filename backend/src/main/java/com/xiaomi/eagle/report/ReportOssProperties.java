package com.xiaomi.eagle.report;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 报告 PDF 对象存储配置（阿里云 OSS，私有桶）。
 *
 * <p>约定：
 * <ul>
 *   <li>只在 {@code enabled=true} 且 bucket/密钥齐全时才真正启用文件任务；</li>
 *   <li>密钥只从环境变量注入（{@code EAGLE_REPORT_OSS_ACCESS_KEY_ID} 或 {@code OSS_ACCESS_KEY_ID}），
 *       绝不写进代码、配置或日志；</li>
 *   <li>{@code prefix} 默认 {@code reports/}，验收隔离用 {@code reports/_smoke/}。</li>
 * </ul>
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "eagle.report.oss")
public class ReportOssProperties {

    /** 文件任务总开关；false 时在线报告照常，接口返回 NOT_CONFIGURED。 */
    private boolean enabled = false;

    /** 私有桶名。 */
    private String bucket = "";

    /** 地域，V4 签名必须（如 cn-beijing）。 */
    private String region = "";

    /** 访问端点，如 https://oss-cn-beijing.aliyuncs.com。 */
    private String endpoint = "";

    /** 对象前缀。 */
    private String prefix = "reports/";

    /** 访问密钥（环境变量注入，缺一不可）。 */
    private String accessKeyId = "";
    private String accessKeySecret = "";

    /** 预签名有效期（秒），默认 5 分钟。 */
    private long presignSeconds = 300;

    /** 连接/读写超时。 */
    private int timeoutMs = 5000;

    /** 是否已具备可用配置：开关打开 + 桶/地域/端点/密钥齐全。 */
    public boolean isConfigured() {
        return enabled && hasText(bucket) && hasText(region) && hasText(endpoint)
                && hasText(accessKeyId) && hasText(accessKeySecret);
    }

    /** 去掉多余斜杠，保证拼出来的对象键唯一且稳定。 */
    public String normalizedPrefix() {
        String value = hasText(prefix) ? prefix.trim() : "reports/";
        if (!value.endsWith("/")) {
            value = value + "/";
        }
        return value;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
