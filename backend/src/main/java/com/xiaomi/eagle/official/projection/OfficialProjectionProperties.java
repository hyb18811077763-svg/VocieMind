package com.xiaomi.eagle.official.projection;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 投影/通知/对账用的配置（{@code eagle.nlp.official.projection.*}）。
 *
 * <p>为什么另开一个类而不是往 {@code OfficialNlpProperties} 里加字段：5A 的配置类属于
 * 上一轮交付面，本轮只允许新增文件；两个 {@code @ConfigurationProperties} 前缀嵌套
 * （{@code eagle.nlp.official} 与 {@code eagle.nlp.official.projection}）在 Spring Boot 里是合法的。
 *
 * <p>默认值的选择原则：一切"会写数据"的开关默认关闭或不生效——
 * 通道总开关 {@code eagle.nlp.official.enabled} 默认 false；消费者默认不启动；
 * 索引默认落在隔离（sandbox）前缀，避免测试数据混进正式读别名。
 */
@Data
@Component
@ConfigurationProperties(prefix = "eagle.nlp.official.projection")
public class OfficialProjectionProperties {

    /** 单次 _bulk 上限；与 EsProperties.syncBatchSize 对齐，过大只会放大超时影响面。 */
    private int projectionBatchSize = 500;
    /** 投影租约（秒）：进程被杀后最多这么久被别人接管。 */
    private int leaseSeconds = 120;
    /** 单条消息允许的整批重试轮数（按文档粒度，只重试失败项）。 */
    private int bulkRetryRounds = 2;
    private int maxAttempts = 6;
    private long retryBackoffSeconds = 15L;
    /** 通知派发扫描间隔。 */
    private long scanIntervalMs = 3000L;
    private int scanMaxPerRound = 200;
    /** 消息合并上限：一次消费最多合并多少个不同 commentKey（防止单条消息拖死整个批次）。 */
    private int mergeMaxKeys = 500;

    /** 月度物理索引前缀：真实名 = prefix + "-" + yyyyMM（Asia/Shanghai）。 */
    private String indexPrefix = "eagle-mvp-reviews-official-v2";
    /** 读别名（同时指向所有月度索引）；写永远写具体月度索引，保证路由可预测。 */
    private String readAlias = "eagle-mvp-reviews-official";
    /** true=索引落在隔离测试前缀（默认），false=正式前缀。 */
    private boolean sandbox = true;
    /** 官方通道专用 mapping 的 schema 版本，进 _meta 做归属校验。 */
    private int schemaVersion = 2;
    private boolean refreshAfterWrite = false;

    // ---------------------------------------------------------------- MQ

    private String nameServer = "127.0.0.1:9876";
    private String producerGroup = "voicemind-index-project-producer";
    /** 与采集 topic 完全分开：采集是 voicemind-crawl-result / voicemind-caifeng-v3。 */
    private String topic = "voicemind-index-project";
    private String consumerGroup = "voicemind-index-project-v1";
    /** 默认不消费：通道未联调时让消息堆在 broker 里，也不会有人偷偷写 ES。 */
    private boolean consumersEnabled = false;
    private int consumeThreads = 2;
    private int maxReconsumeTimes = 5;

    // ---------------------------------------------------------------- 对账

    /** 月度对账开关（默认开：只读巡检 + 只重登状态，绝不写 ES）。 */
    private boolean reconcileEnabled = true;
    /** 自动重登（只改 Mongo 状态）：默认开，因为它是唯一能自愈"漏投"的手段。 */
    private boolean reconcileAutoCompensate = true;
    private int reconcileLimit = 5000;
    /** 对账限定数据集；空 = 全部官方数据集。 */
    private String reconcileDatasetKey;
    /** 月度双向巡检；默认每月 1 日 03:20（Asia/Shanghai），避开业务高峰与日报生成。 */
    private String reconcileCron = "0 20 3 1 * ?";

    /** 实际写出的索引前缀（sandbox 时加 -sandbox，避免和正式索引共用名字）。 */
    public String effectiveIndexPrefix() {
        return sandbox ? indexPrefix + "-sandbox" : indexPrefix;
    }

    public String effectiveReadAlias() {
        return sandbox ? readAlias + "-sandbox" : readAlias;
    }

    public long leaseMs() {
        return Math.max(1, leaseSeconds) * 1000L;
    }
}
