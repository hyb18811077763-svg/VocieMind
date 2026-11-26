package com.xiaomi.eagle.ai.migratedchat;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 迁移问答链路开关与预算。
 *
 * <p>开关默认关闭：关闭时 {@link MigratedChatGateway} 直接返回空，控制器走原引擎，
 * 线上行为与迁移前完全一致；验收环境打开后再复测原入口，作为回滚依据。
 */
@Data
@Component
@ConfigurationProperties(prefix = "eagle.ai.migrated-chat")
public class MigratedChatProperties {

    /** 总开关。关闭 = 完全走原链路，不做任何迁移代码分支。 */
    private boolean enabled = false;

    /** 路由模型超时；不叠加到总预算，只受总预算约束。 */
    private long routerTimeoutMs = 4000;

    /** 分析（ReAct + 工具）超时。 */
    private long analysisTimeoutMs = 16000;

    /** ReAct 最大推理轮数。 */
    private int maxRounds = 6;

    /** 工具调用次数上限，失败/参数错误也计数。 */
    private int maxToolCalls = 8;

    /** 单个工具执行超时。 */
    private long toolTimeoutMs = 4000;

    /** 待补参草案有效期。 */
    private long pendingTtlSeconds = 900;

    /** 同一问题最多补参轮数，超过后按当前口径降级回答。 */
    private int maxClarificationRounds = 2;

    /** 单次检索最多返回的评论行数。 */
    private int maxReviewRows = 50;

    /** 标签分布最多返回的标签数。 */
    private int maxTagBuckets = 10;

    /** 商品排行最多返回的行数。 */
    private int maxRankingRows = 10;

    /** 趋势图最多点数。 */
    private int maxTrendPoints = 60;

    /** 未给时间窗时默认回看的自然日数。 */
    private int defaultWindowDays = 7;

    /** 分析提示词里最多带多少条历史问答。 */
    private int historyTurns = 4;

    /** 问题文本上限，超长直接拒绝而不是截断后猜。 */
    private int maxQuestionLength = 2000;

    /** 提示词版本：改动提示词必须改这里，否则旧待补参草案会被错误复用。 */
    private String promptVersion = "migrated-chat-v1";

    /** 条件任务判定所需的最小样本量：两期各自低于该值时不下结论，记 UNKNOWN。 */
    private int conditionMinSample = 20;

    /** 单个工具等待超时之外的最短可执行余量：剩余时间不足就直接拒绝，不启动线程。 */
    private long minToolSliceMs = 150;

    /** 写入审计与运行记录的实现版本号。 */
    private String engineVersion = "migrated-chat-v1";
}
