package com.xiaomi.eagle.ai;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * AI 唯一配置入口：模型、预算、并发、会话都从这里读，不再区分 Python/Java 两套地址。
 *
 * <p>密钥只从进程环境变量读取，不写源码、文档或日志；状态接口只回「有没有配」。
 */
@Data
@Component
@ConfigurationProperties(prefix = "eagle.ai")
public class AiProperties {

    /** 最终只有 agentscope / rule 两种；缺 key 时仍启动，实际回答走 rule。 */
    private String provider = "agentscope";
    /** OpenAI 兼容基址；默认 DeepSeek 官方。带不带 /v1 都行，由工厂统一规范化。 */
    private String baseUrl = "https://api.deepseek.com";
    /** 完整 completion 路径，默认 /v1/chat/completions；不要与 baseUrl 里的 /v1 重复。 */
    private String endpointPath = "/v1/chat/completions";
    /** 只放环境变量 EAGLE_AI_API_KEY，兼容 DEEPSEEK_API_KEY 作为次优来源。 */
    private String apiKey;
    private String model = "deepseek-chat";
    /** 采样温度：远端 runtime 可调（0～1），这里只是本地默认值。 */
    private double temperature = 0.0d;
    /** 单次输出上限；远端 runtime 可调（128～4096），这里只是本地默认值。 */
    private int maxOutputTokens = 2048;
    /** agent 问答开关；关闭后问答直接走规则，报告说明仍可用 AgentScope。 */
    private boolean agentEnabled = true;
    /** 单次请求里模型+工具的总预算；排队时间也计入。 */
    private long modelBudgetMs = 45000;
    /** 整次 HTTP 请求上限，给落库和兜底留余量。 */
    private long requestTimeoutMs = 55000;
    /** 实际业务工具调用上限，失败/参数错误也计数。 */
    private int maxToolCalls = 6;
    /** 最多模型推理请求次数（含阶段一草案与阶段二主控/子专家协同）；达到后走确定性汇总兜底。 */
    private int maxModelCalls = 12;
    private int concurrency = 4;
    private int queueCapacity = 16;
    private long queueWaitMs = 1000;
    /** 会话历史最多轮数；超长按完整最旧轮次剔除。 */
    private int historyTurns = 10;
    /** 历史序列化上限，防止把整份工具结果塞进提示词。 */
    private int historyChars = 20000;
    /** 运行记录页开关；默认关闭，关闭时接口 404。 */
    private boolean demoMonitorEnabled = false;
    /** 应用实现版本：写入缓存与运行记录，用于区分同一 SDK 下的行为变更。 */
    private String engineVersion = "agentscope-2.0.4-fix-v2";
    /** 提示词版本：提示词改动后旧缓存不得复用。 */
    private String promptVersion = "fix-v2";
    /**
     * 路由链路开关（eagle.ai.routing.enabled / EAGLE_AI_ROUTING_ENABLED，默认 false）。
     * 只控制新路由链路，不进入 Nacos runtime schema；关闭时原问答行为完全不变。
     */
    private Routing routing = new Routing();

    /** 路由子配置：是否启用 + 路由子预算（默认 4 秒，不叠加到总截止时间）。 */
    @Data
    public static class Routing {
        private boolean enabled = false;
        /** 路由模型最多可用的毫秒数；同时受总预算与分析保留余量约束。 */
        private long budgetMs = 4000;
    }

    /** 旧直连超时字段，仅作兼容；实际用 requestTimeoutMs / modelBudgetMs。 */
    @Deprecated
    private long timeoutMs = 25000;
}
