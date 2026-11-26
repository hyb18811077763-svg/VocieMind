package com.xiaomi.eagle.official.projection;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 通知派发的定时入口（与消费解耦：broker 停着时它仍在抢占并尝试发送，失败就等下一轮）。
 *
 * <p>只做调度，不做逻辑——派发语义在 {@link OfficialProjectionNotifier}，可离线测试。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.nlp.official", name = "enabled", havingValue = "true")
public class OfficialProjectionScanner {

    private final OfficialProjectionProperties properties;
    private final OfficialProjectionNotifier notifier;

    @Scheduled(fixedDelayString = "${eagle.nlp.official.projection.scan-interval-ms:3000}",
            initialDelayString = "${eagle.nlp.official.projection.scan-interval-ms:3000}")
    public void tick() {
        try {
            notifier.scanOnce(properties.getScanMaxPerRound());
        } catch (RuntimeException e) {
            log.warn("official 通知扫描异常: {}", e.getMessage());
        }
    }
}
