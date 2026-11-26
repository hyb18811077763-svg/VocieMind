package com.xiaomi.eagle.search.es;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 按请求路径标注「谁在读」，供 {@code eagle.search.es.read.*} 分批切换。
 *
 * <p>放在拦截器里而不是逐个 controller 改：切换读链路是横切关注点，
 * 集中一处也便于对照口径（路径 ↔ 开关）。
 */
@Component
public class ReviewReadScopeInterceptor implements HandlerInterceptor {

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        ReviewReadScope.Source source = resolve(request.getRequestURI());
        if (source != null) {
            ReviewReadScope.set(source);
        }
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
                                Exception ex) {
        ReviewReadScope.clear();
    }

    /** 路径 → 读来源。公开给测试：这条映射错了，演练时切开关会「看起来生效、其实没切」。 */
    public static ReviewReadScope.Source resolve(String uri) {
        if (uri == null) {
            return null;
        }
        if (uri.startsWith("/api/search") || uri.startsWith("/api/comments")) {
            return ReviewReadScope.Source.SEARCH;
        }
        if (uri.startsWith("/api/dashboard") || uri.startsWith("/api/analysis")
                || uri.startsWith("/api/competitive") || uri.startsWith("/api/employee")) {
            return ReviewReadScope.Source.STATISTICS;
        }
        // 日报路径必须先判：/api/ai/report-jobs* 也以 /api/ai 开头，先匹配 AI 会让
        // 「只切 REPORT 开关」的演练对日报无效（AI 开关反而把日报读链路一起带走）。
        if (uri.startsWith("/api/ai/report") || uri.startsWith("/api/report")) {
            return ReviewReadScope.Source.REPORT;
        }
        if (uri.startsWith("/api/ai")) {
            return ReviewReadScope.Source.AI;
        }
        if (uri.startsWith("/api/alerts") || uri.startsWith("/api/warning")
                || uri.startsWith("/api/monitoring")) {
            return ReviewReadScope.Source.WARNING;
        }
        return null;
    }
}
