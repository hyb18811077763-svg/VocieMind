package com.xiaomi.eagle.ai.v2.spring;

import com.xiaomi.eagle.ai.v2.AiRequestService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 周期恢复：只回收租约已过期的 RUNNING，并重新分派 PENDING。
 * 不再在启动时无差别失败其他副本持有的 RUNNING。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.ai.v2", name = "recovery-enabled",
        havingValue = "true", matchIfMissing = true)
public class AiRequestRecoveryJob {

    private final AiRequestService service;

    @Scheduled(initialDelayString = "${eagle.ai.v2.recovery-initial-delay-ms:5000}",
            fixedDelayString = "${eagle.ai.v2.recovery-interval-ms:15000}")
    public void tick() {
        try {
            service.recoverOnce();
        } catch (RuntimeException e) {
            log.warn("ai.v2 periodic recovery failed: {}", e.getMessage());
        }
    }
}
