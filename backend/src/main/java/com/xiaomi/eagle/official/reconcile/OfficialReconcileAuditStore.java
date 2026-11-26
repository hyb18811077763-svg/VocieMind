package com.xiaomi.eagle.official.reconcile;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 对账审计（保留证据，不改 ES）。
 *
 * <p>为什么必须落库：对账的价值在于"事后能证明当时判了什么、谁点的补偿、补偿后复验成什么样"。
 * 只打日志的话，第二天有人问"上周那批 409 隔离后来怎么处理的"，就只剩日志检索了。
 */
public interface OfficialReconcileAuditStore {

    void record(Entry entry);

    List<Entry> recent(String datasetKey, int limit);

    record Entry(
            Long id,
            String datasetKey,
            String officialKey,
            Long docId,
            String category,
            String mongoTaskId,
            Long mongoVersion,
            Long esVersion,
            String action,
            String operator,
            String reason,
            String result,
            String detail,
            LocalDateTime createdAt) {
    }
}
