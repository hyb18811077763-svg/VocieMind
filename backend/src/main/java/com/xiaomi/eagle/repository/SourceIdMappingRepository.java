package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.SourceIdMapping;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/** 来源 ID 映射查询。 */
public interface SourceIdMappingRepository extends JpaRepository<SourceIdMapping, Long> {

    Optional<SourceIdMapping> findByEntityTypeAndSourceId(String entityType, String sourceId);

    boolean existsByEntityTypeAndSourceId(String entityType, String sourceId);
}
