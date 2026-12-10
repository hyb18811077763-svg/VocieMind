package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.report.ReportController;
import com.xiaomi.eagle.report.ReportJob;
import com.xiaomi.eagle.report.ReportJobRepository;
import com.xiaomi.eagle.report.ReportJobService;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportRunRepository;
import com.xiaomi.eagle.report.OfficialAwareReadinessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 报告范围键验收：外部 scopeKey 必须生效并被校验；未就绪不得进入 RUNNING。
 *
 * <p>真机事故：{@code POST /api/ai/report-jobs {"reportType":"DAILY","scopeKey":"ds:美妆:official"}}
 * 落库成了 {@code ds:-:user}，就绪检查于是去查本地导入批次，永远卡在 IMPORT_BATCH。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:reportscope;DB_CLOSE_DELAY=-1",
        "eagle.seed.enabled=false",
        "eagle.beauty-demo.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "eagle.report.scheduler-enabled=false",
        "eagle.report.tick-ms=600000",
        "eagle.report.min-sample=2",
        "eagle.report.max-wait-seconds=600",
        "eagle.ai.api-key=",
        "eagle.ai.migrated-chat.enabled=false"})
@AutoConfigureMockMvc
class ReportScopeKeyTest {

    private static final LocalDate BIZ_DATE = LocalDate.of(2026, 11, 25);
    private static final String OFFICIAL = "ds:美妆:official";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ReportJobService jobService;
    @Autowired
    ReportJobRepository jobRepository;
    @Autowired
    ReportRunRepository runRepository;

    /** 就绪判定换成可控桩：本类关心的是「范围键」与「RUNNING 的时机」，不是真实数据水位。 */
    @MockitoBean
    OfficialAwareReadinessService readiness;

    @BeforeEach
    void clean() {
        runRepository.deleteAll();
        jobRepository.deleteAll();
    }

    @Test
    void submittedScopeKeyIsKeptInsteadOfRewrittenToUserDataset() {
        when(readiness.check(any())).thenReturn(ReportModels.Readiness.waiting("IMPORT_BATCH", "等待数据"));

        ReportModels.ProgressView view = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false, OFFICIAL);

        assertEquals(OFFICIAL, view.getScopeKey());
        ReportJob job = jobRepository.findById(view.getJobId()).orElseThrow();
        assertEquals(OFFICIAL, job.getScopeKey(), "传进来的官方数据集不能被改写");
        assertTrue(job.getScopeJson().contains(OFFICIAL), () -> "scopeJson 必须带官方数据集：" + job.getScopeJson());
    }

    @Test
    void datasetKeyAliasIsAccepted() {
        when(readiness.check(any())).thenReturn(ReportModels.Readiness.waiting("IMPORT_BATCH", "等待数据"));
        ReportController.SubmitRequest aliasOnly = new ReportController.SubmitRequest(null, null, null, false,
                null, "ds:美妆:demo", null, null);

        ReportModels.ProgressView view = jobService.submit(aliasOnly.resolvedType(), aliasOnly.resolvedDate(),
                aliasOnly.sku(), Boolean.TRUE.equals(aliasOnly.refresh()), aliasOnly.resolvedScope());

        assertEquals("ds:美妆:demo", view.getScopeKey(), "datasetKey 是 scopeKey 的别名");
    }

    /** 真机原报文：reportType + period + scopeKey，三者都必须被认。 */
    @Test
    void realWorldPayloadBindsReportTypePeriodAndScopeKey() throws Exception {
        when(readiness.check(any())).thenReturn(ReportModels.Readiness.waiting("IMPORT_BATCH", "等待数据"));
        String body = "{\"reportType\":\"WEEKLY\",\"period\":\"2026-11-25\","
                + "\"scopeKey\":\"ds:美妆:official\"}";

        mockMvc.perform(post("/api/ai/report-jobs").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.scopeKey").value(OFFICIAL))
                .andExpect(jsonPath("$.data.bizDate").value("2026-11-25"));

        ReportJob job = jobRepository.findAll().get(0);
        assertEquals(OFFICIAL, job.getScopeKey());
        assertEquals("2026-11-25", job.getBizDate().toString(), "period 必须被认，否则日报日期会飘");
    }

    @Test
    void illegalScopeKeyOverHttpIs400() throws Exception {
        String body = "{\"reportType\":\"WEEKLY\",\"period\":\"2026-11-25\",\"scopeKey\":\"ds:别家:official\"}";

        mockMvc.perform(post("/api/ai/report-jobs").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        assertEquals(0L, jobRepository.count(), "非法范围不能落任务");
    }

    @Test
    void scopeKeyKeepsSkuDimension() {
        when(readiness.check(any())).thenReturn(ReportModels.Readiness.waiting("IMPORT_BATCH", "等待数据"));

        ReportModels.ProgressView view = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false,
                OFFICIAL + "|sku:7002");

        assertEquals(OFFICIAL + "|sku:7002", view.getScopeKey());
        ReportJob job = jobRepository.findById(view.getJobId()).orElseThrow();
        assertTrue(job.getScopeJson().contains("7002"), () -> "sku 维度必须落库：" + job.getScopeJson());
    }

    @Test
    void arbitraryScopeKeyIsRejected() {
        when(readiness.check(any())).thenReturn(ReportModels.Readiness.waiting("IMPORT_BATCH", "等待数据"));
        long before = jobRepository.count();

        for (String bad : new String[]{"ds:别家:official", "ds:美妆:hack", "美妆:official", "ds:美妆",
                "ds:美妆:official|platform:x", "ds:美妆:official|sku:bad sku"}) {
            BusinessException error = assertThrows(BusinessException.class,
                    () -> jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false, bad),
                    "非法 scopeKey 必须被拒：" + bad);
            assertEquals(400, error.getCode(), "非法范围是参数错误：" + bad);
        }
        assertEquals(before, jobRepository.count(), "被拒的范围不能落任何任务");
    }

    @Test
    void jobDoesNotEnterRunningUntilReadinessIsReady() {
        when(readiness.check(any())).thenReturn(ReportModels.Readiness.waiting("IMPORT_BATCH",
                "数据集 美妆:user 下没有已完成的导入批次"));
        ReportModels.ProgressView view = jobService.submit(ReportModels.DAILY, BIZ_DATE, null, false, OFFICIAL);
        long runsBefore = runRepository.count();

        boolean ran = jobService.runOne(view.getJobId());

        ReportJob waiting = jobRepository.findById(view.getJobId()).orElseThrow();
        assertFalse(ran, "未就绪时不应该算「跑过一轮」");
        assertEquals(ReportModels.WAITING_DATA, waiting.getStatus(), "未就绪只能是 WAITING_DATA，不能是 RUNNING");
        assertEquals("IMPORT_BATCH", waiting.getErrorCode());
        assertEquals(runsBefore, runRepository.count(), "未就绪不能创建执行记录");

        // 就绪后同一任务必须能被领取执行（RUNNING → 后续阶段）。
        // 先让「下一次重试时间」过去：等待态本来就按 check-interval 退避，这里模拟到点。
        ReportJob retry = jobRepository.findById(view.getJobId()).orElseThrow();
        retry.setNextAttemptAt(java.time.LocalDateTime.now().minusSeconds(1));
        jobRepository.save(retry);
        when(readiness.check(any())).thenReturn(ReportModels.Readiness.ready("rv-l6",
                "官方数据集已就绪", false, BIZ_DATE, BIZ_DATE));
        jobService.runOne(view.getJobId());

        ReportJob after = jobRepository.findById(view.getJobId()).orElseThrow();
        // 领取即 RUNNING（attempts 递增），随后可能因为本用例没有数据集而再次回到等待态；
        // 这里要钉的是「READY 才会被领取」，所以以 attempts + 执行记录为准，而不是最终状态。
        assertTrue(after.getAttempts() > waiting.getAttempts(), "就绪后必须真的被领取（attempts 递增）");
        assertTrue(runRepository.count() > runsBefore, "就绪后应创建执行记录（即真的领取并 RUNNING）");
    }
}
