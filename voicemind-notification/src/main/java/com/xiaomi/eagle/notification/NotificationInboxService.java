package com.xiaomi.eagle.notification;

import com.xiaomi.eagle.contract.api.ReportContractDtos;
import com.xiaomi.eagle.contract.event.EventEnvelope;
import com.xiaomi.eagle.contract.event.ReportPublishedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 独立站内信核心业务服务（数据所有权归属 {@code voicemind-notification}）：
 * <ul>
 *   <li>幂等消费：先写入 {@code notify_consume_log(uk_notify_consume_event)}，重复投递直接短路忽略；</li>
 *   <li>唯一通知：按 {@code (report_version_id, receiver_user_id)} 唯一键落库，同一正式版本每个接收人最多只生成一条通知；</li>
 *   <li>历史兼容：无损读取既有 {@code notify_inbox_message} 数据与已读状态（{@code read_status / read_at}）。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationInboxService {

    public static final String CONSUMER_GROUP = "voicemind-notification-inbox";

    private final InboxConsumeLogRepository consumeLogRepository;
    private final InboxMessageRepository inboxRepository;
    private final NotificationRecipientClient recipientClient;

    @Transactional
    public boolean processPublishedEvent(EventEnvelope<ReportPublishedEvent> envelope) {
        if (envelope == null || envelope.eventId() == null || envelope.payload() == null) {
            throw new IllegalArgumentException("事件信封或载荷不能为空");
        }
        String eventId = envelope.eventId().trim();
        // ① 先核查并抢占消费幂等日志（uk_notify_consume_event），兼顾迁移前旧消费记录与并发重复投递。
        if (consumeLogRepository.findByEventId(eventId).isPresent()) {
            return false;
        }
        InboxConsumeLogEntity logRow = new InboxConsumeLogEntity();
        logRow.setEventId(eventId);
        logRow.setEventType(envelope.eventType() == null ? "REPORT_PUBLISHED" : envelope.eventType());
        logRow.setConsumerGroup(CONSUMER_GROUP);
        logRow.setStatus("PROCESSED");
        logRow.setProcessedAt(LocalDateTime.now());
        try {
            consumeLogRepository.saveAndFlush(logRow);
        } catch (DataIntegrityViolationException dup) {
            log.info("notification event already consumed eventId={}", eventId);
            return false;
        }

        // ② 仅按报告范围解析接收人。空名单正常结束，查询失败由事务回滚并交给消息重试。
        ReportPublishedEvent evt = envelope.payload();
        Set<String> recipients = new LinkedHashSet<>(recipientClient.resolveRecipients(evt.reportScopeRef()));

        // ③ 按 (report_version_id, receiver_user_id) 唯一约束落库站内信，保障每个版本对同一用户只生成一条通知。
        String title = buildTitle(evt);
        String summary = evt.headline() != null && !evt.headline().isBlank()
                ? evt.headline()
                : ("范围 " + evt.reportScopeRef() + " · 模式 " + evt.mode());
        for (String user : recipients) {
            if (user == null || user.isBlank()) {
                continue;
            }
            String normalizedUser = user.trim();
            if (inboxRepository.findByReportVersionIdAndReceiverUserId(evt.reportVersionId(), normalizedUser).isPresent()) {
                continue;
            }
            InboxMessageEntity msg = new InboxMessageEntity();
            msg.setEventId(eventId);
            msg.setReportId(evt.reportId());
            msg.setReportVersionId(evt.reportVersionId());
            msg.setReportType(evt.reportType() == null ? "DAILY" : evt.reportType());
            msg.setMode(evt.mode() == null ? "FULL" : evt.mode());
            msg.setReportScopeRef(evt.reportScopeRef() == null ? "" : evt.reportScopeRef());
            msg.setReceiverUserId(normalizedUser);
            msg.setTitle(clip(title, 250));
            msg.setSummary(clip(summary, 480));
            msg.setReadStatus(false);
            msg.setCreatedAt(LocalDateTime.now());
            try {
                inboxRepository.saveAndFlush(msg);
            } catch (DataIntegrityViolationException dup) {
                log.info("notification inbox duplicate ignored versionId={} user={}",
                        evt.reportVersionId(), normalizedUser);
            }
        }
        return true;
    }

    @Transactional(readOnly = true)
    public List<ReportContractDtos.InboxMessageView> listForUser(String user, int limit) {
        return inboxRepository.findByReceiverUserIdOrderByCreatedAtDesc(
                        user, PageRequest.of(0, Math.max(1, Math.min(limit, 50))))
                .stream()
                .map(m -> new ReportContractDtos.InboxMessageView(
                        m.getId(), m.getEventId(), m.getReportId(), m.getReportVersionId(),
                        m.getReportType(), m.getMode(), m.getReportScopeRef(), m.getTitle(),
                        m.getSummary(), m.isReadStatus(),
                        m.getCreatedAt() == null ? null : m.getCreatedAt().toString(),
                        m.getReadAt() == null ? null : m.getReadAt().toString()))
                .toList();
    }

    @Transactional(readOnly = true)
    public long unreadCount(String user) {
        return inboxRepository.countByReceiverUserIdAndReadStatusFalse(user);
    }

    public int markRead(String user, Long id) {
        return inboxRepository.markRead(id, user, LocalDateTime.now());
    }

    public int markAllRead(String user) {
        return inboxRepository.markAllRead(user, LocalDateTime.now());
    }

    private static String buildTitle(ReportPublishedEvent evt) {
        String typeLabel = "WEEKLY".equalsIgnoreCase(evt.reportType()) ? "自动周报" : "智能日报";
        String modeLabel = "FULL".equalsIgnoreCase(evt.mode()) ? "完整版" : "基础版";
        String datePart = evt.bizDate() == null ? "" : (" " + evt.bizDate());
        return typeLabel + "已发布" + datePart + "（" + modeLabel + "）";
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
