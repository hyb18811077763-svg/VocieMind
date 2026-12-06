package com.xiaomi.eagle.report;

/**
 * 一次日报执行的冻结配置：提示词、模型参数、阈值。
 *
 * <p>冻结时机是「本轮第一次调用模型之前」。之后的重试、甚至被别的实例接管后继续跑，
 * 都从 {@code report_run.config_snapshot} 取回同一份，不会因为中间热更新了 Nacos 配置而换一套口径。
 *
 * @param configVersion     整体配置版本串（进执行记录，也是排查时的比对键）
 * @param promptVersion     提示词版本
 * @param promptSource      LOCAL / NACOS_CLIENT / OVERRIDE
 * @param modelName         模型名
 * @param temperature       温度
 * @param maxOutputTokens   输出上限
 * @param timeoutMs         单次调用超时
 * @param attempts          允许的模型+校验尝试次数
 * @param minSample         结论校验的最小样本
 * @param trendDays         趋势窗口天数
 * @param deltaFlat         持平区间（百分点）
 * @param rateTolerance     比率比对容差（百分点）
 * @param systemPrompt      实际下发的系统提示词（已替换阈值占位符）
 * @param runtimeVersion    运行参数来源版本（Nacos 或 runtime-local）
 */
public record ReportConfig(String configVersion, String promptVersion, String promptSource,
                           String modelName, double temperature, int maxOutputTokens,
                           long timeoutMs, int attempts, int minSample, int trendDays,
                           double deltaFlat, double rateTolerance, String systemPrompt,
                           String runtimeVersion) {
}
