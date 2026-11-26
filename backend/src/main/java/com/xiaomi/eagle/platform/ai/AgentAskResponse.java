package com.xiaomi.eagle.platform.ai;

import com.xiaomi.eagle.ai.AiDemoModels;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * AgentScope 工具问答的返回：模型结论 + 本次工具轨迹 + 工具数字汇总。
 *
 * <p>facts 是本轮全部工具返回的合并结果，Java 用它再做一次数字白名单校验；
 * 只有 metrics 不够，因为模型可能引用标签数、预警条数这类字段。
 */
@Data
public class AgentAskResponse {

    private String provider;
    /** OK / NO_DATA / UNSUPPORTED / UNAVAILABLE */
    private String status;
    private String headline;
    private List<String> points;
    /** 四段结构：结论 / 风险等级 / 依据 / 原因 / 建议动作。 */
    private String conclusion;
    private String riskLevel;
    private List<String> evidence;
    private List<String> causes;
    /** 影响段（研判报告第二段）；旧响应没有时前端把 causes 降级展示。 */
    private String impact;
    private List<AnswerActionDto> actions;
    private String disclaimer;
    private String error;
    private String skuName;
    private String intent;
    private String windowStart;
    private String windowEnd;
    private Map<String, Object> metrics;
    private List<AiDemoModels.Quote> quotes;
    private List<AiDemoModels.Source> sources;
    private List<ToolCall> toolCalls;
    private List<String> suggestedQuestions;
    private Boolean corrected;
    /** 本轮工具 data 的合并，仅用于 Java 侧数字校验，不回给前端。 */
    private Map<String, Object> facts;
    /**
     * 路由链路：每个任务 id 被草稿引用的证据 id（taskId → evidenceIds）。
     * 覆盖核对用它判断「任务是否真的被回答」，而不是只看工具调用过。
     */
    private Map<String, List<String>> taskEvidence;

    @Data
    public static class ToolCall {
        private String name;
        private Map<String, Object> arguments;
        private Boolean ok;
    }
}
