package com.xiaomi.eagle.ai.v2.harness;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiRequestRecord;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 持久化与读取当前会话通过 G4 验收的 {@code AnalysisSnapshot}，供按需日报分支 B3 在同范围同口径下复用。
 */
@Service
@RequiredArgsConstructor
public class AnalysisSnapshotStore {

    private final AnalysisSnapshotRepository repository;
    private final ObjectMapper objectMapper;

    /**
     * 仅在 AiExecutionKernel 完成 G4 五道校验且 passed=true 后固化可复用分析快照。
     */
    public AnalysisSnapshotEntity saveVerified(AiRequestRecord record,
                                               AiV2Models.PinnedRoute route,
                                               AiExecutionState state,
                                               ResultRegistry registry,
                                               String finalConclusion,
                                               AiV2Models.TrustedFacts facts,
                                               String analyticsDataSnapshotId) {
        return saveInternal(record, route, state, registry, finalConclusion, facts, analyticsDataSnapshotId, true);
    }

    public AnalysisSnapshotEntity save(AiRequestRecord record,
                                       AiV2Models.PinnedRoute route,
                                       AiExecutionState state,
                                       ResultRegistry registry,
                                       String conclusion) {
        return saveInternal(record, route, state, registry, conclusion, null, null, false);
    }

    private AnalysisSnapshotEntity saveInternal(AiRequestRecord record,
                                                AiV2Models.PinnedRoute route,
                                                AiExecutionState state,
                                                ResultRegistry registry,
                                                String conclusion,
                                                AiV2Models.TrustedFacts facts,
                                                String analyticsDataSnapshotId,
                                                boolean g4Verified) {
        if (record == null || route == null || !route.pinnedContext()) {
            return null;
        }
        try {
            Map<String, Object> verifiedMetrics = (facts != null && facts.metrics() != null && !facts.metrics().isEmpty())
                    ? facts.metrics()
                    : (state == null ? Map.of() : state.trustedMetrics());
            List<String> platforms = route.intent() == null || route.intent().platforms() == null
                    ? List.of() : route.intent().platforms();
            List<String> evIds = (facts != null && facts.evidenceIds() != null && !facts.evidenceIds().isEmpty())
                    ? facts.evidenceIds()
                    : (state == null ? List.of() : state.evidenceIds());

            Map<String, Object> bundle = new LinkedHashMap<>();
            bundle.put("g4Verified", g4Verified);
            bundle.put("gatePassed", g4Verified);
            bundle.put("platforms", platforms);
            bundle.put("evidenceVisible", !evIds.isEmpty());
            bundle.put("metrics", verifiedMetrics);
            bundle.put("chartSeries", (facts != null && facts.chartSeries() != null && !facts.chartSeries().isEmpty())
                    ? facts.chartSeries() : (state == null ? List.of() : state.chartSeries()));
            bundle.put("negativeTags", state == null ? List.of() : state.negativeTags());
            bundle.put("rankingRows", state == null ? List.of() : state.rankingRows());
            bundle.put("evidenceRows", state == null ? List.of() : state.evidenceRows());
            bundle.put("evidenceIds", evIds);
            bundle.put("conditionals", (facts != null && facts.conditionals() != null && !facts.conditionals().isEmpty())
                    ? facts.conditionals() : (state == null ? List.of() : state.conditionals()));
            bundle.put("findings", registry == null ? List.of() : registry.findings());

            String resVer = facts != null && facts.resultVersion() != null ? facts.resultVersion()
                    : (state != null && state.resultVersion() != null ? state.resultVersion()
                    : (state != null && state.primaryComputation() != null
                    ? state.primaryComputation().snapshot().resultVersion() : null));
            String sourceDataVer = state != null && state.sourceDataVersion() != null ? state.sourceDataVersion()
                    : (state != null && state.primaryComputation() != null
                    && state.primaryComputation().snapshot() != null
                    ? state.primaryComputation().snapshot().dataVersion() : null);

            bundle.put("sourceDataVersion", sourceDataVer);
            bundle.put("resultVersion", resVer);
            bundle.put("metricContractVersion", route.metricContractVersion());
            bundle.put("planVersion", state != null && state.approvedRoutePlan() != null
                    ? state.approvedRoutePlan().planVersion() : null);

            AnalysisSnapshotEntity entity = new AnalysisSnapshotEntity();
            entity.setId("snap-" + UUID.randomUUID().toString().substring(0, 12));
            entity.setSessionId(record.getSessionId());
            entity.setRequestId(record.getRequestId());
            entity.setOwnerHash(record.getOwnerHash());
            entity.setDatasetKey(route.datasetKey());
            entity.setScopeKey(buildScopeKey(route));
            entity.setSkusJson(objectMapper.writeValueAsString(normalizeList(route.skus())));
            entity.setStartDate(route.startDate() == null ? null : route.startDate().toString());
            entity.setEndDate(route.endDate() == null ? null : route.endDate().toString());
            entity.setMetricContractVersion(route.metricContractVersion());
            entity.setResultVersion(resVer);
            entity.setDataVersion(sourceDataVer);
            if (analyticsDataSnapshotId != null && !analyticsDataSnapshotId.isBlank()) {
                entity.setDataSnapshotId(analyticsDataSnapshotId);
            }
            entity.setFindingsJson(objectMapper.writeValueAsString(bundle));
            entity.setConclusion(conclusion == null ? "" : conclusion);
            entity.setCreatedAt(Instant.now());
            return repository.save(entity);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 严格同范围同口径复用判定（Task 2）：
     * 必须具备 G4 验收标识、数据集一致、归一化 SKU 列表一致、起止日期一致、平台筛选一致、口径版本一致。
     */
    public boolean isReusable(AnalysisSnapshotEntity snap, AiV2Models.PinnedRoute route, String expectedDataVersion) {
        if (snap == null || route == null || !route.pinnedContext()) {
            return false;
        }
        Map<String, Object> findings = readFindings(snap);
        if (!Boolean.TRUE.equals(findings.get("g4Verified"))) {
            return false;
        }
        if (!Objects.equals(snap.getDatasetKey(), route.datasetKey())) {
            return false;
        }
        List<String> snapSkus = normalizeList(readSkus(snap));
        List<String> routeSkus = normalizeList(route.skus());
        if (!Objects.equals(snapSkus, routeSkus)) {
            return false;
        }
        String start = route.startDate() == null ? null : route.startDate().toString();
        String end = route.endDate() == null ? null : route.endDate().toString();
        if (!Objects.equals(snap.getStartDate(), start) || !Objects.equals(snap.getEndDate(), end)) {
            return false;
        }
        List<String> snapPlatforms = normalizeList(castStrings(findings.get("platforms")));
        List<String> routePlatforms = normalizeList(route.intent() == null ? List.of() : route.intent().platforms());
        if (!Objects.equals(snapPlatforms, routePlatforms)) {
            return false;
        }
        if (!Objects.equals(snap.getMetricContractVersion(), route.metricContractVersion())) {
            return false;
        }
        if (expectedDataVersion == null || expectedDataVersion.isBlank()) {
            return false;
        }
        if (snap.getDataVersion() == null || snap.getDataVersion().isBlank()) {
            return false;
        }
        if (!Objects.equals(expectedDataVersion.trim(), snap.getDataVersion().trim())) {
            return false;
        }
        return true;
    }

    public Optional<AnalysisSnapshotEntity> latestForSession(String ownerHash, String sessionId) {
        if (ownerHash != null && !ownerHash.isBlank()) {
            return repository.findFirstByOwnerHashAndSessionIdOrderByCreatedAtDesc(ownerHash, sessionId);
        }
        return repository.findFirstBySessionIdOrderByCreatedAtDesc(sessionId);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> readFindings(AnalysisSnapshotEntity entity) {
        if (entity == null || entity.getFindingsJson() == null) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(entity.getFindingsJson(), Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private List<String> readSkus(AnalysisSnapshotEntity entity) {
        if (entity == null || entity.getSkusJson() == null || entity.getSkusJson().isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(entity.getSkusJson(), new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<String> normalizeList(List<String> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        return items.stream()
                .filter(item -> item != null && !item.isBlank())
                .map(String::trim)
                .distinct()
                .sorted()
                .toList();
    }

    private static List<String> castStrings(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            if (o != null && !String.valueOf(o).isBlank()) {
                out.add(String.valueOf(o).trim());
            }
        }
        return out;
    }

    public static String buildScopeKey(AiV2Models.PinnedRoute route) {
        if (route == null || route.datasetKey() == null) {
            return "";
        }
        List<String> normSkus = normalizeList(route.skus());
        if (normSkus.size() == 1) {
            return route.datasetKey() + "|sku:" + normSkus.get(0);
        }
        if (normSkus.size() > 1) {
            return route.datasetKey() + "|skus:" + String.join(",", normSkus);
        }
        return route.datasetKey();
    }
}
