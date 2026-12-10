package com.xiaomi.eagle.ai.context;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 会话上下文与摘要参数：只影响「模型看到多少历史」，不影响指标口径与授权范围。
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "eagle.ai.context")
public class AiContextProperties {

    /** 是否启用滚动摘要读取；关闭时只用有界近期原文。 */
    private boolean summaryEnabled = true;

    /** 是否在每次成功收尾后推进摘要。 */
    private boolean summaryWriteEnabled = true;

    /** 消息数超过该值才生成摘要。 */
    private int summaryTriggerMessages = 8;

    /** 摘要最多保留的原始消息条数（用于生成摘要，不含最近原文）。 */
    private int summarySourceMessages = 24;

    /** 摘要正文最大字符数。 */
    private int summaryMaxChars = 1200;

    /** 上下文最多携带的近期原文条数。 */
    private int recentMessageLimit = 12;

    /** 单次提示词上下文的字符预算（粗略按 1 token ≈ 2 字符估算）。 */
    private int contextCharBudget = 12000;

    /** 当前请求 + 待补字段 + 授权边界保留的字符预算。 */
    private int fixedSectionCharBudget = 2400;
}
