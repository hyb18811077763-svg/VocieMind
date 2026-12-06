package com.xiaomi.eagle.notification;

/**
 * 统一响应包装，与前端及各业务服务 {@code {code, message, data}} JSON 契约完全兼容。
 */
public record ApiResult<T>(int code, String message, T data) {

    public static <T> ApiResult<T> ok(T data) {
        return new ApiResult<>(0, "ok", data);
    }

    public static <T> ApiResult<T> fail(int code, String message) {
        return new ApiResult<>(code, message, null);
    }
}
