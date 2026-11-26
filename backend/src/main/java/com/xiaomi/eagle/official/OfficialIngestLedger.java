package com.xiaomi.eagle.official;

import java.util.List;
import java.util.Optional;

/**
 * MySQL 侧的全部写入（批次台账 + 批次成员 + 关键变更审计）。
 *
 * <p>为什么把三张表收进一个边界：
 * <ul>
 *   <li>接收服务的"记录发生了什么"与"Mongo 里写了什么"必须分开测试，
 *       这样单测能用内存台账验证幂等/补登，而不需要 MySQL；</li>
 *   <li>补登语义集中在一处：{@code register} 判断重复/续做，{@code addMember} 按 eventId 去重。</li>
 * </ul>
 */
public interface OfficialIngestLedger {

    /**
     * 登记批次。
     *
     * <ul>
     *   <li>{@code duplicate=true}：批次已完成且请求摘要一致——直接返回 duplicated，不做任何 Mongo 写入；</li>
     *   <li>{@code resumed=true}：批次存在但未完成（上次中断/登记失败）——重放条目，成员按 eventId 去重补登；</li>
     *   <li>两者都 false：新建，状态 RECEIVED。</li>
     * </ul>
     *
     * <p>同 batchId 但 requestHash 不同必须抛 409：否则上游会以为旧结论被覆盖。
     */
    Registration register(String ingestBatchId, String requestHash, String datasetKey, String source,
                          Integer govVersion, int resultVersion, int total);

    /** 补登成员；已存在（同批次同 eventId）返回 false，不产生重复行。 */
    boolean addMember(Member member);

    /** 记一条关键变更；只对 OK / STALE / CONFLICT 调用。 */
    void audit(Audit audit);

    void finish(String ingestBatchId, Counters counters, String state, String message);

    /** 处理中断（Mongo 不可用、成员登记失败）时尽力把批次标成 PARTIAL，便于重投续做。 */
    void markPartial(String ingestBatchId, String message);

    Optional<OfficialNlpDtos.BatchView> view(String ingestBatchId);

    List<Member> members(String ingestBatchId);

    long memberCount(String ingestBatchId);

    /** 批次登记结论。 */
    record Registration(boolean duplicate, boolean resumed, int total, String state, int resumes) {
    }

    record Member(String ingestBatchId, int index, String eventId, String officialKey, String taskId,
                  String source, String sourceCommentId, int resultVersion, String payloadHash,
                  String outcome, String reason, boolean written) {
    }

    record Audit(String officialKey, String taskId, String datasetKey, String ingestBatchId, String eventId,
                 String sourceCommentId, Integer fromVersion, Integer toVersion, String outcome,
                 String changedFields) {
    }

    record Counters(int accepted, int updated, int duplicated, int stale, int conflicted, int rejected) {
    }
}
