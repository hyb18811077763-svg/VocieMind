package com.xiaomi.eagle.sparkexec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 专用 Spark 治理执行器的第三批 XXL-JOB 作业处理器（{@code voicemindSparkGovernanceJob}）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SparkXxlJobHandler {

    private final SparkGovernanceOrchestrator orchestrator;
    private final ObjectMapper objectMapper;

    @XxlJob("voicemindSparkGovernanceJob")
    public void voicemindSparkGovernanceJob() {
        String rawParam = XxlJobHelper.getJobParam();
        boolean force = false;
        String datasetKey = null;
        Long reconciledRunId = null;
        if (rawParam != null && !rawParam.isBlank()) {
            String trimmed = rawParam.trim();
            try {
                if ("force".equalsIgnoreCase(trimmed) || "--force".equalsIgnoreCase(trimmed)) {
                    force = true;
                } else if (trimmed.startsWith("{")) {
                    JsonNode node = objectMapper.readTree(trimmed);
                    force = node.path("force").asBoolean(false);
                    if (node.hasNonNull("reconciledRunId")) {
                        var id = node.get("reconciledRunId");
                        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.asLong() <= 0) {
                            throw new IllegalArgumentException("reconciledRunId 必须是正整数");
                        }
                        reconciledRunId = id.asLong();
                    }
                    if (node.hasNonNull("datasetKey") && !node.get("datasetKey").asText().isBlank()) {
                        datasetKey = node.get("datasetKey").asText().trim();
                    }
                }
            } catch (Exception badParam) {
                String msg = "INVALID_PARAM: " + badParam.getMessage();
                XxlJobHelper.log(msg);
                XxlJobHelper.handleFail(msg);
                return;
            }
        }

        SparkGovernanceOrchestrator.GovernanceRunResult res = orchestrator.runGovernance(force, datasetKey, reconciledRunId);
        String summary = "runId=" + res.runId() + " status=" + res.status()
                + " govVersion=" + res.govVersion()
                + " hiveVerified=" + res.hivePartitionVerified()
                + " msg=" + res.message();
        XxlJobHelper.log(summary);
        if (res.businessOk()) {
            XxlJobHelper.handleSuccess(summary);
        } else if (SparkGovernanceOrchestrator.STATUS_RUNNING_TIMEOUT.equals(res.status())) {
            XxlJobHelper.handleTimeout(summary);
        } else {
            XxlJobHelper.handleFail(summary);
        }
    }
}
