package com.xiaomi.eagle.sparkexec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = {
        "voicemind.xxljob.enabled=false"
})
class SparkGovernanceExecutorTest {

    @Autowired
    private SparkGovernanceOrchestrator orchestrator;

    @Autowired
    private SparkGovJobRunRepository runRepository;

    @MockitoBean
    private SparkArchiveReadinessProbe readinessProbe;

    @MockitoBean
    private SparkScriptRunner scriptRunner;

    @BeforeEach
    void setUp() {
        runRepository.deleteAll();
        reset(readinessProbe, scriptRunner);
    }

    @Test
    void handlesNoNewArchivesDuplicateLeaseSubmitFailurePartialHiveFailureTimeoutAndCatchUpSuccess() {
        // 1) 无新归档 -> 直接登记 NO_NEW_ARCHIVES，不启动 spark-submit
        when(readinessProbe.currentWatermark())
                .thenReturn(new SparkArchiveReadinessProbe.ArchiveSnapshot(false, "raw:0:0"));
        var noArch = orchestrator.runGovernance(false, null);
        assertThat(noArch.status()).isEqualTo(SparkGovernanceOrchestrator.STATUS_NO_NEW_ARCHIVES);
        verify(scriptRunner, never()).execute(anyList(), anyLong());

        // 2) 唯一执行租约保护：在途 RUNNING 未过期时重复触发被幂等跳过
        SparkGovJobRunEntity active = new SparkGovJobRunEntity();
        active.setArchiveWatermark("raw:100:100");
        active.setStatus(SparkGovernanceOrchestrator.STATUS_RUNNING);
        active.setLeaseOwner("other-worker");
        active.setLeaseUntil(LocalDateTime.now().plusMinutes(3));
        runRepository.saveAndFlush(active);

        var dup = orchestrator.runGovernance(false, null);
        assertThat(dup.status()).isEqualTo(SparkGovernanceOrchestrator.STATUS_SKIPPED_ACTIVE_LEASE);
        verify(scriptRunner, never()).execute(anyList(), anyLong());

        // 模拟在途租约超时过期 -> 下一次触发会先将旧行收敛为 RUNNING_TIMEOUT，再按新水位执行
        active.setLeaseUntil(LocalDateTime.now().minusSeconds(5));
        runRepository.saveAndFlush(active);

        // 3) spark-submit 提交失败 -> 登记 SUBMIT_FAILED
        when(readinessProbe.currentWatermark())
                .thenReturn(new SparkArchiveReadinessProbe.ArchiveSnapshot(true, "raw:120:120"));
        when(scriptRunner.execute(anyList(), anyLong()))
                .thenReturn(new SparkScriptRunner.ScriptOutcome(false, 20, "SUBMIT_FAILED", null, null, "spark error"));
        var blockedExpired = orchestrator.runGovernance(false, null);
        assertThat(blockedExpired.status()).isEqualTo(SparkGovernanceOrchestrator.STATUS_RUNNING_TIMEOUT);
        verify(scriptRunner, never()).execute(anyList(), anyLong());
        var submitFail = orchestrator.runGovernance(false, null, blockedExpired.runId());
        assertThat(submitFail.status()).isEqualTo(SparkGovernanceOrchestrator.STATUS_SUBMIT_FAILED);
        assertThat(runRepository.findById(active.getId()).orElseThrow().getStatus())
                .isEqualTo(SparkGovernanceOrchestrator.STATUS_RUNNING_TIMEOUT);

        // 4) 部分产出：Spark 写出了 gov_version=7，但 Hive 注册/可读校验失败 -> HIVE_REGISTER_FAILED (hivePartitionVerified=false)
        when(scriptRunner.execute(anyList(), anyLong()))
                .thenReturn(new SparkScriptRunner.ScriptOutcome(false, 21, "HIVE_REGISTER_FAILED", 7L, null, "beeline error"));
        var partial = orchestrator.runGovernance(false, null);
        assertThat(partial.status()).isEqualTo(SparkGovernanceOrchestrator.STATUS_HIVE_REGISTER_FAILED);
        assertThat(partial.govVersion()).isEqualTo(7L);
        assertThat(partial.hivePartitionVerified()).isFalse();

        // 5) 超时后仍在运行 -> 登记 RUNNING_TIMEOUT
        when(scriptRunner.execute(anyList(), anyLong()))
                .thenReturn(new SparkScriptRunner.ScriptOutcome(true, -1, "RUNNING_TIMEOUT", null, null, "still running"));
        var timeoutRes = orchestrator.runGovernance(false, null);
        assertThat(timeoutRes.status()).isEqualTo(SparkGovernanceOrchestrator.STATUS_RUNNING_TIMEOUT);

        // 6) 补跑成功且 Hive 分区可读 -> SUCCEEDED + govVersion=8 + hivePartitionVerified=true；随后同水位再触发自动走 NO_NEW_ARCHIVES
        when(scriptRunner.execute(anyList(), anyLong()))
                .thenReturn(new SparkScriptRunner.ScriptOutcome(false, 0, "SUCCEEDED", 8L, 156L, "GOV_STATUS=SUCCEEDED version=8 rows=156"));
        assertThat(orchestrator.runGovernance(true, null).status())
                .isEqualTo(SparkGovernanceOrchestrator.STATUS_RUNNING_TIMEOUT);
        var ok = orchestrator.runGovernance(false, null, timeoutRes.runId());
        assertThat(ok.status()).isEqualTo(SparkGovernanceOrchestrator.STATUS_SUCCEEDED);
        assertThat(ok.govVersion()).isEqualTo(8L);
        assertThat(ok.partitionRows()).isEqualTo(156L);
        assertThat(ok.hivePartitionVerified()).isTrue();

        reset(scriptRunner);
        var sameWatermark = orchestrator.runGovernance(false, null);
        assertThat(sameWatermark.status()).isEqualTo(SparkGovernanceOrchestrator.STATUS_NO_NEW_ARCHIVES);
        verify(scriptRunner, never()).execute(anyList(), anyLong());
    }
}
