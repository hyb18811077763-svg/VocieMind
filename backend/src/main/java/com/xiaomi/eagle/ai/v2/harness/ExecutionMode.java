package com.xiaomi.eagle.ai.v2.harness;

/**
 * V2.1 执行模式：Java 只判断「固定直查 T1」与「统一 Harness」两路。
 *
 * <p>{@link #T2_SINGLE_EXPERT} / {@link #T3_MULTI_EXPERT} 仅为历史记录读取兼容保留，
 * 新请求不再签发；历史回放遇到它们时同样进入统一 Harness，由主控按 G2 白名单自选专家。
 */
public enum ExecutionMode {
    /** T1 极速直查：Java 直接经 G3 调用 L6，无 Subagent 模型消耗。 */
    T1_DIRECT,
    /** 统一 Harness：由主控按问题与中间结果选择数据/证据/巡检专家，共享预算与事实登记。 */
    HARNESS,
    /** 历史标签：单专家模式，仅用于旧记录回放。 */
    @Deprecated
    T2_SINGLE_EXPERT,
    /** 历史标签：多专家模式，仅用于旧记录回放。 */
    @Deprecated
    T3_MULTI_EXPERT;

    /** 是否进入原生 Harness 主控（包含历史 T2/T3 记录）。 */
    public boolean isHarness() {
        return this != T1_DIRECT;
    }
}
