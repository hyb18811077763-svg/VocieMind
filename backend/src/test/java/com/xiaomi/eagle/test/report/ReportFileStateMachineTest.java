package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.report.ReportFile;
import com.xiaomi.eagle.report.ReportFileRepository;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportRecord;
import com.xiaomi.eagle.report.ReportRecordRepository;
import com.xiaomi.eagle.report.ReportVersion;
import com.xiaomi.eagle.report.ReportVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * report_file 租约状态机验收：唯一键、单执行者领取、token 栅栏、退避重试、人工补偿。
 *
 * <p>全部用真实的 H2 + JPA：状态迁移靠条件 UPDATE 决胜负，mock 掉数据库就测不出
 * 「两个执行者同时领取只有一个成功」这种事了。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reportfile;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.report.scheduler-enabled=false",
        "eagle.report.tick-ms=600000",
        "eagle.report.file.tick-ms=3600000"})
class ReportFileStateMachineTest {

    @Autowired
    ReportFileRepository fileRepository;
    @Autowired
    ReportVersionRepository versionRepository;
    @Autowired
    ReportRecordRepository recordRepository;

    private Long versionId;

    @BeforeEach
    void seedPublishedVersion() {
        fileRepository.deleteAll();
        versionRepository.deleteAll();
        recordRepository.deleteAll();

        ReportRecord record = new ReportRecord();
        record.setReportType(ReportModels.DAILY);
        record.setBizDate(LocalDate.of(2026, 11, 25));
        record.setScopeKey("ds:demo:user");
        record.setUpdatedAt(LocalDateTime.now());
        record = recordRepository.save(record);

        ReportVersion version = new ReportVersion();
        version.setRecordId(record.getId());
        version.setJobId(1L);
        version.setRunId("run-file-1");
        version.setSnapshotId("snap-file-1");
        version.setVersionNo(1);
        version.setMode(ReportModels.MODE_BASIC);
        version.setStatus("PUBLISHED");
        version.setValidationStatus("PASSED");
        version.setPublishedAt(LocalDateTime.now());
        version.setCreatedAt(LocalDateTime.now());
        versionId = versionRepository.save(version).getId();
    }

    @Test
    void allowsOnlyOneFileTaskPerVersionAndType() {
        fileRepository.save(file("PENDING"));
        assertThrows(DataIntegrityViolationException.class, () -> fileRepository.save(file("PENDING")));
        assertEquals(1L, fileRepository.count());
    }

    @Test
    void claimIsExclusiveAndWritesExecutionToken() {
        ReportFile file = fileRepository.save(file("PENDING"));
        LocalDateTime now = LocalDateTime.now();

        assertEquals(1, fileRepository.claim(file.getId(), "token-a", now.plusMinutes(5), now));
        assertEquals(0, fileRepository.claim(file.getId(), "token-b", now.plusMinutes(5), now),
                "同一时刻只能有一个执行者");

        ReportFile claimed = fileRepository.findById(file.getId()).orElseThrow();
        assertEquals(ReportFile.RUNNING, claimed.getState());
        assertEquals("token-a", claimed.getExecutionToken());
        assertEquals(1, claimed.getAttempts());
        assertEquals(file.getMaxAttempts(), claimed.getMaxAttempts());
    }

    @Test
    void staleExecutorCannotWriteReady() {
        ReportFile file = fileRepository.save(file("PENDING"));
        LocalDateTime now = LocalDateTime.now();
        fileRepository.claim(file.getId(), "token-a", now.plusMinutes(5), now);

        // 租约过期 → B 接管
        ReportFile claimed = fileRepository.findById(file.getId()).orElseThrow();
        claimed.setLeaseUntil(now.minusSeconds(1));
        fileRepository.save(claimed);
        assertEquals(1, fileRepository.claim(file.getId(), "token-b", now.plusMinutes(5), now));

        // A 迟到的 READY：token 不匹配，0 行，不能覆盖 B 的结果
        assertEquals(0, fileRepository.markReady(file.getId(), "token-a", "reports/1/PDF/attempt-1/aa.pdf",
                100, "aa", 1, now));
        // 未 HEAD 核验通过前（也就是没写 object_key 之前）库里没有 READY
        assertEquals(ReportFile.RUNNING, fileRepository.findById(file.getId()).orElseThrow().getState());

        assertEquals(1, fileRepository.markReady(file.getId(), "token-b", "reports/1/PDF/attempt-1/bb.pdf",
                200, "bb", 2, now));
        ReportFile ready = fileRepository.findById(file.getId()).orElseThrow();
        assertEquals(ReportFile.READY, ready.getState());
        assertEquals("reports/1/PDF/attempt-1/bb.pdf", ready.getObjectKey());
        assertEquals(200L, ready.getSizeBytes());
        assertNull(ready.getExecutionToken());
        assertNull(ready.getLeaseUntil());
    }

    @Test
    void readyIsTerminalAndCannotBeReopened() {
        ReportFile file = fileRepository.save(file("PENDING"));
        LocalDateTime now = LocalDateTime.now();
        fileRepository.claim(file.getId(), "token-a", now.plusMinutes(5), now);
        assertEquals(1, fileRepository.markReady(file.getId(), "token-a", "reports/1/PDF/attempt-1/cc.pdf",
                300, "cc", 1, now));

        assertEquals(0, fileRepository.claim(file.getId(), "token-b", now.plusMinutes(5), now));
        assertEquals(0, fileRepository.requeue(file.getId(), "ops", "人工重建", now),
                "READY 不允许人工重建：同一版本不覆盖旧文件");
    }

    @Test
    void uploadFailureBacksOffThenRetries() {
        ReportFile file = fileRepository.save(file("PENDING"));
        LocalDateTime now = LocalDateTime.now();
        fileRepository.claim(file.getId(), "token-a", now.plusMinutes(5), now);

        LocalDateTime next = now.plusSeconds(30);
        assertEquals(1, fileRepository.markRetryWait(file.getId(), "token-a", "OSS_UPLOAD_FAILED",
                "连接超时", next, now));
        ReportFile waiting = fileRepository.findById(file.getId()).orElseThrow();
        assertEquals(ReportFile.RETRY_WAIT, waiting.getState());
        assertEquals("OSS_UPLOAD_FAILED", waiting.getErrorCode());
        assertEquals("连接超时", waiting.getFailReason());

        // 未到退避时间不能领取
        assertEquals(0, fileRepository.claim(file.getId(), "token-b", now.plusMinutes(5), now));
        // 到点可以领取，且失败原因被清空
        assertEquals(1, fileRepository.claim(file.getId(), "token-b", now.plusMinutes(5), next.plusSeconds(1)));
        ReportFile retried = fileRepository.findById(file.getId()).orElseThrow();
        assertEquals(ReportFile.RUNNING, retried.getState());
        assertEquals(2, retried.getAttempts());
        assertNull(retried.getFailReason());
    }

    @Test
    void failedTaskRequiresManualRequeue() {
        ReportFile file = fileRepository.save(file("PENDING"));
        LocalDateTime now = LocalDateTime.now();
        fileRepository.claim(file.getId(), "token-a", now.plusMinutes(5), now);
        assertEquals(1, fileRepository.markFailed(file.getId(), "token-a", "RENDER_FAILED",
                "字体缺失", now));

        assertEquals(0, fileRepository.claim(file.getId(), "token-b", now.plusMinutes(5), now));
        assertEquals(1, fileRepository.requeue(file.getId(), "ops-1", "补齐字体后重建", now));
        ReportFile requeued = fileRepository.findById(file.getId()).orElseThrow();
        assertEquals(ReportFile.PENDING, requeued.getState());
        assertEquals(0, requeued.getAttempts());
        assertEquals("ops-1", requeued.getOperator());
        assertEquals("补齐字体后重建", requeued.getReason());
    }

    @Test
    void dueQueryPicksPendingAndExpiredRunningOnly() {
        // 一行文件任务对应一个版本（唯一键），所以这里造三个已发布版本
        ReportFile pending = fileRepository.save(file("PENDING"));
        ReportFile running = fileRepository.save(fileFor(anotherVersion(), "PENDING"));
        ReportFile ready = fileRepository.save(fileFor(anotherVersion(), "PENDING"));
        LocalDateTime now = LocalDateTime.now();

        fileRepository.claim(running.getId(), "token-r", now.plusMinutes(5), now);
        fileRepository.claim(ready.getId(), "token-d", now.plusMinutes(5), now);
        fileRepository.markReady(ready.getId(), "token-d", "reports/1/PDF/attempt-1/dd.pdf", 1, "dd", 1, now);

        var due = fileRepository.findDueIds(now, org.springframework.data.domain.PageRequest.of(0, 10));
        assertTrue(due.contains(pending.getId()));
        assertTrue(!due.contains(running.getId()), "租约未过期的 RUNNING 不该被领取");
        assertTrue(!due.contains(ready.getId()));

        // 进程崩溃：租约过期后可以被接手
        ReportFile crashed = fileRepository.findById(running.getId()).orElseThrow();
        crashed.setLeaseUntil(now.minusMinutes(1));
        fileRepository.save(crashed);
        assertTrue(fileRepository.findDueIds(now, org.springframework.data.domain.PageRequest.of(0, 10))
                .contains(running.getId()));
        assertNotNull(versionRepository.findById(versionId).orElse(null));
    }

    private Long anotherVersion() {
        ReportRecord record = recordRepository.findAll().get(0);
        ReportVersion version = new ReportVersion();
        version.setRecordId(record.getId());
        version.setJobId(1L);
        version.setRunId("run-file-" + System.nanoTime());
        version.setSnapshotId("snap-file-" + System.nanoTime());
        version.setVersionNo((int) versionRepository.count() + 1);
        version.setMode(ReportModels.MODE_BASIC);
        version.setStatus("PUBLISHED");
        version.setValidationStatus("PASSED");
        version.setPublishedAt(LocalDateTime.now());
        version.setCreatedAt(LocalDateTime.now());
        return versionRepository.save(version).getId();
    }

    private ReportFile file(String state) {
        return fileFor(versionId, state);
    }

    private ReportFile fileFor(Long version, String state) {
        ReportFile file = new ReportFile();
        file.setReportVersionId(version);
        file.setFileType(ReportFile.PDF);
        file.setState(state);
        file.setAttempts(0);
        file.setMaxAttempts(3);
        file.setNextAttemptAt(LocalDateTime.now());
        file.setCreatedAt(LocalDateTime.now());
        file.setUpdatedAt(LocalDateTime.now());
        return file;
    }
}