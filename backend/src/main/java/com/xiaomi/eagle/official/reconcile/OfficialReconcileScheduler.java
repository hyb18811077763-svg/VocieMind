package com.xiaomi.eagle.official.reconcile;

import com.xiaomi.eagle.official.projection.OfficialProjectionProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Optional;

/** 月度对账定时入口（cron 可配；只调 reconciler，逻辑全在可测类里）。 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.nlp.official", name = "enabled", havingValue = "true")
public class OfficialReconcileScheduler {

    private final OfficialProjectionProperties properties;
    private final OfficialIndexReconciler reconciler;

    @Scheduled(cron = "${eagle.nlp.official.projection.reconcile-cron:0 20 3 1 * ?}")
    public void monthly() {
        if (!properties.isReconcileEnabled()) {
            return;
        }
        try {
            OfficialIndexReconciler.Report report = reconciler.run(
                    Optional.ofNullable(properties.getReconcileDatasetKey()).orElse(null));
            log.info("月度对账 report at={} findings={} requeued={}", report.at(), report.findings().size(),
                    report.requeued());
        } catch (RuntimeException e) {
            log.error("月度对账失败（下月重试，索引不受影响）: {}", e.getMessage(), e);
        }
    }
}
