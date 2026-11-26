package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.AiExplainCache;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.Optional;

/** AI 解读缓存：按 (targetType, targetKey, cacheDate, chartKey) 命中。 */
public interface AiExplainCacheRepository extends JpaRepository<AiExplainCache, Long> {

    Optional<AiExplainCache> findByTargetTypeAndTargetKeyAndCacheDateAndChartKey(
            String targetType, String targetKey, LocalDate cacheDate, String chartKey);
}
