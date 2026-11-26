package com.xiaomi.eagle.report;

/**
 * 就绪判定端口：上层只问「这个范围现在能不能出报告」，不关心是演示数据集、导入批次还是
 * Spark/NLP/ES 三段探测。
 *
 * <p>实现由 {@code eagle.report.readiness-mode} 选择：{@code demo}（默认，走本地数据集/导入批次）
 * 或 {@code prod}（走生产上游水位）。
 */
public interface ReportReadinessPort {

    ReportModels.Readiness check(ReportModels.ReportScope scope);
}
