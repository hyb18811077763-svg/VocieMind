package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.collect.caifeng.CollectScheduleStatus;
import com.xiaomi.eagle.collect.caifeng.CollectScheduleStatusService;
import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.entity.CrawlSchedule;
import com.xiaomi.eagle.service.BeautyDemoGuard;
import com.xiaomi.eagle.service.CrawlScheduleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 定时抓取配置 —— 采风任务的调度参数与触发。
 *
 * <p>「计划已启用」不等于「调度器在跑」：配置接口只表达计划本身，
 * 全局是否真的会自动触发要看 {@code GET /api/schedule/status}。
 */
@Tag(name = "07-定时抓取", description = "采风任务的调度参数配置、启停、手动试跑与调度器状态")
@RestController
@RequestMapping("/api/schedule")
@RequiredArgsConstructor
public class CrawlScheduleController {

    private final CrawlScheduleService scheduleService;
    private final CollectScheduleStatusService statusService;
    private final BeautyDemoGuard beautyDemoGuard;

    /**
     * 计划列表。每项保留原有全部字段，并补充：
     * nextRunAt / cronExpr / frequencyText / productScope / platformSource / platformSourceIssue /
     * lastTriggerAt / lastTriggerStatus / lastBatchId / lastBatchNo / lastBatchStatus /
     * archiveStatus / archivedComments / archivedProducts / manualRunBlockedReason。
     */
    @Operation(summary = "定时抓取配置列表")
    @GetMapping("/cron")
    public ApiResponse<List<CrawlSchedule>> list() {
        return ApiResponse.ok(scheduleService.list());
    }

    /** 全局调度状态：V3 开关、调度开关、组件是否装配、是否有心跳、不可用原因。 */
    @Operation(summary = "全局调度状态")
    @GetMapping("/status")
    public ApiResponse<CollectScheduleStatus> status() {
        return ApiResponse.ok(statusService.status());
    }

    @Operation(summary = "新增 / 修改定时抓取配置")
    @PostMapping("/cron")
    public ApiResponse<CrawlSchedule> save(@RequestBody CrawlSchedule schedule) {
        beautyDemoGuard.denyUpstream("保存采集调度");
        return ApiResponse.ok(scheduleService.save(schedule));
    }

    @Operation(summary = "删除定时抓取配置")
    @DeleteMapping("/cron/{id}")
    public ApiResponse<Void> delete(@PathVariable Long id) {
        beautyDemoGuard.denyUpstream("删除采集调度");
        scheduleService.delete(id);
        return ApiResponse.ok();
    }

    @Operation(summary = "启用 / 停用")
    @PostMapping("/cron/{id}/toggle")
    public ApiResponse<CrawlSchedule> toggle(@PathVariable Long id, @RequestBody Boolean enabled) {
        beautyDemoGuard.denyUpstream("启停采集调度");
        return ApiResponse.ok(scheduleService.toggle(id, enabled));
    }

    @Operation(summary = "立即试跑一次（走完整采集链路，不顺延下次执行时间）")
    @PostMapping("/cron/{id}/run")
    public ApiResponse<String> runNow(@PathVariable Long id) {
        beautyDemoGuard.denyUpstream("立即执行采集调度");
        return ApiResponse.ok(scheduleService.runNow(id));
    }
}
