package com.xiaomi.eagle.test.search;

import com.xiaomi.eagle.search.es.ReviewReadScope;
import com.xiaomi.eagle.search.es.ReviewReadScopeInterceptor;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 读来源归类：日报路径必须先于通用 AI 路径匹配。
 *
 * <p>先匹配 AI 时，只关 {@code read.report} 的演练对日报不生效（日报仍走 AI 开关），
 * 页面看不出差别，等于开关形同虚设。
 */
class ReviewReadScopeInterceptorTest {

    @Test
    void reportJobPathIsReportNotAi() {
        assertEquals(ReviewReadScope.Source.REPORT,
                ReviewReadScopeInterceptor.resolve("/api/ai/report-jobs/12"));
        assertEquals(ReviewReadScope.Source.REPORT,
                ReviewReadScopeInterceptor.resolve("/api/ai/report-records"));
        assertEquals(ReviewReadScope.Source.REPORT,
                ReviewReadScopeInterceptor.resolve("/api/ai/report-versions/180"));
    }

    @Test
    void aiPathsStayAi() {
        assertEquals(ReviewReadScope.Source.AI,
                ReviewReadScopeInterceptor.resolve("/api/ai/sessions/abc/messages/stream"));
        assertEquals(ReviewReadScope.Source.AI, ReviewReadScopeInterceptor.resolve("/api/ai/runs"));
        assertEquals(ReviewReadScope.Source.AI, ReviewReadScopeInterceptor.resolve("/api/ai/nl/ask"));
    }

    @Test
    void otherPathsKeepTheirOwnSource() {
        assertEquals(ReviewReadScope.Source.SEARCH, ReviewReadScopeInterceptor.resolve("/api/search/comments"));
        assertEquals(ReviewReadScope.Source.STATISTICS, ReviewReadScopeInterceptor.resolve("/api/dashboard/overview"));
        assertEquals(ReviewReadScope.Source.WARNING, ReviewReadScopeInterceptor.resolve("/api/alerts/records"));
        assertNull(ReviewReadScopeInterceptor.resolve("/api/review-imports"));
    }
}
