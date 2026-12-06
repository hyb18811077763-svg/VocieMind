package com.xiaomi.eagle.official.reconcile;

import com.xiaomi.eagle.official.projection.OfficialProjectionProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 正式投影周期对账入口：
 * 当 {@code voicemind.xxljob.enabled=true} 时停用本地 Spring Cron，统一由 XXL-JOB {@code voicemindOfficialReconcileJob}
 * 调用 {@link #runReconcile(String)}，并通过单飞原子标记保证重复触发幂等收敛。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.nlp.official", name = "enabled", havingValue = "true")
public class OfficialReconcileScheduler {

    private final OfficialProjectionProperties properties;
    private final OfficialIndexReconciler reconciler;
    private final AtomicBoolean running = new AtomicBoolean(false);

    @Value("${voicemind.xxljob.enabled:false}")
    private boolean xxlJobEnabled;

    @Scheduled(cron = "${eagle.nlp.official.projection.reconcile-cron:0 20 3 1 * ?}")
    public void monthly() {
        if (xxlJobEnabled || !properties.isReconcileEnabled()) {
            return;
        }
        try {
            runReconcile(null);
        } catch (RuntimeException e) {
            log.error("正式投影对账失败（索引不受影响）: {}", e.getMessage(), e);
        }
    }

    /**
     * 执行正式投影对账；若上一轮同进程对账仍在运行则幂等跳过（返回 null 表示已在途）。
     */
    public OfficialIndexReconciler.Report runReconcile(String datasetKeyOverride) {
        if (!running.compareAndSet(false, true)) {
            log.info("official reconcile already in progress, skip duplicate trigger");
            return null;
        }
        try {
            String targetDataset = (datasetKeyOverride != null && !datasetKeyOverride.isBlank())
                    ? datasetKeyOverride.trim()
                    : Optional.ofNullable(properties.getReconcileDatasetKey()).orElse(null);
            OfficialIndexReconciler.Report report = reconciler.run(targetDataset);
            log.info("正式投影对账完成 at={} findings={} requeued={}",
                    report.at(), report.findings().size(), report.requeued());
            return report;
        } finally {
            running.set(false);
        }
    }
}
