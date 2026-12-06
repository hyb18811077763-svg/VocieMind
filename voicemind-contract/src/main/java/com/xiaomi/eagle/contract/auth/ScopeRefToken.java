package com.xiaomi.eagle.contract.auth;

import java.time.Instant;

/**
 * 短期授权凭证载荷（最长 5 分钟）：主体、数据集、受众、过期时间、scopeRef、授权版本。
 */
public record ScopeRefToken(
        String sub,
        String datasetKey,
        String aud,
        long expEpochSec,
        String scopeRef,
        long authVersion,
        long iatEpochSec
) {
    public boolean expiredAt(Instant now) {
        long epoch = now == null ? Instant.now().getEpochSecond() : now.getEpochSecond();
        return epoch >= expEpochSec;
    }
}
