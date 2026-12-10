package com.xiaomi.eagle.service;

import com.xiaomi.eagle.entity.DatasetVersion;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.repository.DatasetVersionRepository;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;

/**
 * 业务就绪：把「进程活着」和「数据可用」分开。
 *
 * <ul>
 *   <li>存活：端口已开，/api/health 返回 UP；</li>
 *   <li>业务就绪：演示模式等数据包导入完成；正式模式允许空库启动，但明确返回 empty 与数据版本。</li>
 * </ul>
 *
 * <p>演示模式下，Bootstrap 会在导入开始/完成/失败时推进状态，入口过滤器据此拦截首页与 AI 会话，
 * 避免用户在半包数据上提问。正式模式不拦截，由前端按 empty/version 展示空态。
 */
@Slf4j
@Component
@Order(90)
@RequiredArgsConstructor
public class BusinessReadinessService implements ApplicationRunner {

    public enum State {
        STARTING, IMPORTING, PREPARING, READY, FAILED
    }

    private final DatasetVersionRepository datasetVersionRepository;
    private final CommentRepository commentRepository;

    /** ES 就绪探针：关系库模式为 null/直接 ready。 */
    @Autowired(required = false)
    private com.xiaomi.eagle.query.SearchReadinessService searchReadiness;

    private volatile LocalDate pendingFrom;
    private volatile LocalDate pendingTo;
    @Value("${eagle.beauty-demo.dataset-key:ds:美妆:demo}")
    private String demoDatasetKey;
    @Value("${eagle.query.dataset-key:ds:美妆:official}")
    private String defaultDatasetKey;
    private volatile String pendingVersion;
    private volatile long pendingCount;

    @Value("${eagle.beauty-demo.enabled:false}")
    private boolean demoMode;

    @Getter
    private volatile State state = State.STARTING;
    @Getter
    private volatile String reason = "应用启动中";
    @Getter
    private volatile String datasetVersion;
    @Getter
    private volatile boolean empty = true;
    @Getter
    private volatile long commentCount;
    @Getter
    private volatile Instant updatedAt = Instant.now();

    /** 演示导入开始：此时端口已开，但业务不可用。 */
    public synchronized void markImporting(String message) {
        state = State.IMPORTING;
        reason = message == null ? "演示数据导入中" : message;
        updatedAt = Instant.now();
        log.info("business.readiness IMPORTING reason={}", reason);
    }

    /** 导入/启动检查完成；空库也允许进入 READY，但 empty=true 会体现在状态里。 */
    public synchronized void markReady(String version, long count) {
        state = State.READY;
        reason = null;
        datasetVersion = version;
        commentCount = Math.max(0, count);
        empty = commentCount == 0;
        updatedAt = Instant.now();
        log.info("business.readiness READY demo={} version={} comments={}", demoMode, version, commentCount);
    }

    /** 导入完成但查询读目标尚未追平：保持准备中，由定时探针继续检查。 */
    public synchronized void markPreparing(String why) {
        state = State.PREPARING;
        reason = why == null ? "业务数据投影/读别名准备中" : why;
        updatedAt = Instant.now();
        log.info("business.readiness PREPARING reason={}", reason);
    }

    /**
     * 导入完成后进入 READY 前，按与 AI 相同的读目标检查 ES 别名/月度索引。
     * 关系库模式直接 ready；ES 启用但别名缺失/投影未追平时先 PREPARING。
     */
    public synchronized void afterImport(String version, long count, LocalDate from, LocalDate to) {
        pendingVersion = version;
        pendingCount = Math.max(0, count);
        pendingFrom = from;
        pendingTo = to;
        verifyQueryReady();
    }

    private void verifyQueryReady() {
        if (searchReadiness != null) {
            com.xiaomi.eagle.query.SearchReadinessService.Result result =
                    searchReadiness.check(demoMode ? demoDatasetKey : defaultDatasetKey, pendingFrom, pendingTo);
            if (!result.ready()) {
                markPreparing(result.reason());
                return;
            }
        }
        markReady(pendingVersion, pendingCount);
    }

    @Scheduled(fixedDelayString = "${eagle.readiness.recheck-ms:3000}")
    public void recheckQueryReadiness() {
        if (state == State.PREPARING) {
            verifyQueryReady();
        }
    }

    public synchronized void markFailed(String why) {
        state = State.FAILED;
        reason = why == null ? "业务数据不可用" : why;
        updatedAt = Instant.now();
        log.warn("business.readiness FAILED reason={}", reason);
    }

    public boolean isReady() {
        return state == State.READY;
    }

    public boolean isDemoMode() {
        return demoMode;
    }

    /**
     * 非演示模式启动检查：有已完成数据集或已有评论即 ready；空库也 ready，但 empty=true。
     * 不在这里抛异常，避免正式环境因为暂时没数据而无法登录看空态。
     */
    @Override
    public void run(ApplicationArguments args) {
        if (demoMode) {
            // 演示模式由 BeautyDemoBootstrap 推进；若它没跑（异常/未装配），保留 STARTING 让入口拦截。
            return;
        }
        Optional<DatasetVersion> latest = datasetVersionRepository.findFirstByCompletedTrueOrderByIdDesc();
        long count = commentRepository.count();
        String version = latest.map(DatasetVersion::getDatasetVersion)
                .filter(v -> v != null && !v.isBlank())
                .orElse("db:" + count + ":last=" + commentRepository
                        .findFirstByPublishTimeNotNullOrderByPublishTimeDesc()
                        .map(c -> String.valueOf(c.getPublishTime())).orElse("none"));
        LocalDate from = latest.map(DatasetVersion::getStartDate)
                .orElse(LocalDate.now().minusDays(7));
        LocalDate to = latest.map(DatasetVersion::getEndDate).orElse(LocalDate.now());
        afterImport(version, count, from, to);
    }
}
