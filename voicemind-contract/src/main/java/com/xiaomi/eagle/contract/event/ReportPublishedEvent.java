package com.xiaomi.eagle.contract.event;

import java.time.Instant;

/**
 * 报告正式发布事件载荷。
 *
 * <p>使用 {@code reportScopeRef} 表达报告业务范围，与查询鉴权的短期 {@code scopeRef} 明确区分。
 */
public record ReportPublishedEvent(
        Long reportId,
        Long reportVersionId,
        String reportType,
        String mode,
        String reportScopeRef,
        Instant publishedAt,
        String bizDate,
        String headline
) {
}
