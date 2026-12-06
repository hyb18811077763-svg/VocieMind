package com.xiaomi.eagle.sparkexec;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Spark 治理受控编排器（唯一执行权 + 状态分级 + 补跑前置对账）：
 * <ul>
 *   <li><b>唯一执行权</b>：存在有效租约的 {@code RUNNING} 任务时，重复触发直接返回 {@code SKIPPED_ACTIVE_LEASE}；</li>
 *   <li><b>补跑前置对账</b>：发现上一次记录为 {@code RUNNING_TIMEOUT} 或租约过期的 {@code RUNNING}，先收敛状态再按归档水位决定补跑；</li>
 *   <li><b>明确状态分级</b>：{@code NO_NEW_ARCHIVES}、{@code SUBMIT_FAILED}、{@code HIVE_REGISTER_FAILED}（Spark 已成功但 Hive 注册失败的部分产出）、
 *       {@code RUNNING_TIMEOUT}、{@code SUCCEEDED}（含 {@code govVersion} 与 Hive 分区可读确认）。</li>
 * </ul>
 */
@Slf4j
@Service
public class SparkGovernanceOrchestrator {

    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_NO_NEW_ARCHIVES = "NO_NEW_ARCHIVES";
    public static final String STATUS_SUBMIT_FAILED = "SUBMIT_FAILED";
    public static final String STATUS_HIVE_REGISTER_FAILED = "HIVE_REGISTER_FAILED";
    public static final String STATUS_RUNNING_TIMEOUT = "RUNNING_TIMEOUT";
    public static final String STATUS_SUCCEEDED = "SUCCEEDED";
    public static final String STATUS_SKIPPED_ACTIVE_LEASE = "SKIPPED_ACTIVE_LEASE";

    private static final String GOVERNANCE_LOCK = "voicemind:spark-governance";

    private final DataSource dataSource;
    private final SparkGovJobRunRepository runRepository;
    private final SparkArchiveReadinessProbe readinessProbe;
    private final SparkScriptRunner scriptRunner;
    private final long timeoutSeconds;
    private final long leaseSeconds;
    private final String instanceOwner = "spark-exec-" + UUID.randomUUID().toString().substring(0, 8);

    public SparkGovernanceOrchestrator(
            DataSource dataSource,
            SparkGovJobRunRepository runRepository,
            SparkArchiveReadinessProbe readinessProbe,
            SparkScriptRunner scriptRunner,
            @Value("${voicemind.spark.timeout-seconds:300}") long timeoutSeconds,
            @Value("${voicemind.spark.lease-seconds:360}") long leaseSeconds) {
        this.dataSource = dataSource;
        this.runRepository = runRepository;
        this.readinessProbe = readinessProbe;
        this.scriptRunner = scriptRunner;
        this.timeoutSeconds = Math.max(5L, timeoutSeconds);
        this.leaseSeconds = Math.max(10L, leaseSeconds);
    }

    public record GovernanceRunResult(
            Long runId,
            String status,
            Long govVersion,
            Long partitionRows,
            boolean hivePartitionVerified,
            String message
    ) {
        public boolean businessOk() {
            return STATUS_SUCCEEDED.equals(status)
                    || STATUS_NO_NEW_ARCHIVES.equals(status)
                    || STATUS_SKIPPED_ACTIVE_LEASE.equals(status);
        }
    }

    /** ① 获取数据库会话锁，在整个脚本执行期间持有，跨实例只允许一个提交者。 */
    public synchronized GovernanceRunResult runGovernance(boolean force, String datasetKey) {
        return runGovernance(force, datasetKey, null);
    }

    public synchronized GovernanceRunResult runGovernance(boolean force, String datasetKey, Long reconciledRunId) {
        try (Connection connection = dataSource.getConnection()) {
            if ("H2".equals(connection.getMetaData().getDatabaseProductName())) {
                return runWithLease(force, datasetKey, reconciledRunId);
            }
            try (var claim = connection.prepareStatement("SELECT GET_LOCK(?, 0)")) {
                claim.setString(1, GOVERNANCE_LOCK);
                try (var result = claim.executeQuery()) {
                    if (!result.next() || result.getInt(1) != 1) {
                        return new GovernanceRunResult(null, STATUS_SKIPPED_ACTIVE_LEASE, null, null,
                                false, "治理作业由另一个执行器持有");
                    }
                }
            }
            try {
                return runWithLease(force, datasetKey, reconciledRunId);
            } finally {
                try (var release = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                    release.setString(1, GOVERNANCE_LOCK);
                    release.execute();
                } catch (SQLException ex) {
                    // 释放失败时终止底层会话，避免把持锁连接归还给连接池。
                    connection.abort(Runnable::run);
                    throw ex;
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("无法安全取得或释放 Spark 治理执行权", ex);
        }
    }

    private GovernanceRunResult runWithLease(boolean force, String datasetKey, Long reconciledRunId) {
        LocalDateTime now = LocalDateTime.now();
        Optional<SparkGovJobRunEntity> active = runRepository
                .findFirstByStatusAndLeaseUntilAfterOrderByIdDesc(STATUS_RUNNING, now);
        if (active.isPresent()) {
            SparkGovJobRunEntity inFlight = active.get();
            return new GovernanceRunResult(inFlight.getId(), STATUS_SKIPPED_ACTIVE_LEASE,
                    inFlight.getGovVersion(), inFlight.getPartitionRows(), false,
                    "Active governance lease held until " + inFlight.getLeaseUntil() + " (runId=" + inFlight.getId() + ")");
        }

        // ② 上一轮超时或失去租约时无法从数据库证明容器已经停机，补跑必须确认同一个运行 ID。
        var expired = runRepository.findFirstByStatusOrderByIdDesc(STATUS_RUNNING);
        expired.ifPresent(stale -> {
            stale.setStatus(STATUS_RUNNING_TIMEOUT);
            stale.setErrorCode("LEASE_EXPIRED");
            stale.setUpdatedAt(now);
            runRepository.saveAndFlush(stale);
        });
        var uncertain = runRepository.findFirstByOrderByIdDesc()
                .filter(run -> STATUS_RUNNING_TIMEOUT.equals(run.getStatus()));
        if (uncertain.isPresent() && !Objects.equals(uncertain.get().getId(), reconciledRunId)) {
            var run = uncertain.get();
            return new GovernanceRunResult(run.getId(), STATUS_RUNNING_TIMEOUT, run.getGovVersion(), null,
                    false, "核对 Spark 容器中旧作业已退出后，以 reconciledRunId=" + run.getId() + " 补跑");
        }

        // ③ 提交前核对采集归档水位：无新归档且无历史未完成部分产出、也未指定 force 时，直接登记 NO_NEW_ARCHIVES。
        SparkArchiveReadinessProbe.ArchiveSnapshot snap = readinessProbe.currentWatermark();
        Optional<SparkGovJobRunEntity> latestAny = runRepository.findFirstByOrderByIdDesc();
        boolean previousNeedsRecovery = latestAny.isPresent()
                && (STATUS_HIVE_REGISTER_FAILED.equals(latestAny.get().getStatus())
                || STATUS_RUNNING_TIMEOUT.equals(latestAny.get().getStatus())
                || STATUS_SUBMIT_FAILED.equals(latestAny.get().getStatus()));
        Optional<SparkGovJobRunEntity> lastSuccess = runRepository.findFirstByStatusOrderByIdDesc(STATUS_SUCCEEDED);

        if (!force && !previousNeedsRecovery) {
            if (!snap.hasArchives()
                    || (!"unprobed".equals(snap.watermark())
                    && !"script-managed".equals(snap.watermark())
                    && lastSuccess.isPresent()
                    && Objects.equals(lastSuccess.get().getArchiveWatermark(), snap.watermark()))) {
                SparkGovJobRunEntity noOp = new SparkGovJobRunEntity();
                noOp.setArchiveWatermark(snap.watermark());
                noOp.setStatus(STATUS_NO_NEW_ARCHIVES);
                noOp.setHivePartitionVerified(false);
                noOp.setStartedAt(now);
                noOp.setFinishedAt(now);
                noOp.setUpdatedAt(now);
                noOp = runRepository.saveAndFlush(noOp);
                return new GovernanceRunResult(noOp.getId(), STATUS_NO_NEW_ARCHIVES, null, null, false,
                        "No new raw_capture archives since watermark=" + snap.watermark());
            }
        }

        // ④ 登记唯一执行租约并调用仓库内受控脚本。
        SparkGovJobRunEntity run = new SparkGovJobRunEntity();
        run.setArchiveWatermark(snap.watermark());
        run.setStatus(STATUS_RUNNING);
        run.setLeaseOwner(instanceOwner);
        run.setLeaseUntil(now.plusSeconds(leaseSeconds));
        run.setStartedAt(now);
        run.setUpdatedAt(now);
        run = runRepository.saveAndFlush(run);

        List<String> safeArgs = new ArrayList<>();
        if (force) {
            safeArgs.add("--force");
        }
        if (datasetKey != null && !datasetKey.isBlank()) {
            safeArgs.add("--datasetKey=" + datasetKey.trim());
        }

        SparkScriptRunner.ScriptOutcome outcome = scriptRunner.execute(safeArgs, timeoutSeconds);
        LocalDateTime end = LocalDateTime.now();
        run.setUpdatedAt(end);

        // ⑤ 严格区分超时运行中、提交失败、Spark 成功但 Hive 注册失败（部分产出）、无新归档与完全成功。
        if (outcome.timedOut()) {
            run.setStatus(STATUS_RUNNING_TIMEOUT);
            run.setErrorCode("SCRIPT_TIMEOUT");
            run.setErrorMessage(clip(outcome.rawOutput(), 480));
            runRepository.saveAndFlush(run);
            return new GovernanceRunResult(run.getId(), STATUS_RUNNING_TIMEOUT, outcome.govVersion(), null, false,
                    "Spark governance timed out after " + timeoutSeconds + "s; check container status before catch-up");
        }

        run.setLeaseUntil(null);
        run.setFinishedAt(end);
        run.setGovVersion(outcome.govVersion());
        run.setPartitionRows(outcome.partitionRows());

        return switch (outcome.parsedStatus()) {
            case STATUS_NO_NEW_ARCHIVES -> {
                run.setStatus(STATUS_NO_NEW_ARCHIVES);
                runRepository.saveAndFlush(run);
                yield new GovernanceRunResult(run.getId(), STATUS_NO_NEW_ARCHIVES, null, null, false,
                        "Spark governance reported NO_NEW_ARCHIVES");
            }
            case STATUS_HIVE_REGISTER_FAILED -> {
                run.setStatus(STATUS_HIVE_REGISTER_FAILED);
                run.setHivePartitionVerified(false);
                run.setErrorCode("HIVE_PARTITION_UNREADABLE");
                run.setErrorMessage(clip(outcome.rawOutput(), 480));
                runRepository.saveAndFlush(run);
                yield new GovernanceRunResult(run.getId(), STATUS_HIVE_REGISTER_FAILED, outcome.govVersion(), null, false,
                        "Partial output: Spark produced gov_version=" + outcome.govVersion() + " but Hive registration/read failed");
            }
            case STATUS_SUCCEEDED -> {
                run.setStatus(STATUS_SUCCEEDED);
                run.setHivePartitionVerified(true);
                runRepository.saveAndFlush(run);
                yield new GovernanceRunResult(run.getId(), STATUS_SUCCEEDED, outcome.govVersion(), outcome.partitionRows(), true,
                        "Spark governance succeeded gov_version=" + outcome.govVersion() + " rows=" + outcome.partitionRows());
            }
            default -> {
                run.setStatus(STATUS_SUBMIT_FAILED);
                run.setHivePartitionVerified(false);
                run.setErrorCode("SPARK_SUBMIT_EXIT_" + outcome.exitCode());
                run.setErrorMessage(clip(outcome.rawOutput(), 480));
                runRepository.saveAndFlush(run);
                yield new GovernanceRunResult(run.getId(), STATUS_SUBMIT_FAILED, outcome.govVersion(), null, false,
                        "Spark submit failed exit=" + outcome.exitCode());
            }
        };
    }

    public List<SparkGovJobRunEntity> recentRuns() {
        return runRepository.findTop20ByOrderByIdDesc();
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
