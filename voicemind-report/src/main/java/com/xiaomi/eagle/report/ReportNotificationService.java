package com.xiaomi.eagle.report;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 通知：发布成功、最终失败、数据超时各记一条，按业务事件标识去重。
 *
 * <p>投递通道由 {@link ReportNotifier} 决定（本地日志 / webhook），失败重试与最终状态
 * 都由这里记账，日报发布状态不受投递结果影响。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportNotificationService {

    private final ReportNotificationRepository repository;
    private final ReportProperties properties;
    private final ReportNotifier notifier;

    /** 幂等记录：同一事件重复触发只留一条。 */
    @Transactional
    public ReportNotification record(String eventKey, Long jobId, String type, String message) {
        return repository.findByEventKey(eventKey).orElseGet(() -> {
            ReportNotification notification = new ReportNotification();
            notification.setEventKey(eventKey);
            notification.setJobId(jobId);
            notification.setType(type);
            notification.setMessage(message);
            notification.setStatus("PENDING");
            notification.setNextAttemptAt(LocalDateTime.now());
            return repository.save(notification);
        });
    }

    /** 立即投递一条，失败不影响调用方（发布已提交）。 */
    public void deliver(ReportNotification notification) {
        if (!properties.isNotifyEnabled()) {
            return;
        }
        try {
            send(notification);
            notification.setStatus("SENT");
            notification.setAttempts(notification.getAttempts() + 1);
            notification.setSentAt(LocalDateTime.now());
            notification.setUpdatedAt(LocalDateTime.now());
            repository.save(notification);
        } catch (RuntimeException e) {
            fail(notification, e);
        }
    }

    /** 重投待发送与到点的失败通知。 */
    @Transactional
    public int flush() {
        List<ReportNotification> pending = repository.findByStatusAndNextAttemptAtBeforeOrderByIdAsc(
                "PENDING", LocalDateTime.now(), PageRequest.of(0, 20));
        int sent = 0;
        for (ReportNotification notification : pending) {
            try {
                send(notification);
                notification.setStatus("SENT");
                notification.setAttempts(notification.getAttempts() + 1);
                notification.setSentAt(LocalDateTime.now());
                notification.setUpdatedAt(LocalDateTime.now());
                repository.save(notification);
                sent++;
            } catch (RuntimeException e) {
                fail(notification, e);
            }
        }
        return sent;
    }

    private void fail(ReportNotification notification, RuntimeException error) {
        int attempts = notification.getAttempts() + 1;
        notification.setAttempts(attempts);
        notification.setLastError(error.getMessage());
        notification.setUpdatedAt(LocalDateTime.now());
        if (attempts >= properties.getNotifyAttempts()) {
            notification.setStatus("FAILED");
        } else {
            notification.setNextAttemptAt(LocalDateTime.now().plusSeconds(60));
        }
        repository.save(notification);
        log.warn("report notify failed event={} attempts={} err={}",
                notification.getEventKey(), attempts, error.getMessage());
    }

    /** 通道实现：日志或 webhook，由 eagle.report.notify-channel 决定。 */
    private void send(ReportNotification notification) {
        notifier.send(notification);
    }

    public String channel() {
        return notifier.channel();
    }
}
