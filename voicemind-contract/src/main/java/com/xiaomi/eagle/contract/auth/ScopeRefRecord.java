package com.xiaomi.eagle.contract.auth;

import java.util.List;

/**
 * 存入 Redis 专用键空间（vm:scope:{scopeRef}）的授权范围记录。
 */
public record ScopeRefRecord(
        String scopeRef,
        String subject,
        String datasetKey,
        List<String> skus,
        boolean allSkus,
        List<String> platforms,
        long authVersion,
        long issuedAtEpochSec,
        long expiresAtEpochSec,
        String catalogVersion
) {
    public ScopeRefRecord {
        skus = skus == null ? List.of() : List.copyOf(skus);
        platforms = platforms == null ? List.of() : List.copyOf(platforms);
    }

    public boolean allowsSkus(List<String> requestedSkus) {
        if (allSkus) {
            return true;
        }
        if (requestedSkus == null || requestedSkus.isEmpty()) {
            return false;
        }
        return skus.containsAll(requestedSkus);
    }
}
