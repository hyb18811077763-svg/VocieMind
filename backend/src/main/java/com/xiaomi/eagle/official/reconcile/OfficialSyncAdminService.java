package com.xiaomi.eagle.official.reconcile;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.official.OfficialTimes;
import com.xiaomi.eagle.official.projection.OfficialProjectionNotifier;
import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import com.xiaomi.eagle.official.projection.OfficialProjectionStore;
import com.xiaomi.eagle.official.projection.OfficialProjectionTask;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 同步状态查询 / 异常列表 / 人工补偿（管理端唯一的写入口）。
 *
 * <p>补偿的语义只有一条：<b>CAS 重登最新版本任务，然后交给正常链路</b>。
 * 它不会直接写 ES，所以"人工补偿"与"正常投递"永远走同一套 409/版本规则，
 * 不存在"补偿脚本悄悄覆盖正式索引"这种事故面。
 *
 * <p>幂等：同一个 key 重复点补偿，第二次会看到"投影认领中 / 发送槽被占 / 刚派发未过窗口"
 * 或 PROJECTED 直接返回，不会重复派发消息（消息重复本身也无害，但会让排障日志失真）。
 */
@Slf4j
@Service
public class OfficialSyncAdminService {

    private final OfficialProjectionStore store;
    private final OfficialReconcileAuditStore audit;
    private final ObjectProvider<OfficialProjectionNotifier> notifierProvider;
    private final ObjectProvider<OfficialIndexReconciler> reconcilerProvider;
    /** 通知器未启用时的重发窗口兜底（与默认租约一致，仅用于"是否还在飞"的判断）。 */
    private static final long DEFAULT_RESEND_WINDOW_MS = 120_000L;

    /** 缺省数据集：管理端不传时按配置的官方数据集查，别把 null 拼进 ES 查询（term 字段名为空会 400）。 */
    private final String defaultDatasetKey;

    public OfficialSyncAdminService(OfficialProjectionStore store, OfficialReconcileAuditStore audit,
                                    ObjectProvider<OfficialProjectionNotifier> notifierProvider,
                                    ObjectProvider<OfficialIndexReconciler> reconcilerProvider,
                                    com.xiaomi.eagle.official.OfficialNlpProperties properties) {
        this.store = store;
        this.audit = audit;
        this.notifierProvider = notifierProvider;
        this.reconcilerProvider = reconcilerProvider;
        this.defaultDatasetKey = properties.getDatasetKey();
    }

    private String dataset(String datasetKey) {
        return org.springframework.util.StringUtils.hasText(datasetKey) ? datasetKey : defaultDatasetKey;
    }

    public StatusView status(String datasetKey, int limit) {
        datasetKey = dataset(datasetKey);
        Map<String, Long> counts = store.countByState(datasetKey);
        List<TaskBrief> failed = brief(store.browse(datasetKey, OfficialProjectionStates.FAILED, limit));
        List<TaskBrief> quarantined = brief(store.browse(datasetKey,
                OfficialProjectionStates.QUARANTINED, limit));
        List<TaskBrief> pending = brief(store.browse(datasetKey, OfficialProjectionStates.PENDING, limit));
        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        long done = counts.getOrDefault(OfficialProjectionStates.PROJECTED, 0L);
        double rate = total == 0 ? 1.0 : (double) done / total;
        return new StatusView(datasetKey, LocalDateTime.now(OfficialTimes.ZONE), total, counts, rate,
                failed, quarantined, pending, audit.recent(datasetKey, limit));
    }

    public List<OfficialReconcileAuditStore.Entry> anomalies(String datasetKey, int limit) {
        datasetKey = dataset(datasetKey);
        return audit.recent(datasetKey, limit);
    }

    /**
     * 人工补偿：读当前状态 → （必要时）CAS 重登 → 派发 → 回读复验 → 落审计。
     * 返回的 {@code stateAfter} 就是"复验结果"，调用方（前端/运维）据此判断是否还需要等。
     */
    public CompensationView compensate(String officialKey, String reason, String operator) {
        if (!StringUtils.hasText(officialKey)) {
            throw new BusinessException(400, "officialKey 不能为空");
        }
        OfficialProjectionTask task = store.find(officialKey)
                .orElseThrow(() -> new BusinessException(404, "官方文档不存在: " + officialKey));
        String state = task.state();
        long now = System.currentTimeMillis();
        String action;
        String msgId = null;
        String detail;

        OfficialProjectionNotifier notifier = notifierProvider.getIfAvailable();
        String inFlightDetail = inFlightDetail(task, now, notifier);
        if (OfficialProjectionStates.isProjected(state) && task.task() != null
                && task.task().esVersion() != null && task.task().esVersion() == task.version()) {
            action = "ALREADY_PROJECTED";
            detail = "已是 PROJECTED 且版本一致；若怀疑 ES 丢文档，请先跑对账确认";
        } else if (inFlightDetail != null) {
            // 两套租约分离后，通知器不再把 state 改成 PROJ_CLAIMED：还在飞要看发送槽/重发窗口，
            // 不能只看 state（否则连点补偿会连发两条消息）。
            action = "ALREADY_IN_FLIGHT";
            detail = inFlightDetail;
        } else {
            boolean requeued;
            try {
                requeued = store.requeue(officialKey, task.taskId(), task.version(), operator,
                        StringUtils.hasText(reason) ? reason : "人工补偿", now);
            } catch (RuntimeException e) {
                throw new BusinessException(503, "重登失败: " + e.getMessage());
            }
            if (!requeued) {
                OfficialProjectionTask latest = store.find(officialKey).orElse(task);
                action = "CAS_MISMATCH";
                detail = "taskId/version 已变化（当前 " + latest.taskId() + "@v" + latest.version()
                        + "），未重登，请重试";
                auditCompensate(officialKey, "REQUEUE", operator, reason, action, detail);
                return new CompensationView(officialKey, action, latest.taskId(), latest.version(),
                        latest.state(), null, detail);
            }
            action = "REQUEUED";
            detail = "已重登为 PENDING@v" + task.version();
            if (notifier == null) {
                detail += "；通知器未启用，等扫描器派发";
            } else {
                OfficialProjectionNotifier.DispatchResult dispatch =
                        notifier.dispatch(officialKey, task.taskId(), task.version(), "manual:" + operator);
                msgId = dispatch.msgId();
                detail += dispatch.sent() ? "；已派发 msgId=" + msgId
                        : "；派发未完成（" + dispatch.detail() + "），扫描器会补投";
                action = dispatch.sent() ? "REQUEUED_AND_DISPATCHED" : "REQUEUED";
            }
        }

        OfficialProjectionTask after = store.find(officialKey).orElse(task);
        // 复验：补偿后重新读一次状态（幂等判定、告警、前端提示都靠它，不能只写进审计）
        String recheck = detail + "；复验 state=" + after.state() + " task=" + after.taskId()
                + "@v" + after.version();
        auditCompensate(officialKey, action.startsWith("ALREADY") ? "NOOP" : "REQUEUE", operator, reason,
                action, recheck);
        log.info("official 人工补偿 key={} operator={} action={} stateAfter={}", officialKey, operator,
                action, after.state());
        return new CompensationView(officialKey, action, after.taskId(), after.version(), after.state(),
                msgId, recheck);
    }

    public ReconcileView runReconcile(String datasetKey, String operator) {
        OfficialIndexReconciler reconciler = reconcilerProvider.getIfAvailable();
        if (reconciler == null) {
            throw new BusinessException(503, "对账组件未启用（eagle.nlp.official.enabled=false）");
        }
        OfficialIndexReconciler.Report report = reconciler.run(dataset(datasetKey), true, operator);
        return new ReconcileView(report.at(), report.datasetKey(), report.findings().size(), report.counts(),
                report.requeued(), report.errors());
    }

    /**
     * "是否还在飞"（重复补偿没有意义）：投影认领中 / 发送槽被占 / 刚派发未过重发窗口。
     *
     * @return 非 null 时即为给运维看的原因
     */
    private String inFlightDetail(OfficialProjectionTask task, long now, OfficialProjectionNotifier notifier) {
        OfficialProjectionTask.SyncTask t = task.task();
        if (t == null) {
            return null;
        }
        if (OfficialProjectionStates.CLAIMED.equals(task.state())
                && t.leaseUntil() != null && t.leaseUntil() > now) {
            return "已被投影器 claimId=" + t.claimId() + " 持有，租约至 " + t.leaseUntil();
        }
        if (t.sendClaimId() != null && t.sendLeaseUntil() != null && t.sendLeaseUntil() > now) {
            return "发送资格被 " + t.sendClaimId() + " 持有，租约至 " + t.sendLeaseUntil();
        }
        long window = notifier == null ? DEFAULT_RESEND_WINDOW_MS : notifier.dispatchCooldownMs();
        if (t.dispatchedAt() != null && t.dispatchedAt() > now - window) {
            return "已于 " + t.dispatchedAt() + " 派发（mqMsgId=" + t.mqMsgId()
                    + "），等消费结果；窗口过后扫描器会自动补投";
        }
        return null;
    }

    private void auditCompensate(String officialKey, String kind, String operator, String reason,
                                 String result, String detail) {
        audit.record(new OfficialReconcileAuditStore.Entry(null, null, officialKey, null, null, null, null,
                null, kind, operator, StringUtils.hasText(reason) ? reason : "人工补偿", result, detail,
                LocalDateTime.now(OfficialTimes.ZONE)));
    }

    private List<TaskBrief> brief(List<OfficialProjectionTask> tasks) {
        List<TaskBrief> out = new ArrayList<>(tasks.size());
        for (OfficialProjectionTask task : tasks) {
            OfficialProjectionTask.SyncTask t = task.task();
            out.add(new TaskBrief(task.officialKey(), task.taskId(), task.state(), task.version(),
                    t == null ? 0 : t.attempts(), t == null ? null : t.lastError(),
                    t == null ? null : t.nextAttemptAt(), t == null ? null : t.esVersion(),
                    task.updatedAt()));
        }
        return out;
    }

    /** 状态总览。{@code projectedRate} 供看板直接用，避免前端自己算错分母。 */
    public record StatusView(String datasetKey, LocalDateTime at, long total, Map<String, Long> counts,
                             double projectedRate, List<TaskBrief> failed, List<TaskBrief> quarantined,
                             List<TaskBrief> pending, List<OfficialReconcileAuditStore.Entry> lastAudits) {
    }

    public record TaskBrief(String officialKey, String taskId, String state, long version, int attempts,
                            String lastError, Long nextAttemptAt, Long esVersion, String updatedAt) {
    }

    public record CompensationView(String officialKey, String action, String taskId, long version,
                                   String stateAfter, String msgId, String detail) {
    }

    public record ReconcileView(LocalDateTime at, String datasetKey, int findings,
                                Map<String, Integer> counts, int requeued, List<String> errors) {
    }
}
