package com.xiaomi.eagle.collect.micrawler;

/**
 * 采集失败：带结构化原因码，结果消息原样带回去，运维不需要看日志猜。
 */
public class CollectSourceException extends RuntimeException {

    private final String code;

    public CollectSourceException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
