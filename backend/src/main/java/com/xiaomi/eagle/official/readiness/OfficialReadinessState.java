package com.xiaomi.eagle.official.readiness;

/**
 * 「范围就绪」三态。
 *
 * <p>为什么必须有三态而不是 boolean：官方数据集能否发布，取决于"能不能证明范围完整"。
 * 数据库查不到、ES 不可达时，{@code false} 会把"未知"说成"没就绪"，运维会去查一个并不存在的故障；
 * 而 {@code true} 更危险——它会让下游在没看到全量数据时发布报告。
 * 所以"证明不了"单独成一态，下游看到 {@link #UNKNOWN} 就应该等待或人工介入，绝不能当成通过。
 */
public enum OfficialReadinessState {
    /** 全部门槛通过：可以对这份范围发布。 */
    READY,
    /** 有明确的不满足项（未完成批次 / 投影未完成 / 永久失败 / 搜索不可见 / 对账差异）。 */
    NOT_READY,
    /** 基础设施查不到（Mongo 计数 / 台账 / ES 可见数）：证明不了门槛，不得降级成 0 或 READY。 */
    UNKNOWN
}
