package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 派发 Outbox 轮询器。
 *
 * <p>认领用数据库条件更新（PENDING → SENDING），多实例也不会重复投递；
 * 发送失败按指数退避补发，次数耗尽才把任务收敛为最终失败并记录原因。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class CollectOutboxDispatcher {

    private final CollectOutboxRepository outbox;
    private final CollectRocketGateway gateway;
    private final CollectOutboxService outboxService;
    private final CollectTerminalService terminal;
    private final CollectAuditService audit;
    private final CollectV3Properties properties;

    @Autowired(required = false)
    private CollectRabbitGateway rabbitGateway;

    @Value("${eagle.mq.collect.transport:rocketmq}")
    private String transportMode = "rocketmq";

    @Scheduled(fixedDelayString = "${eagle.collect.v3.outbox.dispatch-interval-ms:3000}",
            initialDelayString = "${eagle.collect.v3.outbox.dispatch-interval-ms:3000}")
    public void tick() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            dispatchOnce();
        } catch (Exception e) {
            log.warn("Outbox 轮询异常，下一轮继续: {}", e.getMessage());
        }
    }

    /** 执行一轮派发，返回本轮成功发送的条数（供测试与运维指标用）。 */
    public int dispatchOnce() {
        // 进程崩溃留下的 SENDING 记录超时回收
        outbox.reclaimStale(LocalDateTime.now());
        List<CollectOutbox> pending = outbox.findByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(
                "PENDING", LocalDateTime.now(),
                PageRequest.of(0, Math.max(properties.getOutbox().getBatchSize(), 1)));
        int sent = 0;
        for (CollectOutbox row : pending) {
            if (outbox.claim(row.getId()) == 0) {
                continue;
            }
            try {
                dispatchMessage(row.getTopic(), row.getEventId(), row.getMessage());
                outbox.markSent(row.getId(), LocalDateTime.now());
                sent++;
            } catch (Exception e) {
                handleFailure(row, e);
            }
        }
        return sent;
    }

    private void dispatchMessage(String topic, String key, String message) throws Exception {
        if ("rabbitmq".equalsIgnoreCase(transportMode) && rabbitGateway != null) {
            rabbitGateway.send(topic, key, message);
            return;
        }
        if ("shadow".equalsIgnoreCase(transportMode)) {
            gateway.send(topic, key, message);
            if (rabbitGateway != null && rabbitGateway.available()) {
                try {
                    rabbitGateway.send(topic, key, message);
                } catch (Exception shadowErr) {
                    log.warn("collect task shadow RabbitMQ warning key={}: {}", key, shadowErr.getMessage());
                }
            }
            return;
        }
        gateway.send(topic, key, message);
    }

    private void handleFailure(CollectOutbox row, Exception e) {
        int attempts = (row.getAttempts() == null ? 0 : row.getAttempts()) + 1;
        String reason = e.getClass().getSimpleName() + ": " + e.getMessage();
        if (attempts >= Math.max(properties.getOutbox().getMaxAttempts(), 1)) {
            outbox.markFailed(row.getId(), reason);
            // 统一终态入口：任务失败、后继阻断、批次收尾在同一个事务里，不会各写一半
            terminal.finish(CollectTerminalService.Finish.failed(row.getTaskId(),
                    "DISPATCH_FAILED", "任务消息投递重试耗尽（" + attempts + " 次）：" + reason, "outbox"));
            audit.log(row.getTaskId(), row.getBatchId(), "DISPATCH_FAILED",
                    "消息投递重试耗尽，任务收敛为失败: attempts=" + attempts + " reason=" + reason, "outbox");
            log.error("任务派发重试耗尽，收敛为失败: taskId={} reason={}", row.getTaskId(), reason);
        } else {
            outbox.markRetry(row.getId(), outboxService.nextAttempt(attempts), reason);
            log.warn("消息投递失败，{} 秒后补发: taskId={} attempts={} reason={}",
                    properties.getOutbox().getRetryDelaySeconds(), row.getTaskId(), attempts, reason);
        }
    }
}
