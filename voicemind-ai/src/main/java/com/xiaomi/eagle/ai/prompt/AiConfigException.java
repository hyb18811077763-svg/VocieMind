package com.xiaomi.eagle.ai.prompt;

/**
 * 配置解析/校验失败：只带受控错误码和一句安全说明，绝不携带 YAML 正文或凭证。
 *
 * <p>错误码固定为 YAML_INVALID / EMPTY_CONFIG / MISSING_FIELD / TYPE_MISMATCH /
 * OUT_OF_RANGE / UNKNOWN_FIELD / TOO_LARGE / CREDENTIAL_FIELD，方便状态接口直接暴露。
 */
public class AiConfigException extends RuntimeException {

    private final String reasonCode;

    public AiConfigException(String reasonCode, String message) {
        super(message);
        this.reasonCode = reasonCode == null ? "YAML_INVALID" : reasonCode;
    }

    public String reasonCode() {
        return reasonCode;
    }
}
