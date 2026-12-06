package com.xiaomi.eagle.ai.v2.harness;

/**
 * V2.1 三级执行模式（对应架构图 T1/T2/T3）。
 */
public enum ExecutionMode {
    /** T1 极速直查：Java 直接经 G3 调用 L6，无 Subagent 模型消耗。 */
    T1_DIRECT,
    /** T2 单专家模式：委派单个专业 Subagent + ReAct。 */
    T2_SINGLE_EXPERT,
    /** T3 深度协同：Harness 主控编排多个专业 Subagent 共享 ResultRegistry 协同分析。 */
    T3_MULTI_EXPERT
}
