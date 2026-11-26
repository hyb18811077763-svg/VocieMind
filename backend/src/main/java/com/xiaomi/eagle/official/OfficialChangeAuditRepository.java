package com.xiaomi.eagle.official;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface OfficialChangeAuditRepository extends JpaRepository<OfficialChangeAudit, Long> {

    List<OfficialChangeAudit> findByOfficialKeyOrderByIdDesc(String officialKey);

    List<OfficialChangeAudit> findByIngestBatchIdOrderByIdAsc(String ingestBatchId);
}
