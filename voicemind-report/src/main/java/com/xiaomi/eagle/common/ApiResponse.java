package com.xiaomi.eagle.common;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

/** 统一响应包装 */
@Data
public class ApiResponse<T> {

    private int code;
    private String message;
    /** AI 缓存的 GET 需要显式返回 data:null 表示「尚未生成」，因此这里不省略 null。 */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    private T data;
    private long timestamp = System.currentTimeMillis();

    public static <T> ApiResponse<T> ok(T data) {
        ApiResponse<T> r = new ApiResponse<>();
        r.code = 0;
        r.message = "success";
        r.data = data;
        return r;
    }

    public static <T> ApiResponse<T> ok() {
        return ok(null);
    }

    public static <T> ApiResponse<T> fail(int code, String message) {
        ApiResponse<T> r = new ApiResponse<>();
        r.code = code;
        r.message = message;
        return r;
    }
}
