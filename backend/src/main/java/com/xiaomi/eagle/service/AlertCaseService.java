package com.xiaomi.eagle.service;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.entity.AlertHistory;
import com.xiaomi.eagle.entity.AlertRecord;
import com.xiaomi.eagle.repository.AlertHistoryRepository;
import com.xiaomi.eagle.repository.AlertRecordRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 预警处理与历史。处理与历史写入同一事务；先比较客户端版本，再由 @Version 防止提交竞争。
 */
@Service
@RequiredArgsConstructor
public class AlertCaseService {

    private final AlertRecordRepository records;
    private final AlertHistoryRepository history;

    @Transactional(readOnly = true)
    public Map<String, Object> list(String type, String status, int page, int size) {
        List<AlertRecord> all = records.findAll().stream()
                .filter(r -> type == null || type.isBlank() || type.equals(type(r)))
                .filter(r -> status == null || status.isBlank() || status.equals(normalize(r.getStatus())))
                .sorted(Comparator.comparing(AlertRecord::getId).reversed())
                .toList();
        int n = Math.max(1, Math.min(size, 100));
        int start = (int) Math.min((long) Math.max(page - 1, 0) * n, all.size());
        return Map.of("records", all.subList(start, Math.min(start + n, all.size())), "total", all.size());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> detail(Long id) {
        AlertRecord r = get(id);
        return Map.of("record", r, "history", history.findByAlertIdOrderByIdAsc(id),
                "legacySnapshot", r.getFactSnapshot() == null);
    }

    @Transactional
    public AlertRecord update(Long id, String next, String operator, String owner, String note, Long expectedVersion) {
        if (operator == null || operator.isBlank() || operator.length() > 64) {
            throw new BusinessException("请填写处理人（1至64字）");
        }
        if (note == null || note.isBlank() || note.length() > 512) {
            throw new BusinessException("请填写处理说明（1至512字）");
        }
        if (owner != null && owner.length() > 64) {
            throw new BusinessException("负责人过长");
        }
        if (expectedVersion == null) {
            throw new BusinessException("请提供 expectedVersion，刷新后再处理");
        }
        AlertRecord r = get(id);
        if (r.getVersion() != expectedVersion) {
            throw new BusinessException(409, "记录已被其他操作更新，请刷新后重试");
        }
        String old = r.getStatus();
        try {
            r.setStatus(MonitoringRules.transition(old, next));
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ex.getMessage());
        }
        if ("PROCESSING".equals(next) && (owner == null || owner.isBlank())) {
            throw new BusinessException("处理中必须指定负责人");
        }
        r.setOwner(owner);
        r.setHandledBy(operator);
        r.setHandledAt(java.time.LocalDateTime.now());
        r.setHandleNote(note);
        AlertHistory h = new AlertHistory();
        h.setAlertId(id);
        h.setPreviousStatus(normalize(old));
        h.setNextStatus(next);
        h.setOperator(operator);
        h.setNote(note);
        history.save(h);
        return records.saveAndFlush(r);
    }

    private AlertRecord get(Long id) {
        return records.findById(id).orElseThrow(() -> new BusinessException("预警不存在"));
    }

    private String type(AlertRecord r) {
        return r.getAlertType() == null ? "REPUTATION" : r.getAlertType();
    }

    private String normalize(String s) {
        return "ACK".equals(s) ? "PROCESSING" : "CLOSED".equals(s) ? "RESOLVED" : s;
    }
}
