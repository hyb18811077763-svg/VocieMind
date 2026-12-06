package com.xiaomi.eagle.ai.v2.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.v2.AiExecutionState;
import com.xiaomi.eagle.ai.v2.AiRequestRecord;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 持久化与读取当前会话通过 G4 验收的 {@code AnalysisSnapshot}。
 */
@Service
@RequiredArgsConstructor
public class AnalysisSnapshotStore {

    private final AnalysisSnapshotRepository repository;
    private final ObjectMapper objectMapper;

    public AnalysisSnapshotEntity save(AiRequestRecord record,
                                       AiV2Models.PinnedRoute route,
                                       AiExecutionState state,
                                       ResultRegistry registry,
                                       String conclusion) {
        if (record == null || route == null || !route.pinnedContext()) {
            return null;
        }
        try {
            Map<String, Object> bundle = new LinkedHashMap<>();
            bundle.put("metrics", state.trustedMetrics());
            bundle.put("chartSeries", state.chartSeries());
            bundle.put("negativeTags", state.negativeTags());
            bundle.put("rankingRows", state.rankingRows());
            bundle.put("evidenceRows", state.evidenceRows());
            bundle.put("evidenceIds", state.evidenceIds());
            bundle.put("conditionals", state.conditionals());
            bundle.put("findings", registry == null ? List.of() : registry.findings());

            AnalysisSnapshotEntity entity = new AnalysisSnapshotEntity();
            entity.setId("snap-" + UUID.randomUUID().toString().substring(0, 12));
            entity.setSessionId(record.getSessionId());
            entity.setRequestId(record.getRequestId());
            entity.setOwnerHash(record.getOwnerHash());
            entity.setDatasetKey(route.datasetKey());
            entity.setScopeKey(buildScopeKey(route));
            entity.setSkusJson(objectMapper.writeValueAsString(route.skus()));
            entity.setStartDate(route.startDate() == null ? null : route.startDate().toString());
            entity.setEndDate(route.endDate() == null ? null : route.endDate().toString());
            entity.setMetricContractVersion(route.metricContractVersion());
            entity.setResultVersion(state.primaryComputation() == null ? null
                    : state.primaryComputation().snapshot().resultVersion());
            entity.setDataVersion(entity.getResultVersion());
            entity.setFindingsJson(objectMapper.writeValueAsString(bundle));
            entity.setConclusion(conclusion == null ? "" : conclusion);
            entity.setCreatedAt(Instant.now());
            return repository.save(entity);
        } catch (Exception e) {
            return null;
        }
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

    public static String buildScopeKey(AiV2Models.PinnedRoute route) {
        if (route == null || route.datasetKey() == null) {
            return "";
        }
        if (route.skus() != null && route.skus().size() == 1) {
            return route.datasetKey() + "|sku:" + route.skus().get(0);
        }
        return route.datasetKey();
    }
}
