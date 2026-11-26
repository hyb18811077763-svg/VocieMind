package com.xiaomi.eagle.official;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 官方 NLP 正式结果通道配置（{@code eagle.nlp.official.*}）。
 *
 * <p>默认关闭。关闭时 open-api 仍然注册（便于运维探活），但拒绝接收，
 * 避免"以为开着、结果写进了另一个数据集"的静默错误。
 */
@Data
@Component
@ConfigurationProperties(prefix = "eagle.nlp.official")
public class OfficialNlpProperties {

    /** 总开关，默认关：上游未联调时不让新通道影响既有统计口径。 */
    private boolean enabled = false;
    /** 官方数据集固定形状 ds:&lt;industry&gt;:official，旧导入入口拒绝写这个前缀。 */
    private String datasetKey = "ds:美妆:official";
    private String industry = "美妆";
    /** 单次 open-api 上限，防止一个请求打爆 Mongo 连接池。 */
    private int batchMaxItems = 500;
    /** 投影租约（本轮只把值写进 syncTask，等投影层消费）。 */
    private int leaseSeconds = 120;
    private int maxAttempts = 6;
    private long retryBackoffSeconds = 15L;
    /** 逗号分隔；为空时拒绝所有请求（fail-closed，绝不默认放行）。 */
    private String apiKeys = "";
    /** 空则回退 EAGLE_REPORT_MONGODB_URI，与 report / nlp.publish 同源。 */
    private String mongodbUri = "";
    private String mongodbDatabase = "eagle";
    private String mongodbCollection = "official_nlp_docs";
    /** 补偿登记时允许的最大重投次数，用于告警阈值（不做自动死信）。 */
    private int ingestRetryWarn = 3;
}
