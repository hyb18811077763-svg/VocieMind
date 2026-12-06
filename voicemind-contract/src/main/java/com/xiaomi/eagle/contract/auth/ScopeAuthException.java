package com.xiaomi.eagle.contract.auth;

/**
 * 跨服务范围授权校验异常（携带 HTTP 状态码与可识别错误码）。
 */
public class ScopeAuthException extends RuntimeException {

    private final int httpStatus;
    private final String code;

    public ScopeAuthException(int httpStatus, String code, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.code = code;
    }

    public ScopeAuthException(int httpStatus, String code, String message, Throwable cause) {
        super(message, cause);
        this.httpStatus = httpStatus;
        this.code = code;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    public String getCode() {
        return code;
    }
}
