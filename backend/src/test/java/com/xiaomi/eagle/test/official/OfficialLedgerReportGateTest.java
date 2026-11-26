package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.projection.OfficialProjectionStore;
import com.xiaomi.eagle.official.readiness.OfficialReadinessSearchPort;
import com.xiaomi.eagle.official.reconcile.OfficialReconcileAuditStore;
import com.xiaomi.eagle.report.ReportJob;
import com.xiaomi.eagle.report.ReportJobRepository;
import com.xiaomi.eagle.report.ReportJobService;
import com.xiaomi.eagle.report.ReportModels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 报告侧闸门的线上形态：SKU 7002 / 2026-11-01 台账 0 条时，
 * <b>接口</b>回 NOT_READY + LEDGER_MISSING，<b>报告任务</b>实际停在 WAITING_DATA，
 * 且说明里点名 SKU 与日期——不是只断言字段，而是看任务真实状态。
 *
 * <p>真机事故：这件 SKU 在 {@code collect_coverage} 里一行都没有（采集层未跟踪），
 * 旧逻辑却因为「搜索可见 0 条」判 READY / zeroComments=true，发布一份「看起来真零」的报告。
 * 这里把 Mongo 投影、ES 可见、对账审计换成可控桩，采集台账用真实 JPA 实现（H2 空表，
 * 等价于真机 0 行），确保拦截来自台账判定本身，而不是别的基础设施抖动。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:officialledgerreport;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.report.scheduler-enabled=false",
        "eagle.report.tick-ms=600000",
        "eagle.report.min-sample=2",
        "eagle.report.max-wait-seconds=600",
        "eagle.report.max-wait-checks=3",
        "eagle.report.check-interval-seconds=1",
        "eagle.demo.admin-token=tok-123",
        "eagle.demo.write-enabled=true",
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false"})
@AutoConfigureMockMvc
class OfficialLedgerReportGateTest {

    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 11, 1);
    private static final String OFFICIAL = "ds:美妆:official";

    @Autowired
    MockMvc mvc;
    @Autowired
    ReportJobService jobService;
    @Autowired
    ReportJobRepository jobRepository;

    @MockitoBean
    OfficialProjectionStore projectionStore;
    @MockitoBean
    OfficialReadinessSearchPort searchPort;
    @MockitoBean
    OfficialReconcileAuditStore auditStore;

    @BeforeEach
    void stubs() throws Exception {
        jobRepository.deleteAll();
        // 投影计数与 ES 可见都是 0：旧逻辑正是靠这两项判「真零」
        when(projectionStore.countByState(anyString(), any(), any(), any())).thenReturn(Map.of());
        when(searchPort.visibleCount(anyString(), any(), any(), any())).thenReturn(0L);
        when(auditStore.recent(any(), anyInt())).thenReturn(List.of());
    }

    @Test
    @DisplayName("就绪接口：SKU 7002 / 2026-11-01 台账 0 条 → NOT_READY + LEDGER_MISSING，消息点名 SKU 与日期")
    void readinessEndpointBlocksUntrackedSku() throws Exception {
        mvc.perform(get("/api/admin/official/sync/readiness")
                        .header("X-Admin-Token", "tok-123")
                        .param("datasetKey", OFFICIAL)
                        .param("sku", "7002")
                        .param("bizDate", BIZ_DATE.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.state").value("NOT_READY"))
                .andExpect(jsonPath("$.data.zero").value(false))
                .andExpect(jsonPath("$.data.reasons[0].code").value("LEDGER_MISSING"))
                .andExpect(jsonPath("$.data.reasons[0].message", containsString("7002")))
                .andExpect(jsonPath("$.data.reasons[0].message", containsString("2026-11-01")));
    }

    @Test
    @DisplayName("报告任务：同一范围必须停在 WAITING_DATA，errorCode=LEDGER_MISSING，说明含 SKU 与日期")
    void reportJobWaitsForMissingLedger() {
        ReportModels.ProgressView submitted = jobService.submit(ReportModels.DAILY, BIZ_DATE, "7002",
                false, OFFICIAL + "|sku:7002");

        boolean ran = jobService.runOne(submitted.getJobId());

        ReportJob job = jobRepository.findById(submitted.getJobId()).orElseThrow();
        assertFalse(ran, "台账缺失时不能领取执行");
        assertEquals(ReportModels.WAITING_DATA, job.getStatus(), "必须停在 WAITING_DATA，不能 RUNNING 更不能发布");
        assertEquals("LEDGER_MISSING", job.getErrorCode());
        assertTrue(job.getErrorMessage().contains("7002"), job.getErrorMessage());
        assertTrue(job.getErrorMessage().contains("2026-11-01"), job.getErrorMessage());
    }
}
