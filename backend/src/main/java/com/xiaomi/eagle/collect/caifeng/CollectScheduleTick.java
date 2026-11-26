package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.service.CrawlScheduleService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 定时触发的 V3 调度器。
 *
 * <p>默认关闭，必须显式打开 {@code eagle.collect.v3.scheduler-enabled=true}；
 * 打开后每一轮扫描到期的计划并提交批次，触发键由「计划 + 时间窗」组成，
 * 同一时间窗重复扫描不会产生第二个批次。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "scheduler-enabled", havingValue = "true")
public class CollectScheduleTick {

    private final CrawlScheduleService scheduleService;
    private final CollectV3Properties properties;
    private final CollectSchedulerState state;

    @Scheduled(fixedDelayString = "${eagle.collect.v3.scheduler-interval-ms:60000}",
            initialDelayString = "${eagle.collect.v3.scheduler-interval-ms:60000}")
    public void tick() {
        if (!properties.isEnabled()) {
            state.onTick(0, null);
            return;
        }
        try {
            int triggered = scheduleService.runDueSchedules();
            state.onTick(triggered, null);
            if (triggered > 0) {
                log.info("定时触发完成，本次提交 {} 个批次", triggered);
            }
        } catch (Exception e) {
            state.onTick(0, e.getMessage());
            log.error("定时触发异常，下一轮继续", e);
        }
    }
}
