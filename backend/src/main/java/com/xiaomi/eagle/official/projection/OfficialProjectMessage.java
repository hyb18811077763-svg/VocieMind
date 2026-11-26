package com.xiaomi.eagle.official.projection;

/**
 * 投影通知消息（新 topic {@code voicemind-index-project}，与采集 topic 完全分开）。
 *
 * <p>消息<b>只携带定位信息</b>，不携带文档内容：内容以 Mongo 为准（规格 C5），
 * 否则乱序投递会把旧内容"重放"到新版本上。{@code version} 只用于日志与快速判陈旧，
 * 不是权威值——消费者一定回查 Mongo。
 */
public record OfficialProjectMessage(
        String taskId,
        String officialKey,
        String datasetKey,
        long version,
        int attempt,
        String claimId,
        String reason,
        String notifiedAt) {
}
