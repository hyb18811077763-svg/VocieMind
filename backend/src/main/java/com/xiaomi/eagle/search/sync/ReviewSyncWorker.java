package com.xiaomi.eagle.search.sync;

import com.xiaomi.eagle.search.es.EsProperties;
import com.xiaomi.eagle.search.es.ReviewIndexGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 索引同步的驱动器：启动时建索引，之后按间隔消费 Outbox 与推进回填。
 *
 * <p>只在 {@code eagle.search.es.enabled=true} 时工作；关闭后不再读写 ES，
 * 但 Outbox 仍会累积（评论写入照常记账），重新打开即可补同步。
 */
@Slf4j
@Component
public class ReviewSyncWorker {

    private final ReviewSyncService syncService;
    private final EsProperties properties;
    private final AtomicBoolean indexReady = new AtomicBoolean(false);

    public ReviewSyncWorker(ReviewSyncService syncService, EsProperties properties) {
        this.syncService = syncService;
        this.properties = properties;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (!syncService.enabled()) {
            log.info("ES 统一取数未启用：读链路走关系库，Outbox 仅记账");
            return;
        }
        ensureIndex();
        Map<String, Object> flushed = syncService.flushOnce(properties.getSyncBatchSize());
        log.info("ES 启动自检 index={} alias={} flush={}", properties.getIndex(), properties.getAlias(), flushed);
    }

    @Scheduled(fixedDelayString = "${eagle.search.es.sync-interval-ms:5000}",
            initialDelayString = "${eagle.search.es.sync-interval-ms:5000}")
    public void tick() {
        if (!syncService.enabled()) {
            return;
        }
        ensureIndex();
        try {
            syncService.flushOnce(properties.getSyncBatchSize());
            refreshRecentCoverage();
            ReviewSyncState state = syncService.backfillStep(properties.getSyncBatchSize());
            if (state != null && ReviewSyncState.RUNNING.equals(state.getStatus())) {
                log.info("回填进度 {}/{} indexed={} failed={}", state.getCursorId(), state.getMaxId(),
                        state.getIndexed(), state.getFailed());
            }
        } catch (Exception e) {
            log.warn("ES 同步 tick 失败：{}", e.getMessage());
        }
    }

    /**
     * 维护最近几天的完成凭据：日报就绪直接读它，页面也能看到「哪天还没追平」。
     * 每天一次 2 条 SQL + 1 次 ES 计数，代价可以忽略。
     */
    private void refreshRecentCoverage() {
        try {
            java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
            String datasetKey = syncService.defaultDatasetKey();
            if (datasetKey == null) {
                return;
            }
            syncService.refreshCoverage(datasetKey, today.minusDays(2), today.plusDays(1));
        } catch (Exception e) {
            log.debug("刷新索引完成凭据失败：{}", e.getMessage());
        }
    }

    private void ensureIndex() {
        if (!indexReady.compareAndSet(false, true)) {
            return;
        }
        ReviewIndexGateway gateway = syncService.gateway();
        try {
            gateway.ensureIndex();
        } catch (Exception e) {
            indexReady.set(false);
            log.warn("ES 建索引失败（下一拍重试）：{}", e.getMessage());
        }
    }
}
