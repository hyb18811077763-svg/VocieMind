package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.contract.CollectContracts;
import lombok.Getter;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 定时调度器的运行痕迹。
 *
 * <p>「配置已开启」和「调度器真的在跑」是两件事：{@code scheduler-enabled=true} 只说明配置写了，
 * 线程可能还没起来、或者已经卡住。调度器每轮把时间戳写在这里，状态接口据此区分
 * 「计划已启用」与「调度器未运行」。
 */
@Getter
@Component
public class CollectSchedulerState {

    /** 最近一次扫描完成时间（Asia/Shanghai 本地时间）。 */
    private volatile LocalDateTime lastTickAt;

    /** 最近一次扫描提交的批次数。 */
    private volatile int lastTriggered;

    /** 最近一次扫描的异常摘要；正常时为空。 */
    private volatile String lastError;

    /** 累计扫描轮次。 */
    private volatile long tickCount;

    /** 调度器每轮调用：只写内存，不落库。 */
    public void onTick(int triggered, String error) {
        this.lastTickAt = LocalDateTime.now(CollectContracts.BUSINESS_ZONE);
        this.lastTriggered = triggered;
        this.lastError = error;
        this.tickCount = tickCount + 1;
    }
}
