package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 企业微信 / 邮件网关这类 HTTP 通道（{@code eagle.report.notify-channel=webhook}）。
 *
 * <p>只有 2xx 才算送达；4xx/5xx、超时、连接失败都抛异常，由通知服务记失败原因并按次数重试。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "eagle.report.notify-channel", havingValue = "webhook")
public class WebhookReportNotifier implements ReportNotifier {

    private final String url;
    private final long timeoutMs;
    private final ObjectMapper objectMapper;
    private final HttpClient client = HttpClient.newHttpClient();

    public WebhookReportNotifier(@Value("${eagle.report.notify-webhook-url:}") String url,
                                 @Value("${eagle.report.notify-timeout-ms:3000}") long timeoutMs,
                                 ObjectMapper objectMapper) {
        this.url = url;
        this.timeoutMs = timeoutMs;
        this.objectMapper = objectMapper;
    }

    @Override
    public void send(ReportNotification notification) {
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("未配置 eagle.report.notify-webhook-url");
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("eventKey", notification.getEventKey());
            body.put("type", notification.getType());
            body.put("jobId", notification.getJobId());
            body.put("message", notification.getMessage());
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException("通知通道返回 " + response.statusCode());
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("通知通道调用失败：" + e.getMessage(), e);
        }
    }

    @Override
    public String channel() {
        return "WEBHOOK";
    }
}
