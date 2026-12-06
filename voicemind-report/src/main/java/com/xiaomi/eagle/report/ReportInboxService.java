package com.xiaomi.eagle.report;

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
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 报告站内信服务：消费幂等（notify_consume_log）+ 接收人解析 + 站内信落库（uk_notify_inbox_ver_user）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportInboxService {

    private final InboxConsumeLogRepository consumeLogRepository;
    private final InboxMessageRepository inboxRepository;
    private final ReportAccessGuard accessGuard;

    @Transactional
    public boolean processPublishedEvent(EventEnvelope<ReportPublishedEvent> envelope,
                                         List<String> resolvedRecipients) {
        if (envelope == null || envelope.eventId() == null || envelope.payload() == null) {
            throw new IllegalArgumentException("事件信封或载荷不能为空");
        }
        String eventId = envelope.eventId();
        if (consumeLogRepository.findByEventId(eventId).isPresent()) {
            return false;
        }
        InboxConsumeLogEntity logRow = new InboxConsumeLogEntity();
        logRow.setEventId(eventId);
        logRow.setEventType(envelope.eventType() == null ? "REPORT_PUBLISHED" : envelope.eventType());
        logRow.setConsumerGroup("voicemind-report-inbox");
        logRow.setStatus("PROCESSED");
        logRow.setProcessedAt(LocalDateTime.now());
        try {
            consumeLogRepository.saveAndFlush(logRow);
        } catch (DataIntegrityViolationException dup) {
            log.info("inbox event already consumed eventId={}", eventId);
            return false;
        }

        ReportPublishedEvent evt = envelope.payload();
        Set<String> recipients = new LinkedHashSet<>();
        if (resolvedRecipients != null && !resolvedRecipients.isEmpty()) {
            recipients.addAll(resolvedRecipients);
        } else {
            recipients.addAll(resolveAuthorizedUsers(evt.reportScopeRef()));
        }
        if (recipients.isEmpty()) {
            recipients.add("admin");
        }

        String title = buildTitle(evt);
        String summary = evt.headline() != null && !evt.headline().isBlank()
                ? evt.headline()
                : ("范围 " + evt.reportScopeRef() + " · 模式 " + evt.mode());
        for (String user : recipients) {
            if (user == null || user.isBlank()) {
                continue;
            }
            if (inboxRepository.findByReportVersionIdAndReceiverUserId(evt.reportVersionId(), user).isPresent()) {
                continue;
            }
            InboxMessageEntity msg = new InboxMessageEntity();
            msg.setEventId(eventId);
            msg.setReportId(evt.reportId());
            msg.setReportVersionId(evt.reportVersionId());
            msg.setReportType(evt.reportType() == null ? "DAILY" : evt.reportType());
            msg.setMode(evt.mode() == null ? "FULL" : evt.mode());
            msg.setReportScopeRef(evt.reportScopeRef() == null ? "" : evt.reportScopeRef());
            msg.setReceiverUserId(user);
            msg.setTitle(clip(title, 250));
            msg.setSummary(clip(summary, 480));
            msg.setReadStatus(false);
            msg.setCreatedAt(LocalDateTime.now());
            try {
                inboxRepository.saveAndFlush(msg);
            } catch (DataIntegrityViolationException dup) {
                log.info("inbox duplicate ignored versionId={} user={}", evt.reportVersionId(), user);
            }
        }
        return true;
    }

    public List<String> resolveAuthorizedUsers(String reportScopeRef) {
        List<String> matched = new ArrayList<>();
        for (String candidate : accessGuard.configuredCandidateUsers()) {
            if (accessGuard.canUserReadScope(candidate, reportScopeRef)) {
                matched.add(candidate);
            }
        }
        return matched;
    }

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
