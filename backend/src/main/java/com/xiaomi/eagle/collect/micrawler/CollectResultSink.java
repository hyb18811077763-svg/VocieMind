package com.xiaomi.eagle.collect.micrawler;

import com.xiaomi.eagle.collect.caifeng.CollectAuditService;
import com.xiaomi.eagle.collect.caifeng.CollectRabbitGateway;
import com.xiaomi.eagle.collect.caifeng.CollectRocketGateway;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.collect.contract.CollectMessageCodec;
import com.xiaomi.eagle.collect.contract.CollectResultMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;

/**
 * 结果落库 + 发送（员工侧唯一的结果出口）。
 *
 * <p>「执行权提交」与「结果落库」必须同一个事务，顺序固定：
 * <ol>
 *   <li>按 {@code (executionId, generation)} 条件更新执行记录——只有真正持有执行权、
 *       且没被接管的执行者能提交；</li>
 *   <li>同一事务里插入待发送结果（正文、结果判定、失败分类）；</li>
 *   <li>事务提交后才尝试发送。</li>
 * </ol>
 *
 * <p>「员工采集完成」与「结果已送达」是两件事：这里保证前者（结果已可靠落库），
 * 送达由补发器负责；发送耗尽也保留正文与分类，老板侧对账据此收敛终态。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class CollectResultSink {

    private final CollectResultOutboxRepository outbox;
    private final CollectExecutionRepository executions;
    private final CollectMessageCodec codec;
    private final CollectRocketGateway gateway;
    private final CollectV3Properties properties;
    private final PlatformTransactionManager transactionManager;
    private final CollectAuditService audit;

    @Autowired(required = false)
    private CollectRabbitGateway rabbitGateway;

    @Value("${eagle.mq.collect.transport:rabbitmq}")
    private String transportMode = "rabbitmq";

    /**
     * 提交结果：执行权落终态 + 结果落库，一个事务。
     *
     * @param resultStatus 结果本身的判定：SUCCESS / FAILED
     * @param failureClass 结果失败时的分类（TARGET_REJECTED / SOURCE_FORMAT_CHANGED / COLLECT_FAILED…）
     * @return true 表示结果已可靠落库（是否已送达看补发器）；false 表示执行权已被接管，本次结果作废
     */
    public boolean submit(CollectResultMessage message, CollectExecution execution,
                          String resultStatus, String failureClass, String note) {
        String body = codec.encode(message);
        int generation = generation(execution);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        Boolean owned = tx.execute(status -> {
            int updated = executions.finishOwned(execution.getId(), version(execution), generation,
                    "COMPLETED", message.resultKey(), note, LocalDateTime.now());
            if (updated == 0) {
                // 执行权已被接管或任务已结束：不写结果，避免覆盖接管者的成果
                audit.log(message.taskId(), message.batchId(), "STALE_EXECUTOR_REJECTED",
                        "执行权已不属于本次执行者，结果作废: executionId=" + execution.getId()
                                + " generation=" + generation + " eventId=" + message.eventId(),
                        "employee");
                log.warn("执行权已失效，丢弃迟到结果: taskId={} executionId={} generation={}",
                        message.taskId(), execution.getId(), generation);
                return false;
            }
            if (outbox.findByEventId(message.eventId()).isEmpty()) {
                CollectResultOutbox r = new CollectResultOutbox();
                r.setEventId(message.eventId());
                r.setTaskId(message.taskId());
                r.setBatchId(message.batchId());
                r.setTopic(CollectContracts.TOPIC_RESULT);
                r.setMessage(body);
                r.setStatus("PENDING");
                r.setAttempts(0);
                r.setResultStatus(resultStatus);
                r.setFailureClass(failureClass);
                r.setNextAttemptAt(LocalDateTime.now());
                r.setCreatedAt(LocalDateTime.now());
                try {
                    outbox.saveAndFlush(r);
                } catch (DataIntegrityViolationException race) {
                    // 同一结果重复提交：复用已有记录
                    log.info("结果消息已存在，复用: eventId={}", message.eventId());
                }
            }
            return true;
        });
        if (!Boolean.TRUE.equals(owned)) {
            return false;
        }
        CollectResultOutbox row = outbox.findByEventId(message.eventId()).orElse(null);
        if (row != null && "PENDING".equals(row.getStatus())) {
            trySend(row);
        }
        return true;
    }

    /** 发送一条待发送记录；成功置 SENT，失败留在 PENDING 等补发，耗尽记 FAILED（保留正文）。 */
    public boolean trySend(CollectResultOutbox row) {
        if (outbox.claim(row.getId()) == 0) {
            return false;
        }
        try {
            dispatchResult(row.getTopic(), row.getEventId(), row.getMessage());
            outbox.markSent(row.getId(), LocalDateTime.now());
            return true;
        } catch (Exception e) {
            String reason = e.getClass().getSimpleName() + ": " + e.getMessage();
            int attempts = (row.getAttempts() == null ? 0 : row.getAttempts()) + 1;
            if (attempts >= Math.max(properties.getEmployee().getResultMaxAttempts(), 1)) {
                // 正文保留在 message 列；分类与最近错误留下来给老板侧对账
                outbox.markFailed(row.getId(), "RESULT_DELIVERY_FAILED", truncate(reason));
                audit.log(row.getTaskId(), row.getBatchId(), "RESULT_DELIVERY_FAILED",
                        "结果消息发送重试耗尽（" + attempts + " 次），正文已保留: eventId=" + row.getEventId()
                                + " reason=" + reason, "employee");
                log.error("结果发送重试耗尽: taskId={} eventId={} reason={}",
                        row.getTaskId(), row.getEventId(), reason);
            } else {
                outbox.markRetry(row.getId(), LocalDateTime.now()
                        .plusSeconds(Math.max(properties.getEmployee().getResultRetryDelaySeconds(), 1)), reason);
                log.warn("结果消息发送失败，待补发: taskId={} attempt={} reason={}",
                        row.getTaskId(), attempts, reason);
            }
            return false;
        }
    }

    private void dispatchResult(String topic, String key, String message) throws Exception {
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
                    log.warn("collect result shadow RabbitMQ warning key={}: {}", key, shadowErr.getMessage());
                }
            }
            return;
        }
        gateway.send(topic, key, message);
    }

    /** 运维重放一条失败结果：状态放回待发送，补发器下一轮重试（正文与分类都保留）。 */
    public boolean replay(Long outboxId, String actor) {
        if (outbox.replay(outboxId, LocalDateTime.now()) == 0) {
            return false;
        }
        outbox.findById(outboxId).ifPresent(r -> audit.log(r.getTaskId(), r.getBatchId(),
                "RESULT_REPLAYED", "结果消息重放: eventId=" + r.getEventId(), actor));
        return true;
    }

    private static int version(CollectExecution execution) {
        return execution.getExecutionVersion() == null ? 1 : execution.getExecutionVersion();
    }

    private static int generation(CollectExecution execution) {
        return execution.getGeneration() == null ? 1 : execution.getGeneration();
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() > 1000 ? s.substring(0, 1000) : s;
    }
}
