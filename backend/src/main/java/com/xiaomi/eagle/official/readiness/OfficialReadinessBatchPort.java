package com.xiaomi.eagle.official.readiness;

import java.util.List;

/**
 * 接收台账侧的"未完成批次"查询（就绪检查只读，绝不改批次）。
 *
 * <p>为什么抽成端口：批次状态在 MySQL、投影状态在 Mongo、可见性在 ES，
 * 三个系统任何一处失败都必须能被单独替换成离线替身，否则"ES 不可达不得当作 0"
 * 这类结论只能靠真实环境验证。
 */
public interface OfficialReadinessBatchPort {

    /** 该数据集下所有未完成（state != DONE）的批次，最多 limit 条。 */
    List<BatchLag> openBatches(String datasetKey, int limit);

    /**
     * 一个未完成批次。
     *
     * @param registered 已登记的成员数；小于 {@code total} 说明有成员没登记（重投要按 eventId 补）
     */
    record BatchLag(String ingestBatchId, String state, int total, long registered) {

        public boolean membersMissing() {
            return registered < total;
        }

        /** 给运维看的一句话（批次号 + 状态 + 成员缺口）。 */
        public String describe() {
            return ingestBatchId + "(" + state + " " + registered + "/" + total + ")";
        }
    }
}
