package com.xiaomi.eagle.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.service.BusinessReadinessService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 演示环境业务就绪闸门：数据包未导入完成时，首页与 AI 会话返回 503 + Retry-After。
 *
 * <p>只影响演示模式；正式环境不拦截，空库/官方数据由前端按 readiness 的空态字段展示。
 * 存活探针 /api/health 与业务探针 /api/readiness 永远放行。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
@RequiredArgsConstructor
public class BusinessReadinessFilter extends OncePerRequestFilter {

    private final BusinessReadinessService readiness;
    private final ObjectMapper objectMapper;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!readiness.isDemoMode() || readiness.isReady()) {
            return true;
        }
        String path = request.getRequestURI();
        if (path.equals("/api/health") || path.equals("/api/readiness") || path.equals("/api/ai/health")) {
            return true;
        }
        return !(path.startsWith("/api/dashboard")
                || path.startsWith("/api/query")
                || path.startsWith("/api/analysis")
                || path.startsWith("/api/ai")
                || path.startsWith("/api/demo/dataset"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setContentType("application/json;charset=UTF-8");
        response.setHeader("Retry-After", "5");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 503);
        body.put("message", readiness.getState() == BusinessReadinessService.State.FAILED
                ? "业务数据不可用：" + readiness.getReason()
                : "业务数据准备中，请稍后重试");
        body.put("data", Map.of(
                "alive", true,
                "ready", false,
                "state", readiness.getState().name(),
                "reason", readiness.getReason() == null ? "" : readiness.getReason(),
                "retryAfterSeconds", 5));
        body.put("timestamp", Instant.now().toEpochMilli());
        objectMapper.writeValue(response.getWriter(), body);
    }
}
