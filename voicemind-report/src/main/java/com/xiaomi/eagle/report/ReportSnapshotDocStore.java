package com.xiaomi.eagle.report;

/**
 * 不可变数据快照文档存储（L7）。
 *
 * <p>为什么需要「不可变」而不是普通写入：报告版本一旦发布，历史页面、PDF、审计
 * 都要能回答「这份报告当时基于哪份数据」。同一 {@code docId}（= reportVersionId）
 * 只允许一份内容；重复写入只要摘要一致就幂等返回，摘要不同直接冲突失败。
 *
 * <p>生产走 MongoDB（{@code eagle.report.body-store=mongo}），本地/测试走关系库兜底，
 * 两者语义相同，发布逻辑不分支。
 */
public interface ReportSnapshotDocStore {

    /**
     * 条件写入并确认可读。
     *
     * @return 实际生效的摘要（幂等命中时与入参相同）
     * @throws ReportContentConflictException 同一 docId 已有不同摘要的内容
     */
    String putIfAbsent(String docId, String sha256, String body);

    /** 读快照；不存在返回 null。 */
    String read(String docId);

    /** 存储类型：MONGO / RDB，写进报告版本便于排查。 */
    String kind();
}
