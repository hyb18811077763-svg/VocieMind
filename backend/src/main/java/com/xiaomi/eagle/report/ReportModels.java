package com.xiaomi.eagle.report;

import com.xiaomi.eagle.common.Utf8Text;
import lombok.Builder;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 日报 V2 的入参、状态常量与对外视图。 */
public final class ReportModels {

    public static final String DAILY = "DAILY";
    public static final String WEEKLY = "WEEKLY";

    public static final String PENDING = "PENDING";
    public static final String WAITING_DATA = "WAITING_DATA";
    public static final String RUNNING = "RUNNING";
    public static final String PUBLISHED = "PUBLISHED";
    public static final String FAILED = "FAILED";

    public static final String MODE_FULL = "FULL";
    public static final String MODE_BASIC = "BASIC";

    public static final String STAGE_SUBMITTED = "SUBMITTED";
    public static final String STAGE_CHECKING = "CHECKING_DATA";
    public static final String STAGE_SNAPSHOT = "SNAPSHOT";
    public static final String STAGE_ANALYZING = "ANALYZING";
    public static final String STAGE_VALIDATING = "VALIDATING";
    public static final String STAGE_PUBLISHING = "PUBLISHING";
    public static final String STAGE_DONE = "DONE";

    private ReportModels() {
    }

    /**
     * 周期幂等键：日报按自然日、周报按 ISO 周（周一起算，跨年也正确）。
     *
     * <p>用它而不是 bizDate 做唯一键，是因为周报的业务日期可能是周内任意一天，
     * 但同一周只能有一个「周报任务」，否则重复提交会生成两份内容不同的周报。
     */
    public static String periodKey(String reportType, LocalDate bizDate) {
        if (bizDate == null) {
            return null;
        }
        if (WEEKLY.equals(reportType)) {
            java.time.temporal.WeekFields iso = java.time.temporal.WeekFields.ISO;
            int week = bizDate.get(iso.weekOfWeekBasedYear());
            int year = bizDate.get(iso.weekBasedYear());
            return String.format(Locale.ROOT, "%d-W%02d", year, week);
        }
        return bizDate.toString();
    }

    /**
     * 报告范围：数据集 + 归一化统计范围。
     *
     * <p>{@code scopeKey} 是唯一键的一部分——两个数据集同一天不会互相覆盖，
     * 同一数据集下「全盘」与「单商品」也各自独立。
     */
    public record ReportScope(String reportType, LocalDate bizDate, String datasetKey, String sku,
                              String scopeKey) {

        public static ReportScope of(String reportType, LocalDate bizDate, String datasetCore,
                                     boolean simulated, String sku) {
            String datasetKey = datasetKeyOf(datasetCore, simulated);
            String cleanSku = sku == null || sku.isBlank() ? null : sku.trim();
            String scopeKey = cleanSku == null ? datasetKey : datasetKey + "|sku:" + cleanSku;
            return new ReportScope(reportType, bizDate, datasetKey, cleanSku, scopeKey);
        }

        /**
         * 用外部指定的数据集键建范围：{@code datasetKey} 原样保留（含 official/demo 后缀）。
         *
         * <p>不能再走 {@link #of}：那会用「当前数据集行业」重新拼键，
         * 真机就是把 {@code ds:美妆:official} 拼回 {@code ds:-:user}，就绪检查于是去查了错的库。
         */
        public static ReportScope ofDataset(String reportType, LocalDate bizDate, String datasetKey,
                                            String sku) {
            String key = datasetKey == null ? null : datasetKey.trim();
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("datasetKey 不能为空");
            }
            String cleanSku = sku == null || sku.isBlank() ? null : sku.trim();
            String scopeKey = cleanSku == null ? key : key + "|sku:" + cleanSku;
            return new ReportScope(reportType, bizDate, key, cleanSku, scopeKey);
        }

        /** 数据集键的唯一算法：索引进 ES 时也用它，避免两侧拼出不同字符串。 */
        public static String datasetKeyOf(String datasetCore, boolean simulated) {
            return "ds:" + normalize(datasetCore) + (simulated ? ":demo" : ":user");
        }

        private static String normalize(String value) {
            // 先修乱码再规范化：否则「ç¾Žå¦†」会被正则压成 "---"，scopeKey 变成 ds:---:user
            String repaired = Utf8Text.repair(value);
            if (repaired == null || repaired.isBlank()) {
                return "default";
            }
            return repaired.trim().toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]+", "-");
        }
    }

    /**
     * 数据就绪检查结果。
     *
     * <p>{@code credential} 是「就绪凭据」：日志、任务进度和快照都存它，
     * 事后能回答「这篇日报是按哪一天、哪个数据集、哪个数据版本、水位到哪儿出的」。
     */
    public record Readiness(boolean ready, String blocking, String dataVersion, String note,
                            boolean zeroComments, LocalDate dataStart, LocalDate dataEnd,
                            Credential credential, Scope scope) {

        /** 历史构造（无范围）：老调用方/老测试继续可用，范围字段为 null。 */
        public Readiness {
        }

        public static Readiness waiting(String blocking, String note) {
            return new Readiness(false, blocking, null, note, false, null, null, null, null);
        }

        /** 未就绪但已确定范围：任务停在 WAITING_DATA 时也要记录「在等哪个范围」。 */
        public static Readiness waiting(String blocking, String note, Scope scope) {
            return new Readiness(false, blocking, null, note, false,
                    scope == null ? null : scope.from(), scope == null ? null : scope.to(), null, scope);
        }

        public static Readiness ready(String dataVersion, String note, boolean zeroComments,
                                      LocalDate start, LocalDate end) {
            return new Readiness(true, null, dataVersion, note, zeroComments, start, end, null, null);
        }

        public static Readiness waiting(Credential credential) {
            return new Readiness(false, credential.blocking(), credential.dataVersion(), credential.note(),
                    false, credential.dataStart(), credential.dataEnd(), credential, null);
        }

        public static Readiness ready(Credential credential) {
            return new Readiness(true, null, credential.dataVersion(), credential.note(),
                    credential.dataCount() == 0L, credential.dataStart(), credential.dataEnd(), credential, null);
        }

        public static Readiness ready(Credential credential, Scope scope) {
            return new Readiness(true, null, credential.dataVersion(), credential.note(),
                    credential.dataCount() == 0L, credential.dataStart(), credential.dataEnd(), credential, scope);
        }

        public static Readiness waiting(Credential credential, Scope scope) {
            return new Readiness(false, credential.blocking(), credential.dataVersion(), credential.note(),
                    false, credential.dataStart(), credential.dataEnd(), credential, scope);
        }

        /** 范围身份（判定的那一份范围 + revision）：空表示老路径没带范围，快照侧回退到任务范围。 */
        public Scope scopeOrNull() {
            return scope;
        }

        /**
         * 快照/正文/PDF 共用的范围块：数据集 + SKU + 平台 + 窗口 + 时区 + revision。
         *
         * <p>为什么单独成对象而不是在各处拼字段：只要有一个地方自己拼，就会出现
         * 「标题写全盘、详情写 SKU 7002」这种同一份报告自相矛盾的情况。
         *
         * @param revision 判定时的数据版本（发布前复验必须比它，且范围身份也要一致）
         */
        public record Scope(String datasetKey, String sku, String platform, LocalDate from, LocalDate to,
                            String timezone, String revision) {

            public Scope {
                sku = sku == null || sku.isBlank() ? null : sku.trim();
                platform = platform == null || platform.isBlank() ? null : platform.trim();
                timezone = timezone == null || timezone.isBlank() ? "Asia/Shanghai" : timezone.trim();
            }

            public boolean wholeDataset() {
                return sku == null;
            }

            /** 标题用的名字：单品写「SKU 7002」，全盘才写「全盘」。 */
            public String label() {
                return sku == null ? "全盘" : "SKU " + sku;
            }

            /** 范围身份串：跨范围复用 revision 必须对不上。 */
            public String key() {
                return "ds=" + datasetKey + "|sku=" + (sku == null ? "*" : sku)
                        + "|platform=" + (platform == null ? "*" : platform)
                        + "|window=" + from + ".." + to
                        + "|tz=" + timezone;
            }

            public String describe() {
                return "数据集 " + datasetKey + "，范围 " + label() + "，平台 "
                        + (platform == null ? "不限" : platform) + "，窗口 " + from + "~" + to;
            }
        }

        /**
         * 就绪凭据：判定结论 + 判定依据。
         *
         * @param datasetKey         数据集标识（如 ds:美妆:demo）
         * @param bizDate            业务日期（Asia/Shanghai）
         * @param windowStart        主窗口起点（含），当日 00:00
         * @param windowEndExclusive 主窗口终点（不含），次日 00:00
         * @param dataVersion        数据版本串（数据集版本 + 条数 + 水位 + 覆盖批次）
         * @param watermark          已处理到的最后一条评论时间
         * @param processingFinished 上游处理是否结束（批次完成 / NLP 复核完成）
         * @param dataCount          主窗口内的评论数（已就绪时有效）
         * @param blocking           未就绪时的阻塞环节：SPARK_WATERMARK / NLP_REVIEW / ES_WATERMARK / IMPORT_BATCH
         * @param note               给前端看的一句话
         * @param coveredWindows     主窗口/对比窗口/趋势窗口的覆盖情况
         */
        public record Credential(String datasetKey, LocalDate bizDate, LocalDate windowStart,
                                 LocalDate windowEndExclusive, String dataVersion, LocalDateTime watermark,
                                 boolean processingFinished, long dataCount, String blocking, String note,
                                 LocalDate dataStart, LocalDate dataEnd,
                                 Map<String, String> coveredWindows) {

            public static Credential blocked(String datasetKey, LocalDate bizDate, String blocking,
                                             String note, LocalDateTime watermark,
                                             Map<String, String> coveredWindows) {
                return new Credential(datasetKey, bizDate, bizDate, bizDate.plusDays(1), null, watermark,
                        false, 0L, blocking, note, null, null, coveredWindows);
            }
        }
    }

    /** 模型输出的结构化解读。 */
    public record ReportAnalysis(String summary, String trend, List<Risk> risks,
                                 List<Long> evidenceIds, List<String> suggestions) {
    }

    public record Risk(String title, String detail, String severity) {
    }

    /** 四类校验结果：结构 / 数字 / 证据 / 结论。 */
    public record ValidationResult(boolean ok, List<String> errors, Map<String, Object> checks) {

        public static ValidationResult failed(List<String> errors, Map<String, Object> checks) {
            return new ValidationResult(false, errors, checks);
        }
    }

    /** 任务进度视图。 */
    @Getter
    @Setter
    @Builder
    public static class ProgressView {
        private Long jobId;
        private String reportType;
        private LocalDate bizDate;
        private String scopeKey;
        private String status;
        private String stage;
        private int attempts;
        private String errorCode;
        private String errorMessage;
        private String runId;
        private String snapshotId;
        private String dataVersion;
        private String blocking;
        private String note;
        /** 实际数据水位（最后一条已处理评论的时间），等待时前端直接用这个解释「等到哪天了」。 */
        private LocalDateTime watermark;
        /** 降级原因：BASIC 版本把被拒的校验错误摊开给前端。 */
        private String degradedReason;
        private String mode;
        private Integer modelAttempts;
        private Long versionId;
        private Integer versionNo;
        private String validationStatus;
        private Map<String, Object> validation;
        private LocalDateTime nextAttemptAt;
        private LocalDateTime updatedAt;
        private LocalDateTime publishedAt;
        private String configVersion;
        private String promptVersion;
        private String modelVersion;
        private boolean terminal;
    }

    /** 版本列表项。 */
    @Getter
    @Setter
    @Builder
    public static class VersionView {
        /** 报告记录 ID：历史以 recordId 为键，切换版本时不再靠日期猜是哪一份。 */
        private Long recordId;
        /** 报告类型（DAILY / WEEKLY），同一日期可能同时有日报和周报。 */
        private String reportType;
        /** 该记录的业务范围：全盘或某个商品。 */
        private String scopeSku;
        private LocalDate bizDate;
        private Long versionId;
        private int versionNo;
        private String mode;
        private String validationStatus;
        private String snapshotId;
        private String runId;
        private String configVersion;
        private String promptVersion;
        private String modelVersion;
        private LocalDateTime publishedAt;
        private String headline;
        private Map<String, Object> metrics;
        private Integer riskCount;
    }

    /** 版本详情：完整报告 JSON + 元数据。 */
    @Getter
    @Setter
    @Builder
    public static class VersionDetail {
        private Long versionId;
        private Long recordId;
        /** 报告类型与商品范围：切换版本时要能看出这份是哪一类报告，而不是靠日期猜。 */
        private String reportType;
        private String scopeSku;
        private int versionNo;
        private String mode;
        private String validationStatus;
        private Map<String, Object> validation;
        private String snapshotId;
        private String runId;
        /** 冻结配置与尝试次数：历史版本要能回答「这份解读是哪版提示词、哪个模型写的」。 */
        private String configVersion;
        private String promptVersion;
        private String modelVersion;
        private Integer modelAttempts;
        private String dataSnapshotId;
        /** 实际范围：数据集 / 商品 / 起止日 / 索引版本 / 同步依据 / 覆盖明细（历史版本可复查）。 */
        private Map<String, Object> scopeDetail;
        private Map<String, Object> report;
        private LocalDateTime publishedAt;
    }
}
