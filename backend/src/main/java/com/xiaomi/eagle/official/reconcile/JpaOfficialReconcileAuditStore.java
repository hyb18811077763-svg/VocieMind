package com.xiaomi.eagle.official.reconcile;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** 审计落库（H2/MySQL 通用；写失败只记日志，不能让对账整体失败）。 */
@Slf4j
@Component
public class JpaOfficialReconcileAuditStore implements OfficialReconcileAuditStore {

    private final OfficialReconcileRecordRepository repository;

    public JpaOfficialReconcileAuditStore(OfficialReconcileRecordRepository repository) {
        this.repository = repository;
    }

    @Override
    @Transactional
    public void record(Entry entry) {
        try {
            OfficialReconcileRecord row = new OfficialReconcileRecord();
            row.setDatasetKey(entry.datasetKey());
            row.setOfficialKey(truncate(entry.officialKey(), 256));
            row.setDocId(entry.docId());
            row.setCategory(entry.category());
            row.setMongoTaskId(entry.mongoTaskId());
            row.setMongoVersion(entry.mongoVersion());
            row.setEsVersion(entry.esVersion());
            row.setAction(truncate(entry.action(), 32));
            row.setOperator(truncate(entry.operator(), 128));
            row.setReason(truncate(entry.reason(), 512));
            row.setResult(truncate(entry.result(), 64));
            row.setDetail(truncate(entry.detail(), 1024));
            row.setCreatedAt(entry.createdAt() == null ? LocalDateTime.now() : entry.createdAt());
            repository.save(row);
        } catch (RuntimeException e) {
            log.warn("对账审计写入失败 key={} category={}: {}", entry.officialKey(), entry.category(),
                    e.getMessage());
        }
    }

    @Override
    @Transactional(readOnly = true)
    public List<Entry> recent(String datasetKey, int limit) {
        PageRequest page = PageRequest.of(0, Math.max(1, Math.min(limit, 500)));
        List<OfficialReconcileRecord> rows = StringUtils.hasText(datasetKey)
                ? repository.findByDatasetKeyOrderByIdDesc(datasetKey, page)
                : repository.findAllByOrderByIdDesc(page);
        List<Entry> out = new ArrayList<>(rows.size());
        for (OfficialReconcileRecord row : rows) {
            out.add(new Entry(row.getId(), row.getDatasetKey(), row.getOfficialKey(), row.getDocId(),
                    row.getCategory(), row.getMongoTaskId(), row.getMongoVersion(), row.getEsVersion(),
                    row.getAction(), row.getOperator(), row.getReason(), row.getResult(), row.getDetail(),
                    row.getCreatedAt()));
        }
        return out;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
