package com.xiaomi.eagle.official.reconcile;

import java.util.List;

/**
 * 对账发现（六类，互斥；正常文档不产出 finding）。
 *
 * <p>为什么分类必须显式：不同类别的处置完全不同——落后/缺失可以重登，
 * 同版异内容与 ES 超前<b>只能人工确认</b>（自动重投会覆盖别人或反复 409），
 * 孤立与跨月重复更不能自动删（规格 §8：绝不自动改 ES）。
 */
public record OfficialReconcileFinding(
        Category category,
        String officialKey,
        Long docId,
        String mongoTaskId,
        Long mongoVersion,
        Long esVersion,
        List<String> indices,
        String detail) {

    public enum Category {
        /** Mongo 有、ES 没有（载体未落库也算这一类）。 */
        MISSING_DOC("缺失"),
        /** ES 版本低于 Mongo（漏投/旧投影）。 */
        VERSION_LAG("落后"),
        /** 同版本但内容摘要不同：两个写入者或人工改过。 */
        SAME_VERSION_DIFF_CONTENT("同版异内容"),
        /** ES 版本高于 Mongo：ES 被别的链路写过（旧通道/人工）。 */
        ES_AHEAD("ES 超前"),
        /** ES 有、Mongo 没有。 */
        ORPHAN("孤立"),
        /** 同一 _id 出现在多个月度索引（补投跨月时最容易出现）。 */
        CROSS_MONTH_DUPLICATE("跨月重复");

        private final String label;

        Category(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** 可重登（只改 Mongo 状态，不写 ES）。 */
    public boolean requeueable() {
        return category == Category.MISSING_DOC || category == Category.VERSION_LAG
                || category == Category.SAME_VERSION_DIFF_CONTENT || category == Category.ES_AHEAD;
    }
}
