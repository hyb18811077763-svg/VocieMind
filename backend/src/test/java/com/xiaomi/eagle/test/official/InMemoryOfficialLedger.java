package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.official.OfficialIngestLedger;
import com.xiaomi.eagle.official.OfficialNlpDtos;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 内存版台账：语义与 {@code JpaOfficialIngestLedger} 对齐（重复批次 / 续做 / eventId 去重）。 */
public class InMemoryOfficialLedger implements OfficialIngestLedger {

    private final Map<String, Row> rows = new LinkedHashMap<>();
    private final Map<String, List<Member>> members = new LinkedHashMap<>();
    private final List<Audit> audits = new ArrayList<>();

    private static final class Row {
        String requestHash;
        String state = "RECEIVED";
        int total;
        int resumes;
        Counters counters = new Counters(0, 0, 0, 0, 0, 0);
        String message;
    }

    @Override
    public Registration register(String ingestBatchId, String requestHash, String datasetKey, String source,
                                 Integer govVersion, int resultVersion, int total) {
        Row row = rows.get(ingestBatchId);
        if (row == null) {
            Row fresh = new Row();
            fresh.requestHash = requestHash;
            fresh.total = total;
            rows.put(ingestBatchId, fresh);
            return new Registration(false, false, total, "RECEIVED", 0);
        }
        if (row.requestHash != null && !row.requestHash.equals(requestHash)) {
            throw new BusinessException(409, "同 ingestBatchId 但请求内容不同");
        }
        if ("DONE".equals(row.state)) {
            return new Registration(true, false, row.total, "DONE", row.resumes);
        }
        row.resumes++;
        row.state = "RECEIVED";
        return new Registration(false, true, row.total, "RECEIVED", row.resumes);
    }

    @Override
    public boolean addMember(Member member) {
        List<Member> list = members.computeIfAbsent(member.ingestBatchId(), k -> new ArrayList<>());
        Set<String> ids = new LinkedHashSet<>();
        for (Member m : list) {
            ids.add(m.eventId());
        }
        if (ids.contains(member.eventId())) {
            return false;
        }
        list.add(member);
        return true;
    }

    @Override
    public void audit(Audit audit) {
        audits.add(audit);
    }

    @Override
    public void finish(String ingestBatchId, Counters counters, String state, String message) {
        Row row = rows.get(ingestBatchId);
        if (row != null) {
            row.counters = counters;
            row.state = state;
            row.message = message;
        }
    }

    @Override
    public void markPartial(String ingestBatchId, String message) {
        Row row = rows.get(ingestBatchId);
        if (row != null) {
            row.state = "PARTIAL";
            row.message = message;
        }
    }

    @Override
    public Optional<OfficialNlpDtos.BatchView> view(String ingestBatchId) {
        Row row = rows.get(ingestBatchId);
        if (row == null) {
            return Optional.empty();
        }
        List<OfficialNlpDtos.ItemResult> items = new ArrayList<>();
        for (Member m : members(ingestBatchId)) {
            items.add(new OfficialNlpDtos.ItemResult(m.index(), m.sourceCommentId(), m.officialKey(),
                    m.taskId(), m.resultVersion(), m.outcome(), m.reason()));
        }
        return Optional.of(new OfficialNlpDtos.BatchView(ingestBatchId, "ds:美妆:official", row.state,
                row.total, row.counters.accepted(), row.counters.updated(), row.counters.duplicated(),
                row.counters.stale(), row.counters.conflicted(), row.counters.rejected(), row.requestHash,
                null, null, row.message, row.resumes, items));
    }

    @Override
    public List<Member> members(String ingestBatchId) {
        return members.getOrDefault(ingestBatchId, List.of());
    }

    @Override
    public long memberCount(String ingestBatchId) {
        return members(ingestBatchId).size();
    }

    public List<Audit> audits() {
        return audits;
    }

    public String state(String ingestBatchId) {
        Row row = rows.get(ingestBatchId);
        return row == null ? null : row.state;
    }
}
