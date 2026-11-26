package com.xiaomi.eagle.platform.cleaned;

import lombok.Builder;
import lombok.Data;

import java.util.Map;

/** 清洗库探测结果，供平台状态接口使用。 */
@Data
@Builder
public class CleanedDbStatus {
    private boolean enabled;
    private boolean connected;
    private String database;
    private Long contentCount;
    private Long productCount;
    private Long categoryCount;
    private Map<String, Long> qualityLevels;
    private String error;
    private String note;
}
