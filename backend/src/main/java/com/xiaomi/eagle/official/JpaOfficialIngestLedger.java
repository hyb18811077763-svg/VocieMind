package com.xiaomi.eagle.official;

import com.xiaomi.eagle.common.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * MySQL 台账实现。
 *
 * <p>注意 {@link #register} 与 {@link #addMember} <b>没有</b>外层事务：
 * 唯一键冲突（并发重投）要靠捕获 {@link DataIntegrityViolationException} 后"重新读一次"来恢复，
 * 如果包在同一个事务里，异常会把事务标成 rollback-only，后续读取必然失败。
 * 每次 save 自己是一个短事务，冲突后重读是干净的新事务——这正是补登能工作的原因。
 */
@Slf4j
@Service
public class JpaOfficialIngestLedger implements OfficialIngestLedger {

    private static final String STATE_RECEIVED = "RECEIVED";
    private static final String STATE_DONE = "DONE";
    private static final String STATE_PARTIAL = "PARTIAL";

    private final OfficialIngestBatchRepository batchRepository;
    private final OfficialIngestItemRepository itemRepository;
    private final OfficialChangeAuditRepository auditRepository;

    public JpaOfficialIngestLedger(OfficialIngestBatchRepository batchRepository,
                                   OfficialIngestItemRepository itemRepository,
                                   OfficialChangeAuditRepository auditRepository) {
        this.batchRepository = batchRepository;
        this.itemRepository = itemRepository;
        this.auditRepository = auditRepository;
    }

    @Override
    public Registration register(String ingestBatchId, String requestHash, String datasetKey, String source,
                                 Integer govVersion, int resultVersion, int total) {
        Optional<OfficialIngestBatch> found = batchRepository.findByIngestBatchId(ingestBatchId);
        if (found.isPresent()) {
            return existing(found.get(), requestHash);
        }
        OfficialIngestBatch row = new OfficialIngestBatch();
        row.setIngestBatchId(ingestBatchId);
        row.setDatasetKey(datasetKey);
        row.setSource(source);
        row.setGovVersion(govVersion);
        row.setResultVersion(resultVersion);
        row.setTotal(total);
        row.setState(STATE_RECEIVED);
        row.setRequestHash(requestHash);
        row.setReceivedAt(LocalDateTime.now());
        try {
            batchRepository.saveAndFlush(row);
            return new Registration(false, false, total, STATE_RECEIVED, 0);
        } catch (DataIntegrityViolationException e) {
            // 并发重投同批次：唯一键挡住后重读，按已有台账判定（duplicate 或 resume）
            OfficialIngestBatch concurrent = batchRepository.findByIngestBatchId(ingestBatchId)
                    .orElseThrow(() -> new BusinessException(500,
                            "批次台账唯一键冲突但读不到记录: " + ingestBatchId));
            return existing(concurrent, requestHash);
        }
    }

    private Registration existing(OfficialIngestBatch row, String requestHash) {
        if (row.getRequestHash() != null && requestHash != null && !row.getRequestHash().equals(requestHash)) {
            throw new BusinessException(409, "同 ingestBatchId（" + row.getIngestBatchId()
                    + "）但请求内容不同：请换新批次号或按新 resultVersion 重投，拒绝覆盖已登记结论");
        }
        if (STATE_DONE.equals(row.getState())) {
            // DONE：整批已生效，直接幂等返回，不再碰 Mongo
            return new Registration(true, false, row.getTotal(), STATE_DONE, row.getResumes());
        }
        // RECEIVED：上次中断（Mongo 不可用/成员登记失败）；PARTIAL：上次有非法/冲突条目。
        // 两者都按"续做"处理：Mongo 侧幂等，成员按 eventId 去重，重复投递不产生新行。
        row.setResumes(row.getResumes() + 1);
        row.setState(STATE_RECEIVED);
        row.setMessage(null);
        row.setFinishedAt(null);
        batchRepository.save(row);
        log.warn("official 批次续做 ingestBatchId={} resumes={}", row.getIngestBatchId(), row.getResumes());
        return new Registration(false, true, row.getTotal(), STATE_RECEIVED, row.getResumes());
    }

    @Override
    public boolean addMember(Member member) {
        if (itemRepository.existsByIngestBatchIdAndEventId(member.ingestBatchId(), member.eventId())) {
            return false;
        }
        OfficialIngestItem row = new OfficialIngestItem();
        row.setIngestBatchId(member.ingestBatchId());
        row.setEventId(member.eventId());
        row.setOfficialKey(member.officialKey());
        row.setTaskId(member.taskId());
        row.setSource(member.source());
        row.setSourceCommentId(member.sourceCommentId());
        row.setResultVersion(member.resultVersion());
        row.setPayloadHash(member.payloadHash());
        row.setOutcome(member.outcome());
        row.setReason(truncate(member.reason(), 300));
        row.setWritten(member.written() ? 1 : 0);
        row.setIndexNo(member.index());
        row.setCreatedAt(LocalDateTime.now());
        try {
            itemRepository.saveAndFlush(row);
            return true;
        } catch (DataIntegrityViolationException e) {
            // 并发补登同一成员：唯一键就是答案，不当失败
            return false;
        }
    }

    @Override
    public void audit(Audit audit) {
        OfficialChangeAudit row = new OfficialChangeAudit();
        row.setOfficialKey(truncate(audit.officialKey(), 200));
        row.setTaskId(truncate(audit.taskId(), 240));
        row.setDatasetKey(truncate(audit.datasetKey(), 64));
        row.setIngestBatchId(truncate(audit.ingestBatchId(), 96));
        row.setEventId(truncate(audit.eventId(), 64));
        row.setSourceCommentId(truncate(audit.sourceCommentId(), 120));
        row.setFromVersion(audit.fromVersion());
        row.setToVersion(audit.toVersion());
        row.setOutcome(audit.outcome());
        row.setChangedFields(truncate(audit.changedFields(), 400));
        row.setCreatedAt(LocalDateTime.now());
        auditRepository.save(row);
    }

    @Override
    @Transactional
    public void finish(String ingestBatchId, Counters counters, String state, String message) {
        batchRepository.findByIngestBatchId(ingestBatchId).ifPresent(row -> {
            row.setAccepted(counters.accepted());
            row.setUpdated(counters.updated());
            row.setDuplicated(counters.duplicated());
            row.setStale(counters.stale());
            row.setConflicted(counters.conflicted());
            row.setRejected(counters.rejected());
            row.setState(state);
            row.setMessage(truncate(message, 500));
            row.setFinishedAt(LocalDateTime.now());
            batchRepository.save(row);
        });
    }

    @Override
    @Transactional
    public void markPartial(String ingestBatchId, String message) {
        batchRepository.findByIngestBatchId(ingestBatchId).ifPresent(row -> {
            row.setState(STATE_PARTIAL);
            row.setMessage(truncate(message, 500));
            batchRepository.save(row);
        });
    }

    @Override
    public Optional<OfficialNlpDtos.BatchView> view(String ingestBatchId) {
        return batchRepository.findByIngestBatchId(ingestBatchId).map(row -> new OfficialNlpDtos.BatchView(
                row.getIngestBatchId(), row.getDatasetKey(), row.getState(), row.getTotal(), row.getAccepted(),
                row.getUpdated(), row.getDuplicated(), row.getStale(), row.getConflicted(), row.getRejected(),
                row.getRequestHash(), row.getReceivedAt(), row.getFinishedAt(), row.getMessage(),
                row.getResumes(), toItemResults(members(ingestBatchId))));
    }

    @Override
    public List<Member> members(String ingestBatchId) {
        List<Member> out = new ArrayList<>();
        for (OfficialIngestItem row : itemRepository.findByIngestBatchIdOrderByIndexNoAsc(ingestBatchId)) {
            out.add(new Member(row.getIngestBatchId(), row.getIndexNo(), row.getEventId(), row.getOfficialKey(),
                    row.getTaskId(), row.getSource(), row.getSourceCommentId(),
                    row.getResultVersion() == null ? 0 : row.getResultVersion(), row.getPayloadHash(),
                    row.getOutcome(), row.getReason(), row.getWritten() == 1));
        }
        return out;
    }

    @Override
    public long memberCount(String ingestBatchId) {
        return itemRepository.countByIngestBatchId(ingestBatchId);
    }

    static List<OfficialNlpDtos.ItemResult> toItemResults(List<Member> members) {
        List<OfficialNlpDtos.ItemResult> out = new ArrayList<>(members.size());
        for (Member m : members) {
            out.add(new OfficialNlpDtos.ItemResult(m.index(), m.sourceCommentId(), m.officialKey(),
                    m.taskId(), m.resultVersion(), m.outcome(), m.reason()));
        }
        return out;
    }

    private static String truncate(String v, int max) {
        if (v == null) {
            return null;
        }
        return v.length() <= max ? v : v.substring(0, max);
    }
}
