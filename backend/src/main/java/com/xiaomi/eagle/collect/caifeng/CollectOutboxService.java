package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.contract.CollectContracts;
import com.xiaomi.eagle.collect.contract.CollectMessageCodec;
import com.xiaomi.eagle.collect.contract.CollectTaskMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * 派发事件写入。
 *
 * <p>「任务落库」和「消息可发」必须同一个事务：先写 Outbox 再谈发送，
 * 发送失败只是稍后补发，不会出现「任务在库里但从来没发出去」。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CollectOutboxService {

    /**
     * 带偏移量的时间戳。消息里必须能看出时刻，只有本地时间的话，
     * 员工侧和归档侧都得猜时区，分区也就没法自证是 Asia/Shanghai。
     */
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private final CollectOutboxRepository outbox;
    private final CollectMessageCodec codec;
    private final CollectV3Properties properties;

    /**
     * 为任务生成一条待发送事件，返回事件 ID（调用方负责写入任务表的 event_id）。
     *
     * <p>首批派发用随机 ID；后继派发要用 {@link #enqueueStable}，否则重投/对账会造出第二条事件。
     */
    public String enqueue(CollectTask task) {
        return insert(task, UUID.randomUUID().toString());
    }

    /**
     * 用稳定业务键生成事件：同一个 seed 永远得到同一个 eventId。
     *
     * <p>后继任务的派发可能被重复触发（结果重投、对账补写），稳定 ID 加上
     * {@code uk_collect_outbox_event} 唯一约束，保证「同一个后继任务只有一条派发事件」。
     * 已存在时直接返回旧 ID，不重复插入。
     */
    public String enqueueStable(CollectTask task, String seed) {
        return insert(task, stableEventId(seed));
    }

    /**
     * 由业务 seed 推导事件 ID。
     *
     * <p>单独暴露出来：重新派发要先条件更新任务表（拿到 eventId 才写得进去）再写 Outbox，
     * 两处必须用同一个推导，否则唯一约束和任务表记录的 eventId 会对不上。
     */
    public String stableEventId(String seed) {
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private String insert(CollectTask task, String eventId) {
        if (outbox.findByEventId(eventId).isPresent()) {
            log.debug("派发事件已存在，复用: taskId={} eventId={}", task.getId(), eventId);
            return eventId;
        }
        String now = OffsetDateTime.now(CollectContracts.BUSINESS_ZONE).format(ISO);
        CollectTaskMessage message = new CollectTaskMessage(
                CollectContracts.SCHEMA_VERSION,
                eventId,
                task.getBatchId(),
                task.getId(),
                task.getTaskType(),
                task.getSource(),
                task.getTarget(),
                task.getMaxItems(),
                task.getDependsOnTaskId(),
                task.getProductId(),
                task.getProductTitle(),
                now,
                task.getExecutionVersion() == null ? 1 : task.getExecutionVersion());

        CollectOutbox row = new CollectOutbox();
        row.setEventId(eventId);
        row.setTaskId(task.getId());
        row.setBatchId(task.getBatchId());
        row.setTopic(CollectContracts.TOPIC_TASK);
        row.setMessage(codec.encode(message));
        row.setStatus("PENDING");
        row.setAttempts(0);
        row.setNextAttemptAt(LocalDateTime.now());
        row.setCreatedAt(LocalDateTime.now());
        outbox.save(row);
        return eventId;
    }

    /** 发送失败后的重试退避：指数增长，封顶 5 分钟。 */
    public LocalDateTime nextAttempt(int attempts) {
        long base = Math.max(properties.getOutbox().getRetryDelaySeconds(), 1);
        long delay = Math.min(base << Math.min(attempts, 6), 300);
        return LocalDateTime.now().plusSeconds(delay);
    }
}
