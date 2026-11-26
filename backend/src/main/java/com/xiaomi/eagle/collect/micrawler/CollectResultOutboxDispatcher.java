package com.xiaomi.eagle.collect.micrawler;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/** 员工侧结果补发轮询器。 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class CollectResultOutboxDispatcher {

    private final CollectResultOutboxRepository outbox;
    private final CollectResultSink sink;
    private final CollectV3Properties properties;

    @Scheduled(fixedDelayString = "${eagle.collect.v3.employee.result-dispatch-interval-ms:3000}",
            initialDelayString = "${eagle.collect.v3.employee.result-dispatch-interval-ms:3000}")
    public void tick() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            dispatchOnce();
        } catch (Exception e) {
            log.warn("结果补发轮询异常，下一轮继续: {}", e.getMessage());
        }
    }

    public int dispatchOnce() {
        outbox.reclaimStale(LocalDateTime.now());
        List<CollectResultOutbox> pending = outbox.findByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(
                "PENDING", LocalDateTime.now(), PageRequest.of(0, 20));
        int sent = 0;
        for (CollectResultOutbox row : pending) {
            // 耗尽判定在 sink 里完成：置 FAILED 时保留正文、失败分类与最近错误。
            // 执行记录保持 COMPLETED——「员工采集完成」是既成事实，送不出去是投递问题，
            // 由老板侧对账按 RESULT_DELIVERY_FAILED 收敛任务终态。
            if (sink.trySend(row)) {
                sent++;
            }
        }
        return sent;
    }
}
