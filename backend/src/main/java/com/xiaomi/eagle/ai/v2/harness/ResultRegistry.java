package com.xiaomi.eagle.ai.v2.harness;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 请求级可信工作黑板（ResultRegistry）：所有专业 Subagent 与 T1 直查产出的权威结构化结论统一登记于此。
 */
public class ResultRegistry {

    public record Finding(
            String findingId,
            ExpertRole role,
            String toolName,
            String summary,
            Map<String, Object> metrics,
            List<String> evidenceIds,
            String resultVersion,
            long recordedAtMillis
    ) {
        public Finding {
            metrics = metrics == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(metrics));
            evidenceIds = evidenceIds == null ? List.of() : List.copyOf(evidenceIds);
        }
    }

    public record DelegationRecord(
            String delegationId,
            String action,
            String agentId,
            ExpertRole role,
            int planVersion,
            boolean allowed,
            String denyCode,
            long recordedAtMillis
    ) {
    }

    private final List<Finding> findings = Collections.synchronizedList(new ArrayList<>());
    private final List<DelegationRecord> delegations = Collections.synchronizedList(new ArrayList<>());

    public Finding register(ExpertRole role, String toolName, String summary,
                            Map<String, Object> metrics, List<String> evidenceIds, String resultVersion) {
        Finding finding = new Finding(
                "fnd-" + UUID.randomUUID().toString().substring(0, 8),
                role,
                toolName,
                summary == null ? "" : summary,
                metrics,
                evidenceIds,
                resultVersion,
                System.currentTimeMillis());
        findings.add(finding);
        return finding;
    }

    public DelegationRecord recordDelegation(String action, String agentId, ExpertRole role,
                                             int planVersion, boolean allowed, String denyCode) {
        DelegationRecord rec = new DelegationRecord(
                "dlg-" + UUID.randomUUID().toString().substring(0, 8),
                action == null ? "agent_spawn" : action,
                agentId == null ? "" : agentId,
                role,
                planVersion,
                allowed,
                denyCode,
                System.currentTimeMillis());
        delegations.add(rec);
        return rec;
    }

    public List<DelegationRecord> delegations() {
        synchronized (delegations) {
            return List.copyOf(delegations);
        }
    }

    public List<Finding> findings() {
        synchronized (findings) {
            return List.copyOf(findings);
        }
    }

    public boolean isEmpty() {
        return findings.isEmpty();
    }
}
