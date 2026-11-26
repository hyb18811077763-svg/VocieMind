package com.xiaomi.eagle.service;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.config.BeautyDemoProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 美妆演示模式功能开关。
 *
 * <p>采集、清洗、识别、调度和自动扫描等上游处理在本演示中未启用，调用时返回明确错误，避免误触发。
 */
@Component
@RequiredArgsConstructor
public class BeautyDemoGuard {

    private final BeautyDemoProperties properties;

    public boolean enabled() {
        return properties.isEnabled();
    }

    /** 禁止触发上游处理的写入接口。 */
    public void denyUpstream(String feature) {
        if (properties.isEnabled()) {
            throw new BusinessException(400, "该功能在美妆演示模式未启用：" + feature);
        }
    }
}
