package com.xiaomi.eagle.platform.ai;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 分析端口里的建议动作。放在 platform 包而不是 ai 包，
 * 是因为它属于「Python 返回什么」的合同，Java 领域模型另有一份 {@code AnswerAction}。
 */
@Data
@NoArgsConstructor
public class AnswerActionDto {
    private String owner;
    private String priority;
    private String text;
    /** 规则库动作 id：模型只能从工具返回集里挑，Java 用它做白名单校验。 */
    private String actionId;
    /** immediate / short_term / watch。 */
    private String layer;
    private String layerLabel;
    private String categoryId;
    private String categoryName;
    private String title;
    private String triggerReason;
    private String watchMetric;
    private String expectedEffect;
    private String riskNote;

    /** 旧的 /v1/analyze 响应只有 owner / priority / text，保留三参构造避免改解析器。 */
    public AnswerActionDto(String owner, String priority, String text) {
        this.owner = owner;
        this.priority = priority;
        this.text = text;
    }
}
