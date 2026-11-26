package com.xiaomi.eagle.report;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface ReportRecordRepository extends JpaRepository<ReportRecord, Long> {

    Optional<ReportRecord> findByReportTypeAndBizDateAndScopeKey(String reportType, LocalDate bizDate, String scopeKey);

    List<ReportRecord> findByReportTypeAndBizDateOrderByPublishedAtDesc(String reportType, LocalDate bizDate);

    List<ReportRecord> findByReportTypeOrderByBizDateDescPublishedAtDesc(String reportType);
}
