package com.xiaomi.eagle.sparkexec;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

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

    @GetMapping("/internal/v1/spark-executor/runs")
    public Map<String, Object> recentRuns() {
        List<SparkGovJobRunEntity> runs = orchestrator.recentRuns();
        return Map.of("code", 0, "message", "ok", "data", runs);
    }
}
