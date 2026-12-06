package com.xiaomi.eagle.report;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 报告范围块的唯一出口：{@code scope} / {@code range} / {@code scopeDetail}。
 */
public final class ReportScopeBlocks {

    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private ReportScopeBlocks() {
    }

    public static ReportModels.Readiness.Scope of(String datasetKey, String sku, String platform,
                                                  LocalDate from, LocalDate to, String revision) {
        LocalDate start = from == null ? to : from;
        LocalDate end = to == null ? from : to;
        return new ReportModels.Readiness.Scope(datasetKey, sku, platform, start, end,
                ZONE.getId(), revision);
    }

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
            LocalDate bizDate = job == null ? LocalDate.now(ZONE) : job.getBizDate();
            LocalDate[] window = ReportScopes.window(job == null ? null : job.getReportType(), bizDate);
            from = window[0];
            to = window[1];
        }
        return of(datasetKey, sku, platform, from, to, revision);
    }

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
