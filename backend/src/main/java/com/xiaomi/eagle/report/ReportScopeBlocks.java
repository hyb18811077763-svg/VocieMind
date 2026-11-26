package com.xiaomi.eagle.report;

import com.xiaomi.eagle.official.OfficialTimes;
import com.xiaomi.eagle.query.QueryContext;
import com.xiaomi.eagle.query.QueryScope;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 报告范围块的唯一出口：{@code scope} / {@code range} / {@code scopeDetail} 三个 map 都从这里生成。
 *
 * <p>为什么必须只有一个出口：真机上同一份日报的标题写着「全盘」、详情 {@code scopeSku=7002}、
 * {@code range={}}——因为标题、详情、正文各拼各的字段，谁也不知道对方写了什么。
 * 现在快照写一份、正文读同一份、PDF 也读同一份：{@code ReportSnapshotService} 落库的 payload
 * 就是这三者的共同来源，任何一处想改口径都必须改这里。
 *
 * <p>范围优先级：<b>实际查询上下文 {@link QueryContext}</b>（L6 取数时真正过滤的条件）&gt;
 * 就绪凭据里的窗口 &gt; 任务范围（{@code report_job.scope_key}）。这样「算数字用的范围」和
 * 「写在报告上的范围」永远是同一个。
 */
public final class ReportScopeBlocks {

    private ReportScopeBlocks() {
    }

    /**
     * 从实际查询上下文生成范围块（L6 取数路径，最权威）。
     *
     * <p>{@code QueryScope} 里的 skus 是「本报告真正过滤的 SKU 列表」，单元素时就是单品范围；
     * 平台列表同理。窗口用左闭右开区间的两个端点还原成「含首尾的自然日」。
     */
    public static ReportModels.Readiness.Scope ofQuery(QueryContext context, String fallbackDatasetKey,
                                                       LocalDate bizDate, String revision) {
        QueryScope query = context == null ? null : context.scope();
        if (query == null) {
            return of(fallbackDatasetKey, null, null, bizDate, bizDate, revision);
        }
        String sku = query.skus().size() == 1 ? query.skus().get(0) : null;
        String platform = query.platforms().isEmpty() ? null : query.platforms().get(0);
        LocalDate from = query.range().fromInclusive().toLocalDate();
        LocalDate to = query.range().toExclusive().minusSeconds(1).toLocalDate();
        return of(query.datasetKey(), sku, platform, from, to, revision);
    }

    public static ReportModels.Readiness.Scope of(String datasetKey, String sku, String platform,
                                                  LocalDate from, LocalDate to, String revision) {
        LocalDate start = from == null ? to : from;
        LocalDate end = to == null ? from : to;
        return new ReportModels.Readiness.Scope(datasetKey, sku, platform, start, end,
                OfficialTimes.ZONE.getId(), revision);
    }

    /**
     * 从任务 + 就绪结论还原范围：就绪带了范围就用它的（那是判定用的那一份），
     * 否则用任务范围（数据集 + SKU + 业务窗口）。
     */
    public static ReportModels.Readiness.Scope of(ReportJob job, ReportModels.Readiness readiness) {
        String datasetKey = job == null ? null : ReportScopes.datasetKeyOf(job.getScopeKey());
        String sku = job == null ? null : skuOf(job.getScopeKey());
        String platform = null;
        LocalDate from = null;
        LocalDate to = null;
        String revision = readiness == null ? null : readiness.dataVersion();
        if (readiness != null && readiness.scope() != null) {
            ReportModels.Readiness.Scope declared = readiness.scope();
            datasetKey = declared.datasetKey() == null ? datasetKey : declared.datasetKey();
            sku = declared.sku() == null ? sku : declared.sku();
            platform = declared.platform();
            from = declared.from();
            to = declared.to();
        }
        if (from == null || to == null) {
            LocalDate bizDate = job == null ? LocalDate.now(OfficialTimes.ZONE) : job.getBizDate();
            LocalDate[] window = ReportScopes.window(job == null ? null : job.getReportType(), bizDate);
            from = window[0];
            to = window[1];
        }
        return of(datasetKey, sku, platform, from, to, revision);
    }

    /** 任务范围键里的 sku 段（{@code ds:x:official|sku:7002} → {@code 7002}）。 */
    public static String skuOf(String scopeKey) {
        if (scopeKey == null) {
            return null;
        }
        int idx = scopeKey.indexOf("|sku:");
        if (idx < 0) {
            return null;
        }
        String sku = scopeKey.substring(idx + 5).trim();
        return sku.isEmpty() ? null : sku;
    }

    /** 快照/正文共用的 {@code scope} 块：不可变、键名固定。 */
    public static Map<String, Object> scopeMap(ReportModels.Readiness.Scope scope) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("datasetKey", scope.datasetKey());
        out.put("sku", scope.sku());
        out.put("platform", scope.platform());
        out.put("from", scope.from() == null ? null : scope.from().toString());
        out.put("to", scope.to() == null ? null : scope.to().toString());
        out.put("timezone", scope.timezone());
        out.put("wholeDataset", scope.wholeDataset());
        out.put("label", scope.label());
        out.put("key", scope.key());
        out.put("revision", scope.revision());
        return out;
    }

    /**
     * {@code range} 块：既保留旧字段（start/end/previousStart/previousEnd），
     * 又显式给出 from/to/days，**永远不是空对象**。
     */
    public static Map<String, Object> rangeMap(ReportModels.Readiness.Scope scope) {
        LocalDate start = scope.from();
        LocalDate end = scope.to();
        long days = start == null || end == null ? 0L
                : java.time.temporal.ChronoUnit.DAYS.between(start, end) + 1L;
        LocalDate previousStart = start == null ? null : start.minusDays(Math.max(days, 1L));
        LocalDate previousEnd = end == null ? null : end.minusDays(Math.max(days, 1L));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("start", start == null ? null : start.toString());
        out.put("end", end == null ? null : end.toString());
        out.put("from", start == null ? null : start.toString());
        out.put("to", end == null ? null : end.toString());
        out.put("days", days);
        out.put("previousStart", previousStart == null ? null : previousStart.toString());
        out.put("previousEnd", previousEnd == null ? null : previousEnd.toString());
        out.put("timezone", scope.timezone());
        out.put("label", scope.label());
        return out;
    }

    /**
     * {@code scopeDetail}：历史版本/详情页据此回答「这份报告到底覆盖谁」。
     *
     * <p>以前只在拿到官方凭据时才写这一段，其它路径整段消失，详情页就只能显示一个
     * 与正文对不上的 {@code scopeSku}。现在无论哪条路径都写，缺的信息留 null 而不是丢整段。
     *
     * @param extraSkus      范围内解析到的 SKU 列表（单品就是它自己；全盘由调用方给）
     * @param credentialNote 凭据补充说明（水位/批次等），可为 null
     */
    public static Map<String, Object> detailMap(ReportModels.Readiness.Scope scope, ReportJob job,
                                                List<String> extraSkus, Map<String, String> coveredWindows,
                                                String dataVersion, String credentialNote) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("datasetKey", scope.datasetKey());
        out.put("sku", scope.sku() == null ? "" : scope.sku());
        List<String> skus = new ArrayList<>();
        if (scope.sku() != null) {
            skus.add(scope.sku());
        }
        if (extraSkus != null) {
            for (String extra : extraSkus) {
                if (extra != null && !extra.isBlank() && !skus.contains(extra)) {
                    skus.add(extra);
                }
            }
        }
        out.put("skus", List.copyOf(skus));
        out.put("productName", scope.sku() == null ? (scope.wholeDataset() ? "全盘" : null) : scope.sku());
        out.put("platform", scope.platform());
        out.put("reportType", job == null ? null : job.getReportType());
        // 没有任务对象时用范围自带的窗口兜底：scopeDetail 不能因为「只拿到部分信息」就整段空着
        String bizDate = job != null && job.getBizDate() != null ? job.getBizDate().toString()
                : scope.to() == null ? null : scope.to().toString();
        out.put("bizDate", bizDate);
        out.put("scopeKey", job == null ? scope.key() : job.getScopeKey());
        out.put("windowStart", scope.from() == null ? null : scope.from().toString());
        out.put("windowEndExclusive", scope.to() == null ? null : scope.to().plusDays(1).toString());
        out.put("timezone", scope.timezone());
        out.put("wholeDataset", scope.wholeDataset());
        out.put("label", scope.label());
        out.put("coveredWindows", coveredWindows == null ? Map.of() : Map.copyOf(coveredWindows));
        out.put("dataVersion", dataVersion);
        out.put("revision", scope.revision());
        out.put("indexVersion", extract(dataVersion, "es:", "@"));
        out.put("esWatermark", extract(dataVersion, "@", "|"));
        out.put("coverage", extract(dataVersion, "cov:", null));
        out.put("credential", credentialNote);
        return out;
    }

    /** 从 dataVersion 里取一段标记值，取不到返回 null。 */
    static String extract(String version, String prefix, String stop) {
        if (version == null) {
            return null;
        }
        int i = version.indexOf(prefix);
        if (i < 0) {
            return null;
        }
        int from = i + prefix.length();
        int to = stop == null ? version.length() : version.indexOf(stop, from);
        return to < 0 ? version.substring(from) : version.substring(from, to);
    }
}
