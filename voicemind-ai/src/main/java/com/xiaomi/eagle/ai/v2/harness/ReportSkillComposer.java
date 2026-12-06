package com.xiaomi.eagle.ai.v2.harness;

import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.contract.api.ReportContractDtos;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Report Skill（对应图 1 B5 / 图 3 模块五）：将已通过 G4 验收的 AnalysisSnapshot / ResultRegistry
 * 组织为标准日报/专项报告结构（概览、指标、趋势、核心问题、证据、建议）。
 */
public final class ReportSkillComposer {

    private ReportSkillComposer() {
    }

    public static ReportContractDtos.OnDemandReportRequest compose(
            String idempotencyKey,
            String sessionId,
            String requestId,
            String ownerUser,
            AiV2Models.PinnedRoute route,
            AiExecutionState state,
            Map<String, Object> previousSnapshotFindings,
            String dataSnapshotId,
            String dataSnapshotDigest) {
        return compose(idempotencyKey, sessionId, requestId, ownerUser, route, state,
                previousSnapshotFindings, null, dataSnapshotId, dataSnapshotDigest,
                state == null ? null : state.sourceDataVersion(),
                state == null ? null : state.resultVersion(),
                route == null ? null : route.metricContractVersion());
    }

    public static ReportContractDtos.OnDemandReportRequest compose(
            String idempotencyKey,
            String sessionId,
            String requestId,
            String ownerUser,
            AiV2Models.PinnedRoute route,
            AiExecutionState state,
            Map<String, Object> previousSnapshotFindings,
            String analysisSnapshotId,
            String dataSnapshotId,
            String dataSnapshotDigest,
            String dataVersion,
            String resultVersion,
            String metricContractVersion) {
        Map<String, Object> metrics = new LinkedHashMap<>();
        if (previousSnapshotFindings != null && previousSnapshotFindings.get("metrics") instanceof Map<?, ?> m) {
            m.forEach((k, v) -> metrics.put(String.valueOf(k), v));
        }
        metrics.putAll(state.trustedMetrics());

        List<Map<String, Object>> trend = mergeList(
                previousSnapshotFindings == null ? null : previousSnapshotFindings.get("chartSeries"),
                state.chartSeries());
        List<Map<String, Object>> tags = mergeList(
                previousSnapshotFindings == null ? null : previousSnapshotFindings.get("negativeTags"),
                state.negativeTags());
        List<Map<String, Object>> evidence = mergeList(
                previousSnapshotFindings == null ? null : previousSnapshotFindings.get("evidenceRows"),
                state.evidenceRows());

        List<String> coreIssues = new ArrayList<>();
        for (Map<String, Object> tag : tags) {
            Object name = tag.get("tagName");
            Object neg = tag.get("negativeCount");
            if (name != null) {
                coreIssues.add(name + "（负面 " + (neg == null ? 0 : neg) + " 条）");
            }
        }
        if (coreIssues.isEmpty()) {
            coreIssues.add("本期未检测到显著负面问题标签聚集");
        }

        List<String> suggestions = new ArrayList<>();
        if (!tags.isEmpty()) {
            suggestions.add("针对主要负面标签「" + tags.get(0).get("tagName") + "」复核高频差评原文并联动对应业务排查");
        }
        suggestions.add("持续跟踪后续业务日差评率与 PSI 变化，若异常恶化可发起深度专题排查");

        String skuDisplay = route.skus().isEmpty() ? "全盘" : String.join(",", route.skus());
        LocalDate bizDate = route.endDate() != null ? route.endDate() : LocalDate.now();
        String headline = "客户之声专项分析报告（" + skuDisplay + " · " + route.startDate() + " ~ " + bizDate + "）";
        Object t = metrics.getOrDefault("T", 0);
        Object n = metrics.getOrDefault("N", 0);
        Object ratio = metrics.get("RATIO_N_T");
        String factsSentence = "分析范围 " + route.startDate() + " 至 " + bizDate + "，共统计评论 " + t + " 条，负面 " + n + " 条"
                + (ratio == null ? "" : "（差评率 " + ratio + "%）") + "。";
        String conclusion = factsSentence + (coreIssues.isEmpty() ? "" : " 核心问题聚焦于：" + String.join("、", coreIssues) + "。");

        String scopeKey = AnalysisSnapshotStore.buildScopeKey(route);
        String singleSku = route.skus().size() == 1 ? route.skus().get(0)
                : (route.skus().isEmpty() ? null : String.join(",", route.skus()));
        List<String> platforms = route.intent() == null ? List.of() : route.intent().platforms();

        return new ReportContractDtos.OnDemandReportRequest(
                idempotencyKey,
                sessionId,
                requestId,
                ownerUser,
                "DAILY",
                bizDate,
                scopeKey,
                route.datasetKey(),
                singleSku,
                route.skus(),
                dataSnapshotId,
                dataSnapshotDigest,
                headline,
                factsSentence,
                conclusion,
                metrics,
                trend,
                coreIssues,
                evidence,
                suggestions,
                List.of("G4_HARD_NUMBERS_VERIFIED", "G4_EVIDENCE_GROUNDED"),
                analysisSnapshotId,
                dataVersion,
                resultVersion,
                metricContractVersion != null ? metricContractVersion : route.metricContractVersion(),
                route.startDate(),
                bizDate,
                platforms,
                Boolean.TRUE
        );
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> mergeList(Object oldVal, List<Map<String, Object>> current) {
        if (current != null && !current.isEmpty()) {
            return current;
        }
        if (oldVal instanceof List<?> list) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    out.add(copy);
                }
            }
            return out;
        }
        return List.of();
    }
}
