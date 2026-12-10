package com.xiaomi.eagle.report;

import com.xiaomi.eagle.contract.mq.RabbitMqTopology;
import com.xiaomi.eagle.contract.mq.ReliableRabbitPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 报告发布 Outbox 派发器：仅在 Publisher Confirm ACK 且未被退回后标记 SENT。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.report.outbox", name = "enabled", havingValue = "true")
public class ReportOutboxDispatcher {

    private final ReportOutboxRepository outboxRepository;
    private final RabbitTemplate rabbitTemplate;

    @Value("${eagle.report.outbox.max-attempts:6}")
    private int maxAttempts = 6;

    @Value("${eagle.report.outbox.retry-delay-seconds:10}")
    private int retryDelaySeconds = 10;

    @Scheduled(fixedDelayString = "${eagle.report.outbox.dispatch-interval-ms:2000}")
    public void tick() {
        try {
            dispatchOnce();
        } catch (Exception e) {
            log.warn("report outbox tick failed: {}", e.getMessage());
        }
    }

    public int dispatchOnce() {
        LocalDateTime now = LocalDateTime.now();
        // ① 回收超时的发送任务，再通过条件更新领取到期事件。
        outboxRepository.reclaimStale(now.minusSeconds(60), now);
        List<ReportOutbox> due = outboxRepository.findDue(now, PageRequest.of(0, 20));
        if (due.isEmpty()) {
            return 0;
        }
        ReliableRabbitPublisher publisher = new ReliableRabbitPublisher(rabbitTemplate);
        int sent = 0;
        for (ReportOutbox row : due) {
            if (outboxRepository.claim(row.getId(), now) == 0) {
                continue;
            }
            try {
                // ② RabbitMQ 确认且无退回后才标记为已发送。
                ReliableRabbitPublisher.PublishReceipt receipt = publisher.publish(
                        row.getExchangeName(), row.getRoutingKey(),
                        row.getEventId(), row.getEventId(), row.getPayload());
                row.setStatus("SENT");
                row.setLastAttemptId(receipt.attemptId());
                row.setSentAt(LocalDateTime.now());
                row.setUpdatedAt(LocalDateTime.now());
                outboxRepository.save(row);
                sent++;
            } catch (Exception e) {
                // ③ 失败按退避时间重试，达到上限后保留失败记录。
                int nextAttempt = row.getAttempts() + 1;
                row.setAttempts(nextAttempt);
                row.setLastError(clip(e.getMessage()));
                row.setUpdatedAt(LocalDateTime.now());
                if (nextAttempt >= Math.max(1, maxAttempts)) {
                    row.setStatus("FAILED");
                    row.setNextAttemptAt(null);
                    log.error("report outbox exhausted eventId={} err={}", row.getEventId(), e.getMessage());
                } else {
                    row.setStatus("PENDING");
                    long backoff = Math.min(300L, (long) retryDelaySeconds * (1L << Math.min(4, nextAttempt - 1)));
                    row.setNextAttemptAt(LocalDateTime.now().plusSeconds(backoff));
                    log.warn("report outbox retry eventId={} attempt={} nextIn={}s err={}",
                            row.getEventId(), nextAttempt, backoff, e.getMessage());
                }
                outboxRepository.save(row);
            }
        }
        return sent;
    }

    private static String clip(String s) {
        if (s == null) {
            return null;
        }
        return s.length() > 480 ? s.substring(0, 480) : s;
    }

    @Configuration
    @ConditionalOnProperty(prefix = "eagle.report.outbox", name = "enabled", havingValue = "true")
    static class TopologyConfig {

        @Bean
        Declarables voicemindRabbitTopology(
                @Value("${voicemind.mq.quorum:true}") boolean quorumMode) {
            return RabbitMqTopology.fullDeclarables(quorumMode);
        }
    }
}
