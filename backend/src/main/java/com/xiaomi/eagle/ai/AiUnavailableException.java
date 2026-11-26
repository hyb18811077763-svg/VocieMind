package com.xiaomi.eagle.ai;

import lombok.Getter;

/** 模型不可用 / 调用失败。type 只用于页面与日志，不含密钥与评论原文。 */
@Getter
public class AiUnavailableException extends RuntimeException {

    private final String type;

    public AiUnavailableException(String type, String message) {
        super(message);
        this.type = type;
    }
}
