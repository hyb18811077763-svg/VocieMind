package com.xiaomi.eagle.platform.ai;

import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * Java → eagle-ai 的 agent 请求：把「原话 + 数据边界 + 商品清单」交给模型，
 * 由模型决定调哪个只读工具；Java 不给它预取好的统计数字，避免模型只复述。
 *
 * <p>为什么商品清单与区间由 Java 给：模型不该猜有哪些商品、数据到哪天结束；
 * 猜错会被工具接口 400 拒绝，白烧一轮模型调用。
 */
@Data
public class AgentAskRequest {

    private String text;
    /** 基准日（已按 resolveQaDay 处理）：「今天」就等于这一天，不是日历今天。 */
    private String date;
    private Dataset dataset;
    private List<ProductRef> products;
    private List<String> categories;
    private String instruction;

    @Data
    public static class Dataset {
        private String startDate;
        private String endDate;
        private String defaultScanDate;
    }

    @Data
    public static class ProductRef {
        private Long productId;
        private String skuName;
        private String externalSkuId;
        private String category;
        private List<String> aliases;
    }

    /** 常量放在 DTO 上，Java 与提示词共用同一句，避免两处措辞漂移。 */
    public static final String DEFAULT_INSTRUCTION =
            "只通过工具取数；数字必须来自工具结果；闲聊请拒答并给出引导问题";
}
