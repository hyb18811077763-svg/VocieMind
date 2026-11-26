package com.xiaomi.eagle.nlp;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** NLP 调度配置（{@code eagle.nlp.*}）。
 *
 * <p>百度默认关闭：没有账号/凭证时不能把「调不通」当成「语义不确定」，
 * 合格记录会停在 WAITING_BAIDU 等配置，而不是被写成中性或空标签。
 */
@Data
@Component
@ConfigurationProperties(prefix = "eagle.nlp")
public class NlpProperties {

    private boolean enabled = false;
    private long dispatchIntervalMs = 60_000L;
    private int maxTasksPerRound = 20;
    private String govDatabase = "voicemind_gov";
    private String govTable = "gov_comment";
    private String hiveUrl = "jdbc:hive2://127.0.0.1:10000/default";
    private int hiveTimeoutSeconds = 20;
    /** 低于该置信度转复核；百度真实返回后用样本校准，不写死在代码里。 */
    private double minConfidence = 0.75;
    private Baidu baidu = new Baidu();
    private Review review = new Review();
    private Publish publish = new Publish();

    @Data
    public static class Baidu {
        private boolean enabled = false;
        private String apiKey = "";
        private String secretKey = "";
        private String baseUrl = "https://aip.baidubce.com";
        private int timeoutMs = 5000;
        private int maxRetries = 2;
        private int qps = 2;
    }

    @Data
    public static class Review {
        private int maxTokens = 900;
        private int timeoutSeconds = 40;
        private String promptVersion = "nlp-review-v1";
    }

    @Data
    public static class Publish {
        /** 隔离测试数据集：不污染 ds:美妆:demo 的正式统计口径。 */
        private String datasetKey = "ds:\u7f8e\u5986:nlp-test";
        private String mongodbUri = "";
        private String mongodbDatabase = "eagle";
        private String mongodbCollection = "nlp_result_docs";
        private String batchNoPrefix = "NLP";
    }
}
