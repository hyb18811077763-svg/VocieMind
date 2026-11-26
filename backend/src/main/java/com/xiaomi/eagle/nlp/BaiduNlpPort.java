package com.xiaomi.eagle.nlp;

import java.util.List;

/**
 * 百度通用 NLP 适配端口：整句情感 + 置信度 + 评论观点。
 *
 * <p>选择官方 HTTP API 而不是 Java SDK：只用到 sentiment_classify / comment_tag 两个接口，
 * 直接用 HTTP 少一个依赖、免去 SDK 内部 HttpClient 与项目连接池的版本冲突；
 * 接口地址走配置，正式开通后只改凭证与开关。官方入口 https://github.com/Baidu-AIP/java-sdk
 *
 * <p>异常分两类，语义完全不同：
 * <ul>
 *   <li>{@link NotConfigured}：没开开关或缺凭证 → 任务停 WAITING_BAIDU，绝不写成中性；</li>
 *   <li>{@link Technical}：认证失败/限流/超时/返回不可解析 → 有限重试，仍失败记 FAILED 或待处理。</li>
 * </ul>
 */
public interface BaiduNlpPort {

    /** 评论观点：观点标签 + 原文证据 + 极性。 */
    record Opinion(String tag, String evidence, String polarity) {
    }

    /** 一次判定：情感（-1 差评 / 0 中评 / 1 好评）、置信度、观点列表。 */
    record BaiduJudgement(int sentiment, String label, double confidence, List<Opinion> opinions, String raw) {
    }

    class NotConfigured extends RuntimeException {
        public NotConfigured(String message) {
            super(message);
        }
    }

    /**
     * 技术故障：认证失败/限流/超时/5xx/返回不可解析。
     *
     * <p>必须能和「语义不确定」区分开：调用不通不是评论没观点。
     * {@link #kind()} 给出可审计的故障类别，调度器据此重试/失败，不进语义复核。
     */
    class Technical extends RuntimeException {

        public static final String TIMEOUT = "TIMEOUT";
        public static final String HTTP_5XX = "HTTP_5XX";
        public static final String AUTH = "AUTH";
        public static final String RATE_LIMIT = "RATE_LIMIT";
        public static final String TRANSPORT = "TRANSPORT";
        public static final String MALFORMED = "MALFORMED";
        public static final String UNKNOWN = "UNKNOWN";

        public Technical(String message, Throwable cause) {
            super(message, cause);
        }

        public Technical(String message) {
            super(message);
        }

        /** 故障类别；只从异常类型/消息判定，不含任何凭证。 */
        public String kind() {
            Throwable cause = getCause();
            if (cause instanceof java.net.SocketTimeoutException
                    || cause instanceof java.net.http.HttpTimeoutException) {
                return TIMEOUT;
            }
            String message = getMessage() == null ? "" : getMessage();
            if (message.contains("HTTP 5") || message.toLowerCase(java.util.Locale.ROOT).contains("timeout")) {
                return message.contains("HTTP 5") ? HTTP_5XX : TIMEOUT;
            }
            if (message.contains("错误码 110") || message.contains("错误码 111")
                    || message.contains("错误码 100") || message.contains("错误码 216")
                    || message.contains("HTTP 401") || message.contains("HTTP 403")
                    || message.contains("取 token 失败")) {
                return AUTH;
            }
            if (message.contains("错误码 17") || message.contains("错误码 18")
                    || message.contains("错误码 4")) {
                return RATE_LIMIT;
            }
            if (message.contains("结构不符") || message.contains("枚举无效") || message.contains("非 JSON")) {
                return MALFORMED;
            }
            if (cause instanceof java.io.IOException) {
                return TRANSPORT;
            }
            return UNKNOWN;
        }
    }

    boolean configured();

    BaiduJudgement analyze(String content);
}
