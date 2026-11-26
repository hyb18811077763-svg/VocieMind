package com.xiaomi.eagle.official.projection;

import java.util.List;

/**
 * 一次投影（可能合并多条通知）的结果。
 *
 * <p>核心语义是 {@link Item#settled()}：<b>ACK 之前必须能证明"已写进 ES"或"义务已留在 Mongo"</b>。
 * 每个出口对应一个 outcome，只有 {@link Outcome#STATE_UNRECORDED} 是"两头空"——
 * ES 没写成，Mongo 状态也没落，此时绝不能 ACK，否则消息丢了就再没人知道该补。
 */
public record OfficialProjectionReport(String claimId, List<Item> items) {

    public enum Outcome {
        /** 写成功。 */
        PROJECTED(true),
        /** 409 且核实为同版同摘要：已经写进去了，算成功。 */
        STALE_ACCEPTED(true),
        /** 409 但版本/内容不符：隔离，人工确认（不自动覆盖别人的文档）。 */
        QUARANTINED(true),
        /** 不可重试失败（mapping 缺字段等）：落 FAILED，义务留在 Mongo。 */
        FAILED_RETAINED(true),
        /** 可重试失败：已写 nextAttemptAt，下一轮扫描会补。 */
        RETRY_SCHEDULED(true),
        /** 已经是 PROJECTED。 */
        SKIPPED_DONE(true),
        /** 别人持有有效租约，重复投递无害。 */
        SKIPPED_LOCKED(true),
        /** 通知版本已过期（Mongo 里换了新 taskId），下一轮按新版本处理。 */
        VERSION_MOVED(true),
        /** 文档不存在（被清理）。 */
        NOT_FOUND(true),
        /** 写 ES 成功但状态没写进 Mongo（租约被接管）：新持有者会完成，可以 ACK。 */
        LOST_LEASE(true),
        /** 写 ES 失败且 Mongo 状态写入也失败：两头空，禁止 ACK。 */
        STATE_UNRECORDED(false);

        private final boolean obligationSettled;

        Outcome(boolean obligationSettled) {
            this.obligationSettled = obligationSettled;
        }

        public boolean obligationSettled() {
            return obligationSettled;
        }
    }

    public record Item(String officialKey, String taskId, long version, Outcome outcome, String detail) {
        public boolean settled() {
            return outcome.obligationSettled();
        }
    }

    /** ACK 判定：任一条"两头空"就必须重投。 */
    public boolean allSettled() {
        return items.stream().allMatch(Item::settled);
    }

    public int count(Outcome... outcomes) {
        java.util.Set<Outcome> wanted = java.util.EnumSet.noneOf(Outcome.class);
        wanted.addAll(List.of(outcomes));
        return (int) items.stream().filter(i -> wanted.contains(i.outcome())).count();
    }

    public int total() {
        return items.size();
    }
}
