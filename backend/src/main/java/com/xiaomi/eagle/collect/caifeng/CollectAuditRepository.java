package com.xiaomi.eagle.collect.caifeng;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** 留痕仓储。 */
@Transactional
public interface CollectAuditRepository extends JpaRepository<CollectAuditLog, Long> {

    List<CollectAuditLog> findByTaskIdOrderByIdAsc(Long taskId);

    List<CollectAuditLog> findByTaskIdOrderByIdDesc(Long taskId);

    List<CollectAuditLog> findByKindOrderByIdAsc(String kind);

    long countByTaskIdAndKind(Long taskId, String kind);
}
