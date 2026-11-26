package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.AiReportCache;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

@Repository
public interface AiReportCacheRepository extends JpaRepository<AiReportCache, Long> {

    Optional<AiReportCache> findByReportTypeAndCacheDate(String reportType, LocalDate cacheDate);

    /** 研判中心：按日期倒序列出已生成的今日研判（只读，不触发生成）。 */
    List<AiReportCache> findByReportTypeOrderByCacheDateDesc(String reportType);
}
