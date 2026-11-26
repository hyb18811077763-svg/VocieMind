package com.xiaomi.eagle.report;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * 关系库兜底实现：{@code report_snapshot_doc} 以 doc_id 唯一键做「只写一次」。
 *
 * <p>并发下两个执行者同时插入，数据库唯一键决定谁赢，输的一方回读比摘要：
 * 摘要相同是幂等重放，不同就是冲突。写后必须读回（写入确认），读不到按失败处理。
 */
@Slf4j
@RequiredArgsConstructor
public class RdbSnapshotDocStore implements ReportSnapshotDocStore {

    private final ReportSnapshotDocRepository repository;

    @Override
    public String putIfAbsent(String docId, String sha256, String body) {
        ReportSnapshotDoc existing = repository.findByDocId(docId).orElse(null);
        if (existing != null) {
            return verify(existing, sha256);
        }
        ReportSnapshotDoc doc = new ReportSnapshotDoc();
        doc.setDocId(docId);
        doc.setSha256(sha256);
        doc.setBody(body);
        try {
            repository.saveAndFlush(doc);
        } catch (DataIntegrityViolationException e) {
            ReportSnapshotDoc winner = repository.findByDocId(docId)
                    .orElseThrow(() -> new IllegalStateException("快照文档并发写入后不可读：" + docId, e));
            return verify(winner, sha256);
        }
        ReportSnapshotDoc stored = repository.findByDocId(docId)
                .orElseThrow(() -> new IllegalStateException("快照文档写入后不可读：" + docId));
        if (!sha256.equals(stored.getSha256())) {
            throw new IllegalStateException("快照文档写入后摘要不一致：" + docId);
        }
        return sha256;
    }

    private String verify(ReportSnapshotDoc existing, String sha256) {
        if (!existing.getSha256().equals(sha256)) {
            throw new ReportContentConflictException("同一快照文档已存在不同内容 docId=" + existing.getDocId()
                    + " existing=" + existing.getSha256() + " incoming=" + sha256);
        }
        return existing.getSha256();
    }

    @Override
    public String read(String docId) {
        return repository.findByDocId(docId).map(ReportSnapshotDoc::getBody).orElse(null);
    }

    @Override
    public String kind() {
        return "RDB";
    }
}
