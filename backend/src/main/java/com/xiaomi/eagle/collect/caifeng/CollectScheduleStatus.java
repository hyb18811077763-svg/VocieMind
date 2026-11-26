package com.xiaomi.eagle.collect.caifeng;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 全局调度状态：计划「已启用」不等于调度器「在跑」。
 *
 * @param zone                 业务时区，固定 Asia/Shanghai
 * @param now                  服务端当前时间（同一时区）
 * @param v3Enabled            采集层 V3 总开关
 * @param schedulerEnabled     定时调度开关
 * @param schedulerBeanPresent 调度器组件是否已装配（配置开后才有）
 * @param effective            定时触发是否真的会执行（两者都开且组件在）
 * @param running              调度器最近是否有心跳
 * @param planCount            计划总数
 * @param enabledPlanCount     已启用的计划数
 * @param reason               不可用原因；可用时为 null
 * @param intervalMs           扫描间隔
 * @param lastTickAt           最近一次扫描时间
 * @param lastTriggeredBatches 最近一次扫描提交的批次数
 * @param tickCount            累计扫描轮次
 * @param lastError            最近一次扫描异常
 * @param platformSources      平台 → 数据源映射
 * @param sources              已登记的数据源名
 */
public record CollectScheduleStatus(String zone,
                                    LocalDateTime now,
                                    boolean v3Enabled,
                                    boolean schedulerEnabled,
                                    boolean schedulerBeanPresent,
                                    boolean effective,
                                    boolean running,
                                    long planCount,
                                    long enabledPlanCount,
                                    String reason,
                                    long intervalMs,
                                    LocalDateTime lastTickAt,
                                    int lastTriggeredBatches,
                                    long tickCount,
                                    String lastError,
                                    Map<String, String> platformSources,
                                    List<String> sources) {
}
