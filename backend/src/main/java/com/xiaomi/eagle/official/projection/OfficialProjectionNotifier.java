package com.xiaomi.eagle.official.projection;

import com.xiaomi.eagle.official.OfficialTimes;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * 通知派发器：扫描到期任务 → 占发送资格 → 发 MQ → 回写发送回执。
 *
 * <p><b>发送资格与投影资格是两套字段、两套 CAS</b>：这里只碰
 * {@code sendClaimId / sendLeaseUntil / sendVersion / sendToken}，
 * 既不写 {@code state} 也不写 {@code claimId}。真机踩过的坑是"通知器把文档置成
 * PROJ_CLAIMED 但自己不发 ES"，投影器只能靠接管 off-notifier-* 租约兜底，
 * 一旦兜底失效消息就静默丢失（两条任务卡在 PROJ_CLAIMED、ES 404）。
 *
 * <p>顺序不能换。先占资格再发消息，保证同一条任务只有一个实例在发（broker 里的重复消息无害，
 * 但重复的"抢占-发送-回执"会掩盖真正的积压）；先发消息再写回执，保证"回执存在 ⇒ 消息已发出"，
 * 反之（先写回执后发）在发送失败时会产生"看起来发过了"的假象。
 *
 * <p>发送失败只释放发送租约、不改 state：文档的投影义务原封不动，下一轮立刻可以重发，
 * 也不会因为 broker 抖动把 attempts 抬高（attempts 只归投影失败所有）。
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "eagle.nlp.official", name = "enabled", havingValue = "true")
public class OfficialProjectionNotifier {

    private final OfficialProjectionProperties properties;
    private final OfficialProjectionStore store;
    private final OfficialNotifyPort notifyPort;
    private final OfficialProjectCodec codec;
    private final LongSupplier clock;
    private final String instanceId;

    @Autowired
    public OfficialProjectionNotifier(OfficialProjectionProperties properties, OfficialProjectionStore store,
                                      OfficialNotifyPort notifyPort, OfficialProjectCodec codec) {
        this(properties, store, notifyPort, codec, System::currentTimeMillis);
    }

    public OfficialProjectionNotifier(OfficialProjectionProperties properties, OfficialProjectionStore store,
                                      OfficialNotifyPort notifyPort, OfficialProjectCodec codec,
                                      LongSupplier clock) {
        this.properties = properties;
        this.store = store;
        this.notifyPort = notifyPort;
        this.codec = codec;
        this.clock = clock;
        this.instanceId = "off-notifier-" + Integer.toHexString(System.identityHashCode(this));
    }

    /** 调度入口：返回本轮成功发出的通知数。 */
    public int scanOnce(int limit) {
        long now = clock.getAsLong();
        List<OfficialProjectionTask> due = store.findDue(now, limit);
        int sent = 0;
        for (OfficialProjectionTask task : due) {
            DispatchResult result = dispatch(task, "scan", false);
            if (result.sent()) {
                sent++;
            }
        }
        if (!due.isEmpty()) {
            log.info("official 通知扫描 due={} sent={}", due.size(), sent);
        }
        return sent;
    }

    /**
     * 重发窗口：一次成功派发后多久才允许再通知一次。
     *
     * <p>管理端"补偿"用它判"是否还在飞"——刚发出去的消息在窗口内重复发只会放大流量，
     * 窗口过后仍没投影完，扫描器会自动补投。
     */
    public long dispatchCooldownMs() {
        return properties.leaseMs();
    }

    /** 单条派发（对账/人工补偿复用）。taskId/version 仅作日志：真正派发的永远是 Mongo 里的最新任务。 */
    public DispatchResult dispatch(String officialKey, String taskId, long version, String reason) {
        DispatchResult notFound = new DispatchResult(officialKey, taskId, version, false, false, null,
                "文档不存在");
        return store.find(officialKey)
                .map(task -> {
                    String effective = reason;
                    if (taskId != null && task.taskId() != null && !task.taskId().equals(taskId)) {
                        effective = reason + "(taskId 已变化 " + taskId + "→" + task.taskId() + ")";
                    }
                    // 人工/对账派发是"现在就再发一次"的显式意图，跳过冷却窗口
                    return dispatch(task, effective, true);
                })
                .orElse(notFound);
    }

    private DispatchResult dispatch(OfficialProjectionTask task, String reason, boolean force) {
        if (task.task() == null) {
            return new DispatchResult(task.officialKey(), null, 0L, false, false, null, "缺 syncTask");
        }
        long now = clock.getAsLong();
        // 重发节流：一次成功派发后一个租约窗口内不再重发（消息在 broker 里，重复发只会放大流量）。
        // 窗口过后仍没投影完，就再发一次——这是"消息丢了但没人在等"的唯一兜底。
        // 发送资格本身（sendClaimId/sendLeaseUntil）在回执时按规格清空，所以节流放在策略层。
        Long lastDispatch = task.task().dispatchedAt();
        if (!force && lastDispatch != null && lastDispatch > now - properties.leaseMs()) {
            return new DispatchResult(task.officialKey(), task.taskId(), task.version(), false, false,
                    null, "距上次派发不足一个租约窗口，等消费结果");
        }
        String sendToken = instanceId + ":" + UUID.randomUUID().toString().substring(0, 8);
        boolean claimed;
        try {
            // 只占发送资格：不写 state/claimId，投影器随时可以独立认领
            claimed = store.claimDispatch(task.officialKey(), task.taskId(), task.version(), sendToken,
                    now + properties.leaseMs(), now);
        } catch (RuntimeException e) {
            return new DispatchResult(task.officialKey(), task.taskId(), task.version(), false, false,
                    null, "占发送资格异常: " + e.getMessage());
        }
        if (!claimed) {
            return new DispatchResult(task.officialKey(), task.taskId(), task.version(), false, false,
                    null, "未占发送资格（他人正在发 / 版本已变 / 已无同步义务）");
        }
        String body;
        try {
            body = codec.encode(new OfficialProjectMessage(task.taskId(), task.officialKey(),
                    task.datasetKey(), task.version(), task.task().attempts() + 1, sendToken, reason,
                    OfficialTimes.format(OfficialTimes.now())));
        } catch (RuntimeException e) {
            releaseQuietly(task, sendToken, now, "编码失败");
            return new DispatchResult(task.officialKey(), task.taskId(), task.version(), true, false,
                    null, "编码失败: " + e.getMessage());
        }
        String msgId;
        try {
            msgId = notifyPort.send(task.officialKey(), body);
        } catch (Exception e) {
            log.warn("official 通知发送失败 key={} task={}（释放发送租约，下轮重发）: {}",
                    task.officialKey(), task.taskId(), e.getMessage());
            releaseQuietly(task, sendToken, now, "发送失败");
            return new DispatchResult(task.officialKey(), task.taskId(), task.version(), true, false,
                    null, "发送失败: " + e.getMessage());
        }
        try {
            // 只写回执字段：state/claimId 一律不碰（消费可能已经先完成，此时必须是 PROJECTED）
            boolean recorded = store.markDispatched(task.officialKey(), task.taskId(), task.version(),
                    sendToken, msgId, now);
            if (!recorded) {
                log.warn("official 回执未落（版本已推进或发送资格已换手）key={} task={} v={}"
                                + "（消息已发出，新版会由下一轮扫描补投）",
                        task.officialKey(), task.taskId(), task.version());
            }
        } catch (RuntimeException e) {
            log.warn("official 回执写入失败 key={}: {}（消息已发出，重复投递无害）",
                    task.officialKey(), e.getMessage());
        }
        return new DispatchResult(task.officialKey(), task.taskId(), task.version(), true, true, msgId, null);
    }

    /** 发送失败只交还发送资格：state 不动，所以下一轮扫描立刻能看到它。 */
    private void releaseQuietly(OfficialProjectionTask task, String sendToken, long now, String why) {
        try {
            store.releaseDispatch(task.officialKey(), task.taskId(), task.version(), sendToken, now);
        } catch (RuntimeException e) {
            log.warn("official 释放发送资格失败 key={}（{}）: {}（等租约到期自动失效）",
                    task.officialKey(), why, e.getMessage());
        }
    }

    /** 派发结论（运维接口与单测共用）。 */
    public record DispatchResult(String officialKey, String taskId, long version, boolean claimed,
                                 boolean sent, String msgId, String detail) {
    }
}
