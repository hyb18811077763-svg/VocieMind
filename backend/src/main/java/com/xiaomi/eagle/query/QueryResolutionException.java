package com.xiaomi.eagle.query;

import com.xiaomi.eagle.common.BusinessException;

/**
 * 商品解析失败（不存在 / 歧义）——把真实候选一起带出去，不让调用方只能看到一句「查不到」。
 *
 * <p>继承 {@code BusinessException} 以复用统一状态码语义；controller 会在本地处理器里
 * 把 {@link #resolution()} 放进响应 data，前端/运维据此选择候选后重新请求。
 */
public class QueryResolutionException extends BusinessException {

    private final transient ProductResolution resolution;

    public QueryResolutionException(int code, String message, ProductResolution resolution) {
        super(code, message);
        this.resolution = resolution;
    }

    public ProductResolution resolution() {
        return resolution;
    }
}
