package com.xiaomi.eagle.official.readiness;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 范围就绪视图。
 *
 * <p>{@code revision} 是"这份结论建立在哪份数据上"的凭据：入参数据（各状态计数、
 * ES 可见数、未完成批次数、未修复差异数、台账状态）任何一项变化，revision 就会变；
 * 范围身份（dataset + sku + platform + 窗口 + 治理版本）也在里面，
 * 所以<b>跨范围复用 revision 必然对不上</b>。下游发布前再取一次，revision 不一致就说明结论已过期，
 * 必须重新判定，避免"检查时是 READY，发布时数据已经变了"这种最难排查的窗口。
 *
 * <p><b>未知用 -1 / null，不用 0</b>：基础设施不可达时 0 会被读成"确认没有"，
 * 0 是一个能被误当成通过的确定结论。
 *
 * @param scope           被判定到的范围（dataset + sku + platform + 窗口 + 治理版本）
 * @param esVisibleCount  ES 实际可见条数；{@code null} 表示查不到（reasons 里会有 SEARCH_UNAVAILABLE）
 * @param projectedCount  已投影条数；{@code -1} 表示 Mongo 读不到（reasons 里会有 STORE_UNAVAILABLE）
 * @param openBatches     未完成批次数；{@code -1} 表示台账读不到
 * @param unrepairedDrift 未修复的严重差异数；{@code -1} 表示审计读不到
 * @param ledgerRevision  台账凭据（范围/平台集合/覆盖状态/治理修订）；{@code null} 表示没有判定台账
 * @param zero            范围内已确认<b>真零</b>：READY + 投影 0 + 可见 0（且台账证明范围完整）。
 *                        下游必须用 {@code MetricPolicy} 的 ZERO 语义表达，不得当成缺数据。
 */
public record OfficialReadinessView(
        OfficialReadinessScope scope,
        String datasetKey,
        OfficialReadinessState state,
        List<OfficialReadinessReason> reasons,
        String revision,
        LocalDateTime checkedAt,
        Map<String, Long> counts,
        long projectedCount,
        Long esVisibleCount,
        int openBatches,
        int unrepairedDrift,
        String ledgerRevision,
        boolean zero) {

    /** 历史构造（无台账凭据）：仅给旧调用方与离线替身保留。 */
    public OfficialReadinessView(OfficialReadinessScope scope, String datasetKey, OfficialReadinessState state,
                                 List<OfficialReadinessReason> reasons, String revision,
                                 LocalDateTime checkedAt, Map<String, Long> counts, long projectedCount,
                                 Long esVisibleCount, int openBatches, int unrepairedDrift, boolean zero) {
        this(scope, datasetKey, state, reasons, revision, checkedAt, counts, projectedCount, esVisibleCount,
                openBatches, unrepairedDrift, null, zero);
    }

    /** 历史构造（无范围/无零语义）：仅给旧调用方与离线替身保留。 */
    public OfficialReadinessView(String datasetKey, OfficialReadinessState state,
                                 List<OfficialReadinessReason> reasons, String revision,
                                 LocalDateTime checkedAt, Map<String, Long> counts, long projectedCount,
                                 Long esVisibleCount, int openBatches, int unrepairedDrift) {
        this(null, datasetKey, state, reasons, revision, checkedAt, counts, projectedCount, esVisibleCount,
                openBatches, unrepairedDrift, null, false);
    }

    public boolean ready() {
        return state == OfficialReadinessState.READY;
    }

    /** 范围内确认为「真零」，可以按 ZERO 发布。 */
    public boolean zeroInScope() {
        return zero;
    }

    /** 原因里第一个稳定编码（给任务表的 errorCode 用）；没有原因返回 null。 */
    public String firstCode() {
        return reasons == null || reasons.isEmpty() ? null : reasons.get(0).code();
    }
}
