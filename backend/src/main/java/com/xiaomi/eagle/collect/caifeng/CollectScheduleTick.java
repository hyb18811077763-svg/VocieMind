package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.service.CrawlScheduleService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 采集 V3 计划扫描入口：
 * <ul>
 *   <li>当 {@code voicemind.xxljob.enabled=true} 时，本地 {@code @Scheduled} 自动退让，统一由 XXL-JOB {@code voicemindCollectScheduleJob} 调用 {@link #scanOnce()}；</li>
 *   <li>批次触发键由「计划 + 时间窗」唯一锁定，重复扫描保持严格幂等。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "scheduler-enabled", havingValue = "true")
public class CollectScheduleTick {

    private final CrawlScheduleService scheduleService;
    private final CollectV3Properties properties;
    private final CollectSchedulerState state;

    @Value("${voicemind.xxljob.enabled:false}")
    private boolean xxlJobEnabled;

    @Scheduled(fixedDelayString = "${eagle.collect.v3.scheduler-interval-ms:60000}",
            initialDelayString = "${eagle.collect.v3.scheduler-interval-ms:60000}")
    public void tick() {
        // ① XXL-JOB 接管采集周期扫描后，本地定时线程停止派发，避免双触发源竞争。
        if (xxlJobEnabled) {
            return;
        }
        scanOnce();
    }

    /**
     * 执行单轮到期采集计划扫描并更新运行心跳（供 XXL-JOB {@code voicemindCollectScheduleJob} 与回退模式共用）。
     */
    public int scanOnce() {
        if (!properties.isEnabled()) {
            state.onTick(0, null);
            return 0;
        }
        try {
            // ② 调用既有批次与 Outbox 机制下发到期采集任务，并刷新 CollectSchedulerState 心跳供管理页面观测。
            int triggered = scheduleService.runDueSchedules();
            state.onTick(triggered, null);
            if (triggered > 0) {
                log.info("采集周期扫描完成，本次提交 {} 个批次", triggered);
            }
            return triggered;
        } catch (Exception e) {
            state.onTick(0, e.getMessage());
            log.error("采集周期扫描异常: {}", e.getMessage(), e);
            throw e;
        }
    }
}
