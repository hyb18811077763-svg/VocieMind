package com.xiaomi.eagle.analytics;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotCreateRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.DataSnapshotView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.EvidenceItemView;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.SnapshotLeaseRequest;
import com.xiaomi.eagle.contract.api.AnalyticsContractDtos.SnapshotLeaseResponse;
import com.xiaomi.eagle.contract.auth.ScopeAuthException;
import com.xiaomi.eagle.contract.auth.ScopeRefRecord;
import com.xiaomi.eagle.metrics.MetricContract;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 不可变分析结果快照与租约服务：
 * - 创建快照时固化 scopeHash、skusJson、metrics/trend/tags/evidence 与内容摘要；
 * - 读取快照时用当前请求者的 ScopeRefRecord 做二次授权校验，更窄范围调用方一律 403；
 * - 租约按 (snapshotId, reportVersionId) 幂等创建与释放，确保活跃版本引用期间快照不被 GC。
 */
@Service
public class DataSnapshotService {

    private final DataSnapshotRepository snapshotRepository;
    private final SnapshotLeaseRepository leaseRepository;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    public DataSnapshotService(DataSnapshotRepository snapshotRepository,
                               SnapshotLeaseRepository leaseRepository) {
        this.snapshotRepository = snapshotRepository;
        this.leaseRepository = leaseRepository;
    }

    @Transactional
    public DataSnapshotView createSnapshot(DataSnapshotCreateRequest req) {
        try {
            // ① 归一化商品与平台集合：空 skus 代表数据集全盘范围，空 platforms 代表全平台不过滤；多值去重排序保证稳定哈希。
            LocalDateTime now = LocalDateTime.now();
            int ttlHours = req.ttlHours() == null || req.ttlHours() <= 0 ? 72 : req.ttlHours();
            List<String> skus = normalizeScopeList(req.skus());
            List<String> platforms = normalizeScopeList(req.platforms());
            LocalDate from = req.fromInclusive() != null ? req.fromInclusive() : LocalDate.now().minusDays(7);
            LocalDate to = req.toExclusive() != null ? req.toExclusive() : LocalDate.now();

            // ② 组装不可变指标、趋势、标签与证据载荷，计算 SHA-256 内容摘要供报告发布前对账。
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("metrics", req.metrics() == null ? Map.of() : req.metrics());
            payload.put("trendPoints", req.trendPoints() == null ? List.of() : req.trendPoints());
            payload.put("tags", req.tags() == null ? List.of() : req.tags());
            payload.put("evidence", req.evidence() == null ? List.of() : req.evidence());
            String payloadJson = mapper.writeValueAsString(payload);
            String digest = sha256(payloadJson);

            // ③ 持久化快照实体并写入默认过期时间，后续正式报告发布通过租约延长保留期。
            DataSnapshotEntity entity = new DataSnapshotEntity();
            entity.setSnapshotId("ds-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
            entity.setDatasetKey(req.datasetKey());
            entity.setScopeHash(sha256(req.datasetKey() + "|" + skus + "|" + platforms + "|" + from + "|" + to));
            entity.setSkusJson(mapper.writeValueAsString(skus));
            entity.setPlatformsJson(mapper.writeValueAsString(platforms));
            entity.setFromDate(from.toString());
            entity.setToDate(to.toString());
            entity.setMetricContractVersion(req.metricContractVersion() != null
                    ? req.metricContractVersion() : MetricContract.VERSION);
            entity.setPolicyVersion(req.policyVersion() != null ? req.policyVersion() : "metric-policy-v1");
            entity.setDataVersion(req.dataVersion());
            entity.setResultVersion(req.resultVersion());
            entity.setVisibilityPolicy(req.visibilityPolicy() != null ? req.visibilityPolicy() : "STANDARD");
            entity.setContentDigest(digest);
            entity.setPayloadJson(payloadJson);
            entity.setCreatedAt(now);
            entity.setExpiresAt(now.plusHours(ttlHours));
            snapshotRepository.save(entity);
            return toView(entity);
        } catch (Exception e) {
            throw new IllegalStateException("冻结 DataSnapshot 失败: " + e.getMessage(), e);
        }
    }

    @Transactional(readOnly = true)
    public DataSnapshotView getAuthorizedSnapshot(String snapshotId, ScopeRefRecord scopeRecord) {
        DataSnapshotEntity entity = snapshotRepository.findById(snapshotId)
                .orElseThrow(() -> new ScopeAuthException(404, "SNAPSHOT_NOT_FOUND",
                        "DataSnapshot 不存在: " + snapshotId));
        List<String> snapshotSkus = normalizeScopeList(readStringList(entity.getSkusJson()));
        List<String> snapshotPlatforms = normalizeScopeList(readStringList(entity.getPlatformsJson()));
        if (scopeRecord != null) {
            // ① 核对数据集归属，禁止跨租户/跨数据集读取快照。
            if (!entity.getDatasetKey().equals(scopeRecord.datasetKey())) {
                throw new ScopeAuthException(403, "SNAPSHOT_DATASET_FORBIDDEN", "无权读取该数据集快照");
            }
            // ② 核对商品覆盖边界：snapshotSkus 为空代表全盘快照，非全盘调用方不可读取；多 SKU 快照必须全部在授权范围内。
            if (!scopeRecord.allSkus()) {
                if (snapshotSkus.isEmpty() || !scopeRecord.allowsSkus(snapshotSkus)) {
                    throw new ScopeAuthException(403, "SNAPSHOT_SCOPE_EXCEEDED",
                            "当前授权范围窄于快照覆盖商品，拒绝读取 DataSnapshot");
                }
            }
            // ③ 核对平台覆盖边界：调用方受限于指定平台时，禁止读取不限平台（空列表）或超出平台子集的快照。
            List<String> allowedPlatforms = normalizeScopeList(scopeRecord.platforms());
            if (!allowedPlatforms.isEmpty()) {
                if (snapshotPlatforms.isEmpty() || !allowedPlatforms.containsAll(snapshotPlatforms)) {
                    throw new ScopeAuthException(403, "SNAPSHOT_PLATFORM_EXCEEDED",
                            "当前授权平台范围窄于快照覆盖平台，拒绝读取 DataSnapshot");
                }
            }
        }
        return toView(entity);
    }

    @Transactional
    public SnapshotLeaseResponse acquireLease(String snapshotId, SnapshotLeaseRequest req) {
        DataSnapshotEntity entity = snapshotRepository.findByIdForUpdate(snapshotId)
                .orElseThrow(() -> new ScopeAuthException(404, "SNAPSHOT_NOT_FOUND",
                        "DataSnapshot 不存在: " + snapshotId));
        if (req == null || req.reportVersionId() == null || req.reportVersionId().isBlank()) {
            throw new IllegalArgumentException("reportVersionId 不能为空");
        }
        LocalDateTime now = LocalDateTime.now();
        long activeCount = leaseRepository.countBySnapshotIdAndStatusAndLeaseUntilAfter(snapshotId, "ACTIVE", now);
        if (entity.getExpiresAt() != null && entity.getExpiresAt().isBefore(now) && activeCount == 0) {
            throw new ScopeAuthException(410, "SNAPSHOT_EXPIRED",
                    "DataSnapshot 已过期且无有效租约，拒绝继续登记保留: " + snapshotId);
        }
        long ttlDays = req.ttlDays() == null || req.ttlDays() <= 0 ? 30L : req.ttlDays();
        LocalDateTime requestedUntil = now.plusDays(ttlDays);
        SnapshotLeaseEntity lease = leaseRepository
                .findBySnapshotIdAndReportVersionId(snapshotId, req.reportVersionId())
                .orElseGet(SnapshotLeaseEntity::new);
        if (lease.getId() == null) {
            lease.setSnapshotId(snapshotId);
            lease.setReportVersionId(req.reportVersionId());
            lease.setCreatedAt(now);
            lease.setLeaseUntil(requestedUntil);
        } else {
            LocalDateTime existingUntil = lease.getLeaseUntil();
            lease.setLeaseUntil(existingUntil != null && existingUntil.isAfter(requestedUntil)
                    ? existingUntil : requestedUntil);
        }
        lease.setStatus("ACTIVE");
        lease.setUpdatedAt(now);
        leaseRepository.save(lease);
        if (entity.getExpiresAt() == null || lease.getLeaseUntil().isAfter(entity.getExpiresAt())) {
            entity.setExpiresAt(lease.getLeaseUntil());
            snapshotRepository.save(entity);
        }
        return new SnapshotLeaseResponse(snapshotId, req.reportVersionId(),
                lease.getStatus(), lease.getLeaseUntil().toString());
    }

    @Transactional(readOnly = true)
    public SnapshotLeaseResponse getLease(String snapshotId, String reportVersionId) {
        return leaseRepository.findBySnapshotIdAndReportVersionId(snapshotId, reportVersionId)
                .map(lease -> new SnapshotLeaseResponse(
                        snapshotId,
                        reportVersionId,
                        lease.getStatus(),
                        lease.getLeaseUntil() == null ? null : lease.getLeaseUntil().toString()))
                .orElseGet(() -> new SnapshotLeaseResponse(snapshotId, reportVersionId, "NOT_FOUND", null));
    }

    @Transactional
    public SnapshotLeaseResponse releaseLease(String snapshotId, String reportVersionId) {
        DataSnapshotEntity entity = snapshotRepository.findByIdForUpdate(snapshotId).orElse(null);
        SnapshotLeaseEntity lease = leaseRepository
                .findBySnapshotIdAndReportVersionId(snapshotId, reportVersionId)
                .orElse(null);
        if (lease == null) {
            return new SnapshotLeaseResponse(snapshotId, reportVersionId, "RELEASED", LocalDateTime.now().toString());
        }
        lease.setStatus("RELEASED");
        lease.setUpdatedAt(LocalDateTime.now());
        leaseRepository.save(lease);
        return new SnapshotLeaseResponse(snapshotId, reportVersionId,
                lease.getStatus(), lease.getLeaseUntil().toString());
    }

    /**
     * 安全清理过期快照：对候选快照加行级悲观锁后再次校验失效时间与有效租约数，
     * 与 {@link #acquireLease} 严格互斥，避免清理与租约登记并发误删。
     */
    @Transactional
    public int cleanupExpiredSnapshots(LocalDateTime now) {
        LocalDateTime cutoff = now == null ? LocalDateTime.now() : now;
        int deleted = 0;
        for (DataSnapshotEntity candidate : snapshotRepository.findByExpiresAtBefore(cutoff)) {
            DataSnapshotEntity locked = snapshotRepository.findByIdForUpdate(candidate.getSnapshotId()).orElse(null);
            if (locked == null || locked.getExpiresAt() == null || !locked.getExpiresAt().isBefore(cutoff)) {
                continue;
            }
            if (leaseRepository.countBySnapshotIdAndStatusAndLeaseUntilAfter(
                    locked.getSnapshotId(), "ACTIVE", cutoff) > 0) {
                continue;
            }
            snapshotRepository.delete(locked);
            deleted++;
        }
        return deleted;
    }

    public boolean hasActiveLease(String snapshotId) {
        return leaseRepository.countBySnapshotIdAndStatusAndLeaseUntilAfter(
                snapshotId, "ACTIVE", LocalDateTime.now()) > 0;
    }

    private DataSnapshotView toView(DataSnapshotEntity e) {
        try {
            Map<String, Object> payload = mapper.readValue(e.getPayloadJson(), new TypeReference<>() {});
            Map<String, Object> metrics = castMap(payload.get("metrics"));
            List<Map<String, Object>> trendPoints = castListMap(payload.get("trendPoints"));
            List<Map<String, Object>> tags = castListMap(payload.get("tags"));
            List<EvidenceItemView> evidence = mapper.convertValue(
                    payload.getOrDefault("evidence", List.of()), new TypeReference<>() {});
            return new DataSnapshotView(
                    e.getSnapshotId(),
                    e.getDatasetKey(),
                    readStringList(e.getSkusJson()),
                    readStringList(e.getPlatformsJson()),
                    LocalDate.parse(e.getFromDate()),
                    LocalDate.parse(e.getToDate()),
                    e.getMetricContractVersion(),
                    e.getPolicyVersion(),
                    e.getDataVersion(),
                    e.getResultVersion(),
                    e.getContentDigest(),
                    e.getScopeHash(),
                    metrics,
                    trendPoints,
                    tags,
                    evidence,
                    e.getCreatedAt().toString(),
                    e.getExpiresAt().toString()
            );
        } catch (Exception ex) {
            throw new IllegalStateException("反序列化 DataSnapshot 失败: " + ex.getMessage(), ex);
        }
    }

    private List<String> readStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return mapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object obj) {
        return obj instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castListMap(Object obj) {
        return obj instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
    }


    /** 范围列表归一化：去空、去重、排序，保证同一范围生成稳定哈希。 */
    public static List<String> normalizeScopeList(List<String> values) {
        if (values == null) {
            return List.of();
        }
        return values.stream()
                .filter(v -> v != null && !v.isBlank())
                .map(String::trim)
                .distinct()
                .sorted()
                .toList();
    }

    private static String sha256(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return UUID.randomUUID().toString();
        }
    }
}
