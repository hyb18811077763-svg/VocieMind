package com.xiaomi.eagle.test.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.xiaomi.eagle.report.LogReportNotifier;
import com.xiaomi.eagle.report.ReportNotification;
import com.xiaomi.eagle.report.ReportNotificationRepository;
import com.xiaomi.eagle.report.ReportNotificationService;
import com.xiaomi.eagle.report.ReportProperties;
import com.xiaomi.eagle.report.WebhookReportNotifier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ③ 运维通知：通道确认成功才记 SENT，失败记原因并重试，重复事件只投一次。
 */
class ReportNotificationServiceTest {

    private HttpServer server;
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<String> lastBody = new AtomicReference<>("");

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            calls.incrementAndGet();
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private WebhookReportNotifier webhook() {
        return new WebhookReportNotifier("http://127.0.0.1:" + server.getAddress().getPort() + "/hook",
                1500L, new ObjectMapper());
    }

    private ReportNotification notification(String key) {
        ReportNotification notification = new ReportNotification();
        notification.setEventKey(key);
        notification.setJobId(7L);
        notification.setType("PUBLISHED");
        notification.setMessage("日报已发布");
        notification.setStatus("PENDING");
        notification.setNextAttemptAt(LocalDateTime.now());
        return notification;
    }

    /** 通道成功：记 SENT、次数 +1、带上业务事件标识。 */
    @Test
    void marksSentOnlyAfterChannelConfirms() {
        ReportNotificationRepository repository = mock(ReportNotificationRepository.class);
        ReportNotificationService service = new ReportNotificationService(repository, new ReportProperties(),
                webhook());
        ReportNotification notification = notification("REPORT_PUBLISHED:1");

        service.deliver(notification);

        assertEquals("SENT", notification.getStatus());
        assertEquals(1, notification.getAttempts());
        assertNotNull(notification.getSentAt());
        assertEquals(1, calls.get());
        assertTrue(lastBody.get().contains("REPORT_PUBLISHED:1"));
    }

    /** 通道失败：记原因、留在 PENDING 等重试，不假装已发送。 */
    @Test
    void keepsPendingAndRecordsReasonWhenChannelFails() {
        status.set(500);
        ReportNotificationRepository repository = mock(ReportNotificationRepository.class);
        ReportNotificationService service = new ReportNotificationService(repository, new ReportProperties(),
                webhook());
        ReportNotification notification = notification("REPORT_FAILED:7:2");

        service.deliver(notification);

        assertEquals("PENDING", notification.getStatus());
        assertEquals(1, notification.getAttempts());
        assertTrue(notification.getLastError().contains("500"));
        assertTrue(notification.getNextAttemptAt().isAfter(LocalDateTime.now()));
    }

    /** 重试到上限：状态转 FAILED，不再无限重投。 */
    @Test
    void marksFailedAfterAttemptsExhausted() {
        status.set(503);
        ReportProperties properties = new ReportProperties();
        properties.setNotifyAttempts(2);
        ReportNotificationRepository repository = mock(ReportNotificationRepository.class);
        ReportNotificationService service = new ReportNotificationService(repository, properties, webhook());
        ReportNotification notification = notification("REPORT_TIMEOUT:7");
        notification.setAttempts(1);

        service.deliver(notification);

        assertEquals("FAILED", notification.getStatus());
        assertEquals(2, notification.getAttempts());
    }

    /** 同一业务事件重复触发：复用已有记录，不产生第二条。 */
    @Test
    void deduplicatesByEventKey() {
        ReportNotificationRepository repository = mock(ReportNotificationRepository.class);
        ReportNotification existing = notification("REPORT_PUBLISHED:9");
        when(repository.findByEventKey(eq("REPORT_PUBLISHED:9"))).thenReturn(Optional.of(existing));
        ReportNotificationService service = new ReportNotificationService(repository, new ReportProperties(),
                new LogReportNotifier());

        ReportNotification result = service.record("REPORT_PUBLISHED:9", 9L, "PUBLISHED", "重复触发");

        assertEquals(existing, result);
        verify(repository, never()).save(any());
    }

    /** 没配 webhook 地址时不能静默成功，必须报错让通知服务记失败。 */
    @Test
    void webhookWithoutUrlFailsLoudly() {
        WebhookReportNotifier notifier = new WebhookReportNotifier("", 1000L, new ObjectMapper());
        assertThrows(IllegalStateException.class, () -> notifier.send(notification("X")));
    }
}
