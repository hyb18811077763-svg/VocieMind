package com.xiaomi.eagle.xxljob;

import com.xiaomi.eagle.collect.caifeng.CollectScheduleTick;
import com.xiaomi.eagle.collect.caifeng.CollectSchedulerState;
import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.official.reconcile.OfficialIndexReconciler;
import com.xiaomi.eagle.official.reconcile.OfficialReconcileScheduler;
import com.xiaomi.eagle.service.CrawlScheduleService;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Backend 第二批 XXL-JOB 作业处理器：
 * <ul>
 *   <li>{@code voicemindCollectScheduleJob}：周期扫描到期采集计划，经既有批次、执行权与 Outbox 下发采集任务；</li>
 *   <li>{@code voicemindOfficialReconcileJob}：触发 MongoDB 与 ES 正式投影周期对账，重复触发单飞收敛。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BackendXxlJobHandlers {

    private final ObjectProvider<CollectScheduleTick> collectScheduleTickProvider;
    private final CrawlScheduleService crawlScheduleService;
    private final CollectV3Properties collectV3Properties;
    private final CollectSchedulerState collectSchedulerState;
    private final ObjectProvider<OfficialReconcileScheduler> officialReconcileSchedulerProvider;

    @XxlJob("voicemindCollectScheduleJob")
    public void voicemindCollectScheduleJob() {
        try {
            // ① 优先调用已装配的 CollectScheduleTick.scanOnce()；若开关未装配 Bean，则兜底执行同口径扫描并刷新心跳。
            CollectScheduleTick tick = collectScheduleTickProvider.getIfAvailable();
            int triggered;
            if (tick != null) {
                triggered = tick.scanOnce();
            } else if (!collectV3Properties.isEnabled() || !collectV3Properties.isSchedulerEnabled()) {
                collectSchedulerState.onTick(0, null);
                String skip = "COLLECT_SKIPPED: v3Enabled=" + collectV3Properties.isEnabled()
                        + ", schedulerEnabled=" + collectV3Properties.isSchedulerEnabled();
                XxlJobHelper.log(skip);
                XxlJobHelper.handleSuccess(skip);
                return;
            } else {
                triggered = crawlScheduleService.runDueSchedules();
                collectSchedulerState.onTick(triggered, null);
            }
            String ok = "COLLECT_SCANNED triggeredBatches=" + triggered;
            XxlJobHelper.log(ok);
            XxlJobHelper.handleSuccess(ok);
        } catch (Exception ex) {
            log.warn("xxl-job voicemindCollectScheduleJob failed: {}", ex.getMessage(), ex);
            XxlJobHelper.log(ex);
            XxlJobHelper.handleFail("COLLECT_SCAN_FAILED: " + ex.getMessage());
        }
    }

    @XxlJob("voicemindOfficialReconcileJob")
    public void voicemindOfficialReconcileJob() {
        String datasetOverride = XxlJobHelper.getJobParam();
        try {
            OfficialReconcileScheduler scheduler = officialReconcileSchedulerProvider.getIfAvailable();
            if (scheduler == null) {
                String skip = "OFFICIAL_RECONCILE_SKIPPED: official module disabled";
                XxlJobHelper.log(skip);
                XxlJobHelper.handleSuccess(skip);
                return;
            }
            // ① 调用带单飞幂等保护的对账入口，重复触发自动合并/跳过，不影响线上索引查询。
            OfficialIndexReconciler.Report report = scheduler.runReconcile(datasetOverride);
            if (report == null) {
                String inFlight = "OFFICIAL_RECONCILE_COALESCED: already running";
                XxlJobHelper.log(inFlight);
                XxlJobHelper.handleSuccess(inFlight);
                return;
            }
            String ok = "OFFICIAL_RECONCILED findings=" + report.findings().size()
                    + " requeued=" + report.requeued();
            XxlJobHelper.log(ok);
            XxlJobHelper.handleSuccess(ok);
        } catch (Exception ex) {
            log.warn("xxl-job voicemindOfficialReconcileJob failed: {}", ex.getMessage(), ex);
            XxlJobHelper.log(ex);
            XxlJobHelper.handleFail("OFFICIAL_RECONCILE_FAILED: " + ex.getMessage());
        }
    }
}
