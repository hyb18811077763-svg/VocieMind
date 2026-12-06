package com.xiaomi.eagle.ai.v2.harness;

/**
 * V2.1 四类专业 Subagent 角色定义。
 */
public enum ExpertRole {
    DATA_AGENT("数据分析专家"),
    EVIDENCE_AGENT("评论研究专家"),
    INSPECTION_AGENT("舆情巡检专家"),
    ACTION_AGENT("任务执行专家");

    private final String label;

    ExpertRole(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
