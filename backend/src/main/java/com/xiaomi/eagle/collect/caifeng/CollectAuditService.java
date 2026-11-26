package com.xiaomi.eagle.collect.caifeng;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * 留痕服务。
 *
 * <p>留痕必须「不影响主流程」：写失败只打日志，不能把已经成功的归档或终态提交带崩；
 * 也不能在别人的事务里留下半条记录，所以单独用 REQUIRES_NEW 提交。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CollectAuditService {

    private static final int DETAIL_LIMIT = 2000;

    private final CollectAuditRepository audits;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void log(Long taskId, Long batchId, String kind, String detail, String actor) {
        try {
            CollectAuditLog row = new CollectAuditLog();
            row.setTaskId(taskId);
            row.setBatchId(batchId);
            row.setKind(kind);
            row.setDetail(truncate(detail));
            row.setActor(actor);
            row.setCreatedAt(LocalDateTime.now());
            audits.saveAndFlush(row);
        } catch (Exception e) {
            // 留痕失败不能影响业务结论
            log.warn("留痕写入失败: kind={} taskId={} reason={}", kind, taskId, e.getMessage());
        }
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() > DETAIL_LIMIT ? s.substring(0, DETAIL_LIMIT) : s;
    }
}
