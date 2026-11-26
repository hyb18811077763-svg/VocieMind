package com.xiaomi.eagle.collect.micrawler;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.collect.contract.CollectResultMessage;
import com.xiaomi.eagle.collect.contract.CollectTargetResolver;
import com.xiaomi.eagle.collect.contract.CollectTaskMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

/**
 * 员工执行器：一条任务 = 一条可恢复的执行记录 + 一条结果消息。
 *
 * <p>幂等策略：
 * <ul>
 *   <li>执行记录以 taskId 唯一，重复投递先查这里；已完成直接跳过，不抓第二次；</li>
 *   <li>RUNNING 且心跳新鲜说明别人在跑，本次不抢；心跳过期才允许接管；</li>
 *   <li>结果先落库再发送，发送失败由补发器兜底。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class CollectTaskRunner {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private final CollectExecutionRepository executions;
    private final CollectResultSink sink;
    private final CollectTargetResolver targetResolver;
    private final SourceCollector collector;
    private final CollectV3Properties properties;

    /**
     * 租约续期线程：采集可能比租约长（翻页慢、源站慢），不续期就会被别的消费者当成
     * 「员工已死」接管，两个人同时往同一个任务写结果。
     *
     * <p>单线程守护池即可：续期只是几条条件 UPDATE，节奏是租约的 1/3。
     */
    private final java.util.concurrent.ScheduledExecutorService heartbeats =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "collect-lease-heartbeat");
                t.setDaemon(true);
                return t;
            });

    /**
     * 处理一条任务消息。
     *
     * @return true 表示可以确认消费；false 表示本次没吃到（任务还在别人租约内），
     *         必须让 MQ 稍后重投——直接确认会把这条任务永久丢掉
     */
    public boolean handle(CollectTaskMessage message) {
        Claim claim = claim(message);
        if (claim.execution() == null) {
            return !claim.retry();
        }
        CollectExecution execution = claim.execution();
        Heartbeat heartbeat = startHeartbeat(execution);
        try {
            CollectTargetResolver.ResolvedTarget target;
            try {
                target = targetResolver.resolve(message.source(), message.target());
            } catch (IllegalArgumentException e) {
                publishFailure(message, execution, "TARGET_REJECTED", e.getMessage());
                return true;
            }
            // ① 商品详情只下载第一页取商品元信息，不执行评论翻页。
            boolean productOnly = "PRODUCT".equalsIgnoreCase(message.taskType());
            CollectedResult downloaded = collector.collect(target.url(),
                    productOnly ? 1 : message.maxItems(), productOnly ? 1 : properties.getHttp().getMaxPages());
            // ② 同时选择详情和评论时，商品任务不能再次提交评论，避免重复归档和治理。
            CollectedResult result = productOnly
                    ? new CollectedResult(downloaded.sourceProductId(), downloaded.title(), downloaded.payload(),
                            List.of(), downloaded.pages(), false)
                    : downloaded;
            if (heartbeat.isLost()) {
                // 执行权已被接管：手里的结果作废，绝不提交——否则会覆盖接管者的有效产物
                log.warn("执行权已丢失，丢弃本次采集结果: taskId={} executionId={}",
                        message.taskId(), execution.getId());
                return true;
            }
            publishSuccess(message, execution, target, result);
            return true;
        } catch (CollectSourceException e) {
            publishFailure(message, execution, e.code(), e.getMessage());
            return true;
        } catch (Exception e) {
            log.error("采集执行异常: taskId={}", message.taskId(), e);
            publishFailure(message, execution, "COLLECT_FAILED", e.getClass().getSimpleName() + ": " + e.getMessage());
            return true;
        } finally {
            heartbeat.stop();
        }
    }

    /** 一次采集期间的续租句柄。 */
    private record Heartbeat(java.util.concurrent.atomic.AtomicBoolean lost,
                             java.util.concurrent.ScheduledFuture<?> future) {

        boolean isLost() {
            return lost.get();
        }

        void stop() {
            future.cancel(false);
        }
    }

    /**
     * 开始续租：按租约 1/3 的节奏刷 heartbeatAt 与 leaseUntil。
     *
     * <p>续不上（返回 0）说明代次已被接管或任务已结束，立刻标记 lost 并停掉定时任务；
     * 采集线程不会被打断，但结果不会再提交。
     */
    private Heartbeat startHeartbeat(CollectExecution execution) {
        java.util.concurrent.atomic.AtomicBoolean lost = new java.util.concurrent.atomic.AtomicBoolean(false);
        int version = execution.getExecutionVersion() == null ? 1 : execution.getExecutionVersion();
        int generation = execution.getGeneration() == null ? 1 : execution.getGeneration();
        long period = Math.max(leaseSeconds() / 3, 1);
        java.util.concurrent.ScheduledFuture<?> future = heartbeats.scheduleAtFixedRate(() -> {
            try {
                int renewed = executions.renewLease(execution.getId(), version, generation,
                        LocalDateTime.now(), leaseUntil());
                if (renewed == 0) {
                    lost.set(true);
                    throw new java.util.concurrent.CancellationException("租约已被接管");
                }
            } catch (java.util.concurrent.CancellationException stop) {
                throw stop;
            } catch (Exception e) {
                // 数据库抖动不等于失去执行权：下一拍再试，让租约自然过期比误判成丢失安全
                log.debug("租约续期失败，下一拍重试: executionId={} error={}",
                        execution.getId(), e.getMessage());
            }
        }, period, period, java.util.concurrent.TimeUnit.SECONDS);
        return new Heartbeat(lost, future);
    }

    // ------------------------------------------------------------------ 执行记录

    /** 一次领取的结果：拿到执行权、什么都不用做、或需要稍后重投。 */
    private record Claim(CollectExecution execution, boolean retry) {

        static Claim owned(CollectExecution execution) {
            return new Claim(execution, false);
        }

        static Claim done() {
            return new Claim(null, false);
        }

        static Claim retryLater() {
            return new Claim(null, true);
        }
    }

    /** 取得本次执行权；execution 为空时看 retry 决定是确认消费还是让 MQ 重投。 */
    private Claim claim(CollectTaskMessage message) {
        int version = message.executionVersion() == null ? 1 : message.executionVersion();
        CollectExecution existing = executions.findByTaskIdAndExecutionVersion(message.taskId(), version)
                .orElse(null);
        if (existing == null) {
            try {
                CollectExecution fresh = new CollectExecution();
                fresh.setTaskId(message.taskId());
                fresh.setBatchId(message.batchId());
                fresh.setEventId(message.eventId());
                fresh.setStatus("RUNNING");
                fresh.setAttempts(1);
                // 首次领取即代次 1：之后每次接管 +1，旧执行者的条件提交会落空
                fresh.setGeneration(1);
                fresh.setExecutionVersion(version);
                fresh.setResultKey("task-" + message.taskId() + "-" + UUID.randomUUID().toString().substring(0, 8));
                fresh.setStartedAt(LocalDateTime.now());
                fresh.setHeartbeatAt(LocalDateTime.now());
                fresh.setLeaseUntil(leaseUntil());
                return Claim.owned(executions.saveAndFlush(fresh));
            } catch (DataIntegrityViolationException race) {
                // 另一个消费者同时插入：回到下面的「已存在」分支
                existing = executions.findByTaskIdAndExecutionVersion(message.taskId(), version).orElse(null);
                if (existing == null) {
                    throw race;
                }
            }
        }
        if ("COMPLETED".equals(existing.getStatus())) {
            log.info("任务已执行完成，忽略重复投递: taskId={}", message.taskId());
            return Claim.done();
        }
        if ("FAILED".equals(existing.getStatus())) {
            log.info("任务此前已判定失败，不再重试: taskId={}", message.taskId());
            return Claim.done();
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime staleBefore = now.minusSeconds(leaseSeconds());
        boolean leaseExpired = existing.getLeaseUntil() == null || !existing.getLeaseUntil().isAfter(now);
        boolean heartbeatStale = existing.getHeartbeatAt() != null && !existing.getHeartbeatAt().isAfter(staleBefore);
        if (!leaseExpired && !heartbeatStale) {
            // 租约未过期：还在别人手里，这次不抢。消息会在租约过期后被重投接管
            // 直接确认会把这条任务永久丢掉：让 MQ 稍后重投，租约过期后就能接管
            log.info("任务正在被其他员工执行，租约未到期: taskId={} leaseUntil={}",
                    message.taskId(), existing.getLeaseUntil());
            return Claim.retryLater();
        }
        int taken = executions.takeover(existing.getId(), version, message.eventId(), now, staleBefore,
                leaseUntil());
        if (taken == 0) {
            return Claim.retryLater();
        }
        log.info("接管超时任务: taskId={} attempt={}", message.taskId(), existing.getAttempts() + 1);
        return executions.findById(existing.getId()).map(Claim::owned).orElseGet(Claim::retryLater);
    }

    /** 本次租约到期时刻：写入执行记录，超时后别的消费者才能接管。 */
    private LocalDateTime leaseUntil() {
        return LocalDateTime.now().plusSeconds(leaseSeconds());
    }

    /**
     * 租约时长下限 5 秒：再短就会出现「还没开始采集就已经被接管」。
     *
     * <p>不设 30 秒那种下限，是为了让测试能用真实时序验证续租；生产默认 120 秒。
     */
    private long leaseSeconds() {
        return Math.max(properties.getEmployee().getLeaseSeconds(), 5);
    }

    // ------------------------------------------------------------------ 结果

    private void publishSuccess(CollectTaskMessage message, CollectExecution execution,
                                CollectTargetResolver.ResolvedTarget target, CollectedResult result) {
        CollectResultMessage out = new CollectResultMessage(
                CollectContracts.SCHEMA_VERSION,
                UUID.randomUUID().toString(),
                message.batchId(),
                message.taskId(),
                CollectContracts.TASK_SUCCESS,
                OffsetDateTime.now(CollectContracts.BUSINESS_ZONE).format(ISO),
                execution.getResultKey(),
                1,
                1,
                target.sourceType(),
                new CollectResultMessage.ResultProduct(result.sourceProductId(), result.title(), result.payload()),
                result.comments() == null ? List.of() : result.comments(),
                null,
                null,
                message.executionVersion());
        boolean stored = sink.submit(out, execution, CollectContracts.TASK_SUCCESS, null,
                "采集 " + (result.comments() == null ? 0 : result.comments().size())
                        + " 条，页数 " + result.pages());
        log.info("采集完成: taskId={} comments={} pages={} stored={}", message.taskId(),
                result.comments() == null ? 0 : result.comments().size(), result.pages(), stored);
    }

    private void publishFailure(CollectTaskMessage message, CollectExecution execution,
                                String code, String reason) {
        CollectResultMessage out = new CollectResultMessage(
                CollectContracts.SCHEMA_VERSION,
                UUID.randomUUID().toString(),
                message.batchId(),
                message.taskId(),
                CollectContracts.TASK_FAILED,
                OffsetDateTime.now(CollectContracts.BUSINESS_ZONE).format(ISO),
                execution.getResultKey(),
                1,
                1,
                message.source(),
                null,
                List.of(),
                new CollectResultMessage.ResultFailure(code, reason == null ? "未知失败" : reason),
                null,
                message.executionVersion());
        boolean stored = sink.submit(out, execution, CollectContracts.TASK_FAILED, code,
                "采集失败[" + code + "] " + reason);
        log.warn("采集失败: taskId={} code={} reason={} stored={}", message.taskId(), code, reason, stored);
    }
}
