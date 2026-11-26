package com.xiaomi.eagle.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 发布：版本入库 + 发布指针切换必须在同一事务里。
 *
 * <p>顺序固定「先写完整版本，再挪指针」：正文写入失败时事务回滚，指针还指在旧版本上，
 * 历史页面继续可读。任务状态只在指针切换成功后改，避免出现「已发布但没有版本」的中间态。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportPublicationService {

    private final ReportRecordRepository recordRepository;
    private final ReportVersionRepository versionRepository;
    private final ReportRunRepository runRepository;
    private final ReportJobRepository jobRepository;
    private final ObjectMapper objectMapper;
    private final ReportBodyStore bodyStore;

    /**
     * @param job      当前任务（必须仍由 owner 持有租约）
     * @param owner    租约标识：旧执行者回来时更新 0 行，不会覆盖新执行者
     * @param run      本轮执行
     * @param snapshot 本轮快照
     * @param mode     FULL / BASIC
     * @param payload  完整报告 JSON
     * @param validation 校验结果
     */
    @Transactional
    public ReportVersion publish(ReportJob job, String owner, ReportRun run, ReportSnapshot snapshot,
                                 String mode, Map<String, Object> payload,
                                 ReportModels.ValidationResult validation,
                                 String configVersion, String promptVersion, String modelVersion) {
        ReportJob current = jobRepository.findById(job.getId())
                .orElseThrow(() -> new IllegalStateException("任务不存在：" + job.getId()));
        if (!owner.equals(current.getLeaseOwner())) {
            throw new StaleExecutionException("租约已被接管，放弃发布 job=" + job.getId());
        }

        ReportRecord record = recordRepository
                .findByReportTypeAndBizDateAndScopeKey(current.getReportType(), current.getBizDate(),
                        current.getScopeKey())
                .orElseGet(() -> {
                    ReportRecord created = new ReportRecord();
                    created.setReportType(current.getReportType());
                    created.setBizDate(current.getBizDate());
                    created.setScopeKey(current.getScopeKey());
                    return recordRepository.save(created);
                });

        int versionNo = versionRepository.maxVersionNo(record.getId()) + 1;
        ReportVersion version = new ReportVersion();
        version.setRecordId(record.getId());
        version.setJobId(current.getId());
        version.setRunId(run.getRunId());
        version.setSnapshotId(snapshot.getSnapshotId());
        version.setVersionNo(versionNo);
        version.setMode(mode);
        version.setValidationStatus(validation.ok() ? "PASSED" : "DEGRADED");
        version.setValidationDetail(json(validation));
        version.setPublishedAt(LocalDateTime.now());
        String body = json(payload);
        // 关系库模式正文在同一行，必须在 insert 时就带上（老库 payload 仍是 NOT NULL）
        if ("RDB".equals(bodyStore.kind())) {
            version.setPayload(body);
        }
        version.setStorage(bodyStore.kind());
        version = versionRepository.save(version);

        // 正文先写、写后可读、再挪指针：正文写失败时事务回滚，旧版本继续可读
        bodyStore.write(version, body);
        if (bodyStore.read(version) == null) {
            throw new IllegalStateException("报告正文写入后不可读 version=" + version.getId());
        }
        version = versionRepository.save(version);

        record.setCurrentVersionId(version.getId());
        record.setPublishedAt(version.getPublishedAt());
        record.setUpdatedAt(LocalDateTime.now());
        recordRepository.save(record);

        int updated = jobRepository.markPublished(current.getId(), owner, ReportModels.STAGE_DONE,
                version.getId(), LocalDateTime.now());
        if (updated == 0) {
            throw new StaleExecutionException("任务已被接管，发布回滚 job=" + current.getId());
        }

        run.setStatus("SUCCEEDED");
        run.setStage(ReportModels.STAGE_DONE);
        run.setMode(mode);
        run.setSnapshotId(snapshot.getSnapshotId());
        run.setConfigVersion(configVersion);
        run.setPromptVersion(promptVersion);
        run.setModelVersion(modelVersion);
        run.setValidationJson(json(validation));
        run.setFinishedAt(LocalDateTime.now());
        runRepository.save(run);

        log.info("report published job={} version={} mode={} record={}", current.getId(),
                version.getId(), mode, record.getId());
        return version;
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("序列化失败", e);
        }
    }

    /** 租约被接管：旧执行者必须立刻停手，不能写版本也不能改状态。 */
    public static class StaleExecutionException extends RuntimeException {
        public StaleExecutionException(String message) {
            super(message);
        }
    }
}
