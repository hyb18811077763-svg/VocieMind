package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.entity.CrawlSchedule;
import com.xiaomi.eagle.repository.CrawlScheduleRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 全局调度状态。
 *
 * <p>把「配置开关」「组件是否装配」「线程是否还有心跳」分开表达：只有三者同时成立，
 * 定时触发才真的会发生。前端据此区分「计划已启用」和「调度器未运行」，
 * 不要用 enabled=true 冒充「会自动跑」。
 */
@Service
@RequiredArgsConstructor
public class CollectScheduleStatusService {

    private final CollectV3Properties properties;
    private final CollectSchedulerState state;
    private final CrawlScheduleRepository schedules;
    private final ObjectProvider<CollectScheduleTick> tick;

    @Transactional(readOnly = true)
    public CollectScheduleStatus status() {
        LocalDateTime now = LocalDateTime.now(CollectContracts.BUSINESS_ZONE);
        boolean beanPresent = tick.getIfAvailable() != null;
        boolean v3 = properties.isEnabled();
        boolean scheduler = properties.isSchedulerEnabled();
        boolean effective = v3 && scheduler && beanPresent;

        List<CrawlSchedule> all = schedules.findAllByOrderByIdDesc();
        long enabled = all.stream().filter(s -> Boolean.TRUE.equals(s.getEnabled())).count();

        LocalDateTime lastTickAt = state.getLastTickAt();
        long interval = Math.max(properties.getSchedulerIntervalMs(), 1_000);
        boolean stale = lastTickAt != null
                && Duration.between(lastTickAt, now).toMillis() > interval * 3;

        String reason;
        if (!v3) {
            reason = "采集层 V3 未启用（eagle.collect.v3.enabled=false），定时触发与试跑都不会执行";
        } else if (!scheduler) {
            reason = "定时调度开关未开启（eagle.collect.v3.scheduler-enabled=false）：计划可以保存与启停，但不会自动触发，试跑也被禁用";
        } else if (!beanPresent) {
            reason = "调度器组件未装配：请确认 eagle.collect.v3.scheduler-enabled=true 且应用已重启";
        } else if (lastTickAt == null) {
            reason = "调度器已装配，尚未完成首轮扫描（启动后等待约 "
                    + Math.max(interval / 1000, 1) + " 秒）";
        } else if (stale) {
            reason = "调度器最近一次扫描在 " + lastTickAt + "，超过 3 个扫描周期未更新，线程可能已停止";
        } else {
            reason = null;
        }

        Map<String, String> platformSources = new LinkedHashMap<>(properties.platformSourceMap());
        return new CollectScheduleStatus(
                CollectContracts.BUSINESS_ZONE.getId(),
                now, v3, scheduler, beanPresent, effective,
                effective && !stale && lastTickAt != null,
                all.size(), enabled, reason, interval,
                lastTickAt, state.getLastTriggered(), state.getTickCount(), state.getLastError(),
                platformSources, List.copyOf(properties.getSources().keySet()));
    }
}
