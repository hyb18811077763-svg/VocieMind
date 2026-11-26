package com.xiaomi.eagle.collect.source;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/** 采集来源仓储。 */
public interface CollectSourceRepository extends JpaRepository<CollectSource, Long> {

    Optional<CollectSource> findByCode(String code);

    Optional<CollectSource> findByPlatformIgnoreCase(String platform);

    List<CollectSource> findAllByOrderByPlatformAscCodeAsc();
}
