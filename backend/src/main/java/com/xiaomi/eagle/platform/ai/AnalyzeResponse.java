package com.xiaomi.eagle.platform.ai;

import lombok.Builder;
import lombok.Data;

import java.util.List;

/** 分析端口统一响应，Java 适配器与 Python 服务共用这套字段。 */
@Data
@Builder
public class AnalyzeResponse {
    /** local / python / stub */
    private String provider;
    /** OK / STUB / UNAVAILABLE */
    private String status;
    private String headline;
    private List<String> points;
    /** 四段结构：结论 / 风险等级 / 依据 / 原因 / 建议。旧字段保留做兼容。 */
    private String conclusion;
    private String riskLevel;
    private List<String> evidence;
    private List<String> causes;
    /** 影响段：模型写「不处理会怎样」；旧服务可以只给 causes。 */
    private String impact;
    private List<AnswerActionDto> actions;
    private String disclaimer;
    private String error;
}
