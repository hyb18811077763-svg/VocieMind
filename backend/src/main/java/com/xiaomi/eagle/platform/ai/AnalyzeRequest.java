package com.xiaomi.eagle.platform.ai;

import lombok.Data;

import java.util.Map;

/**
 * Python / 本地分析端口的统一请求。
 * facts 必须是后端预先算好的口径，模型不得重算指标。
 */
@Data
public class AnalyzeRequest {

    /** INSIGHT：简报要点；QA：预置问答。后续可扩展，不改现有 /api/ai 形状。 */
    private String taskType;
    /** 由 Java 判定的意图：OVERVIEW / SKU_STATUS / TREND / NEGATIVE_REASON / ALERT_FOLLOW */
    private String intent;
    /** 用户原话（自然语言入口才有），只用于理解语气，不参与取数 */
    private String utterance;
    private Scope scope;
    private Map<String, Object> facts;
    private String instruction;

    @Data
    public static class Scope {
        /** yyyy-MM-dd */
        private String startDate;
        /** yyyy-MM-dd */
        private String endDate;
        private String sku;
        private String questionId;
        private String category;
        private String keyword;
    }
}
