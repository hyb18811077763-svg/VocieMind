package com.xiaomi.eagle.sparkexec;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@RestController
@RequiredArgsConstructor
public class SparkExecutorController {

    private final SparkGovernanceOrchestrator orchestrator;

    @GetMapping("/api/spark-executor/health")
    public Map<String, Object> health() {
        return Map.of("code", 0, "message", "ok",
                "data", Map.of("service", "voicemind-spark-executor", "status", "UP"));
    }

    @GetMapping("/api/spark-executor/runs")
    public Map<String, Object> runSummary() {
        // ① 只公开运行状态和治理产出，执行日志及租约留在内部接口。
        var runs = orchestrator.recentRuns().stream()
                .map(row -> new RunSummary(row.getId(), row.getStatus(), row.getGovVersion(),
                        row.getPartitionRows(), row.isHivePartitionVerified(), row.getStartedAt(), row.getFinishedAt()))
                .toList();
        return Map.of("code", 0, "message", "ok", "data", runs);
    }

    private record RunSummary(Long id, String status, Long govVersion, Long partitionRows,
                              boolean hivePartitionVerified, LocalDateTime startedAt, LocalDateTime finishedAt) {
    }

    @GetMapping("/internal/v1/spark-executor/runs")
    public Map<String, Object> recentRuns() {
        List<SparkGovJobRunEntity> runs = orchestrator.recentRuns();
        return Map.of("code", 0, "message", "ok", "data", runs);
    }
}
