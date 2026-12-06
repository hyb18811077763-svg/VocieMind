package com.xiaomi.eagle.contract.auth;

/**
 * 标准内部服务与网关注入请求头。
 */
public final class ServiceAuthHeaders {

    public static final String HEADER_GATEWAY_USER = "X-Authenticated-User";
    public static final String HEADER_GATEWAY_VERIFIED = "X-Gateway-Verified";
    public static final String HEADER_USER = "X-User";
    public static final String HEADER_ADMIN_TOKEN = "X-Admin-Token";
    public static final String HEADER_SCOPE_TOKEN = "X-Scope-Token";
    public static final String HEADER_SERVICE_ID = "X-Service-Id";
    public static final String HEADER_SERVICE_TIMESTAMP = "X-Service-Timestamp";
    public static final String HEADER_SERVICE_SIGNATURE = "X-Service-Signature";
    public static final String HEADER_TRACE_ID = "X-Trace-Id";
    public static final String HEADER_CALLER_CLASS = "X-Caller-Class";

    private ServiceAuthHeaders() {
    }
}
