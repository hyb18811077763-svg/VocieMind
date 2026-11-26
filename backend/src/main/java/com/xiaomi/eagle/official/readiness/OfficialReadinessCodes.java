package com.xiaomi.eagle.official.readiness;

/**
 * 就绪原因的稳定编码（前端/告警按 code 分支，不解析中文）。
 *
 * <p>为什么每条检查项单独一个 code：运维处置动作完全不同——
 * 未完成批次要上游重投，投影未完成要等扫描器，永久失败要修 mapping 后补偿，
 * 对账差异要人工确认"该删哪份"。合并成一个 NOT_READY 字符串等于把处置手册丢掉。
 */
public final class OfficialReadinessCodes {

    /** 存在未 DONE 的接收批次，或批次成员少于声明条数。 */
    public static final String INGEST_PENDING = "INGEST_PENDING";
    /** 仍有 PENDING / PROJ_CLAIMED 文档（投影链路未跑完）。 */
    public static final String PROJECTION_PENDING = "PROJECTION_PENDING";
    /** FAILED（不可重试或次数用尽）。 */
    public static final String PROJECTION_FAILED = "PROJECTION_FAILED";
    /** PROJ_QUARANTINED（409 同版异内容，禁止自动覆盖）。 */
    public static final String PROJECTION_QUARANTINED = "PROJECTION_QUARANTINED";
    /** ES 不可达/查询失败：可见数未知（不是 0）。 */
    public static final String SEARCH_UNAVAILABLE = "SEARCH_UNAVAILABLE";
    /**
     * 存储侧不可达/查询失败（Mongo 投影计数、MySQL 接收台账/对账审计）：
     * 对应数量未知（不是 0），整份结论必须降为 UNKNOWN。
     */
    public static final String STORE_UNAVAILABLE = "STORE_UNAVAILABLE";
    /** 服务内部未预期异常（控制器兜底）：结论未知，需看日志。 */
    public static final String INTERNAL_ERROR = "INTERNAL_ERROR";
    /** ES 实际可见数与已投影数不等。 */
    public static final String SEARCH_NOT_VISIBLE = "SEARCH_NOT_VISIBLE";
    /** 最近对账仍有未修复的严重差异（缺失 / 落后 / 同版异内容）。 */
    public static final String RECONCILE_DRIFT = "RECONCILE_DRIFT";
    /**
     * 缺预期台账：范围内在采集台账里<b>一条记录都没有</b>，
     * 无法证明「这几天应该采的数据已经采过」——不能把 0 条当成真零。
     */
    public static final String LEDGER_MISSING = "LEDGER_MISSING";
    /**
     * 采集断档：台账在，但窗口里某些天没有完整覆盖（GAP / 仍 PLANNED），
     * 原因里点名具体日期，报告必须继续等而不是发一份「看起来真零」的报告。
     */
    public static final String COLLECT_GAP = "COLLECT_GAP";
    /**
     * 治理修订不符：调用方指定的预期治理版本与当前已完成的治理版本（{@code gov_run}）不一致。
     * 迟到修订会改变判定口径，必须重新判定，不能拿旧版本的就绪结论发布。
     */
    public static final String GOVERNANCE_REVISION_MISMATCH = "GOVERNANCE_REVISION_MISMATCH";

    private OfficialReadinessCodes() {
    }
}
