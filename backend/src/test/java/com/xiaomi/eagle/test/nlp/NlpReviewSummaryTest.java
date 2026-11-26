package com.xiaomi.eagle.test.nlp;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.nlp.BaiduNlpPort;
import com.xiaomi.eagle.nlp.NlpController;
import com.xiaomi.eagle.nlp.NlpDispatchService;
import com.xiaomi.eagle.nlp.NlpGateService;
import com.xiaomi.eagle.nlp.NlpProperties;
import com.xiaomi.eagle.nlp.NlpPublishService;
import com.xiaomi.eagle.nlp.NlpReviewDatasetPort;
import com.xiaomi.eagle.nlp.NlpReviewDoc;
import com.xiaomi.eagle.nlp.NlpReviewDocRepository;
import com.xiaomi.eagle.nlp.NlpReviewSummaryService;
import com.xiaomi.eagle.nlp.NlpTask;
import com.xiaomi.eagle.nlp.NlpTaskRepository;
import com.xiaomi.eagle.report.ReportAccessGuard;
import com.xiaomi.eagle.report.ReportRecordRepository;
import com.xiaomi.eagle.report.ReportVersionRepository;
import com.xiaomi.eagle.security.AdminGuard;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.*;

/**
 * 首页「NLP 大模型复核」摘要的验收用例（服务层 + 控制器只读）。
 *
 * <p>覆盖的是口径与权限，不是 SQL 细节：
 * <ul>
 *   <li>低置信任务能查到，taskId / docVersion 与审核页（详情接口）一致；</li>
 *   <li>多版本只出最新版；百度已判定 / 联调占位记录不进列表；</li>
 *   <li>摘要里没有评论原文（连 key 都不存在）；</li>
 *   <li>数据集越权、SKU 越权、身份越权 → 不进列表 / 403；</li>
 *   <li>空列表不是错误；limit 默认 5、上限 20；</li>
 *   <li>查详情不产生任何百度 / DeepSeek 调用，也不写库。</li>
 * </ul>
 */
class NlpReviewSummaryTest {

    private static final String DATASET = "ds:美妆:demo";
    private static final String RAW_COMMENT = "这条差评就是评论原文，摘要接口里绝不能出现";

    private final NlpTaskRepository taskRepository = mock(NlpTaskRepository.class);
    private final NlpReviewDocRepository docRepository = mock(NlpReviewDocRepository.class);

    // ------------------------------------------------------------------ 用例

    @Test
    void lowConfidenceTaskShowsUpAndMatchesReviewPageVersion() {
        NlpTask task = task(11L, "task-11", "comment-11", "7002", "LOW_CONFIDENCE");
        task.setStatus("WAITING_HUMAN");
        stub(List.of(task), List.of(
                doc(101L, "task-11", 1, "DEEPSEEK", "deepseek-chat", LocalDateTime.of(2026, 11, 20, 9, 0)),
                doc(102L, "task-11", 2, "HUMAN", "human", LocalDateTime.of(2026, 11, 21, 10, 30))));

        ReportAccessGuard.Caller caller = caller("alice", "alice=" + DATASET);
        Map<String, Object> summary = service(port(Map.of("comment-11", "京东"))).summary(
                caller, DATASET, null, null, null, null);

        List<Map<String, Object>> items = items(summary);
        assertEquals(1, items.size());
        Map<String, Object> row = items.get(0);
        assertEquals(11L, row.get("taskId"));
        assertEquals(2, row.get("docVersion"), "多版本只出最新版，不能把 v1 的 DeepSeek 结论顶上来");
        assertEquals("HUMAN", row.get("source"));
        assertEquals("LOW_CONFIDENCE", row.get("triggerReason"));
        assertEquals("百度置信度低于阈值", row.get("triggerLabel"));
        assertEquals("7002", row.get("sku"));
        assertEquals("京东", row.get("platform"));
        assertEquals(1, summary.get("total"));
        assertEquals(5, summary.get("limit"));

        // 与审核页（详情接口）对齐：同一个 taskId、同一个最新版本
        when(taskRepository.findById(11L)).thenReturn(java.util.Optional.of(task));
        when(docRepository.findByTaskKeyOrderByDocVersionAsc("task-11")).thenReturn(List.of(
                doc(101L, "task-11", 1, "DEEPSEEK", "deepseek-chat", LocalDateTime.of(2026, 11, 20, 9, 0)),
                doc(102L, "task-11", 2, "HUMAN", "human", LocalDateTime.of(2026, 11, 21, 10, 30))));
        NlpController controller = controller(service(port(Map.of("comment-11", "京东"))),
                mockProvider(), mock(NlpDispatchService.class));
        Map<String, Object> detail = controller.detail(11L, headers("alice"), DATASET, null).getData();
        assertEquals(row.get("taskId"), detail.get("id"));
        List<Map<String, Object>> docs = docs(detail);
        assertEquals(2, docs.get(docs.size() - 1).get("version"));
        assertEquals(row.get("docVersion"), docs.get(docs.size() - 1).get("version"));
    }

    @Test
    void summaryNeverCarriesCommentContent() {
        NlpTask task = task(12L, "task-12", "comment-12", "7002", "BAIDU_TECHNICAL_TIMEOUT");
        stub(List.of(task), List.of(doc(201L, "task-12", 1, "DEEPSEEK", "deepseek-chat",
                LocalDateTime.now(), "BAIDU_TECHNICAL_TIMEOUT")));
        Map<String, Object> summary = service(port(Map.of("comment-12", "天猫"))).summary(
                caller("alice", "alice=" + DATASET), DATASET, null, null, null, null);

        Map<String, Object> row = items(summary).get(0);
        assertFalse(row.containsKey("content"), "摘要不得带评论原文");
        assertFalse(row.containsKey("docJson"), "摘要不得带复核文档全文");
        assertFalse(row.containsKey("baiduOpinions"));
        String rendered = String.valueOf(summary);
        assertFalse(rendered.contains(RAW_COMMENT), "摘要响应里出现了评论原文：" + rendered);
        assertEquals("百度技术超时", row.get("triggerLabel"));
    }

    @Test
    void baiduAlreadyDecidedAndPlaceholderRecordsAreNotListed() {
        // k1：真实走 DeepSeek 的复核
        NlpTask reviewed = task(21L, "task-21", "comment-21", "7002", "TAG_UNCERTAIN");
        // k2：百度明确判定通过（没有复核文档）
        NlpTask passed = task(22L, "task-22", "comment-22", "7002", null);
        passed.setStatus("PASSED");
        // k3：DeepSeek 凭证缺失，只落了一张 TEST 占位文档
        NlpTask placeholder = task(23L, "task-23", "comment-23", "7002", "TAG_UNCERTAIN");
        stub(List.of(reviewed, passed, placeholder), List.of(
                doc(301L, "task-21", 1, "DEEPSEEK", "deepseek-chat", LocalDateTime.of(2026, 11, 22, 8, 0)),
                doc(302L, "task-23", 1, "TEST", "none", LocalDateTime.of(2026, 11, 22, 9, 0))));

        Map<String, Object> summary = service(port(Map.of(
                "comment-21", "京东", "comment-22", "京东", "comment-23", "京东"))).summary(
                caller("alice", "alice=" + DATASET), DATASET, null, null, null, null);

        List<Map<String, Object>> items = items(summary);
        assertEquals(1, items.size(), "百度已判定 / 联调占位的记录不能进「大模型复核」列表");
        assertEquals(21L, items.get(0).get("taskId"));
        assertEquals(1, summary.get("total"));
    }

    @Test
    void taskFromAnotherDatasetIsNotListedAndDetailIsForbidden() {
        NlpTask mine = task(31L, "task-31", "comment-31", "7002", "LOW_CONFIDENCE");
        NlpTask other = task(32L, "task-32", "comment-32", "7002", "LOW_CONFIDENCE");
        stub(List.of(mine, other), List.of(
                doc(401L, "task-31", 1, "DEEPSEEK", "deepseek-chat", LocalDateTime.of(2026, 11, 23, 8, 0)),
                doc(402L, "task-32", 1, "DEEPSEEK", "deepseek-chat", LocalDateTime.of(2026, 11, 23, 9, 0))));
        // comment-32 属于别的数据集，端口不会把它算进来
        NlpReviewDatasetPort port = port(Map.of("comment-31", "京东"));
        ReportAccessGuard.Caller caller = caller("alice", "alice=" + DATASET);

        Map<String, Object> summary = service(port).summary(caller, DATASET, null, null, null, null);
        assertEquals(1, items(summary).size());
        assertEquals(31L, items(summary).get(0).get("taskId"));
        assertEquals(1, summary.get("total"), "越权记录连 total 都不能算进去");

        NlpReviewSummaryService svc = service(port);
        BusinessException denied = assertThrows(BusinessException.class,
                () -> svc.requireReadable(caller, other, DATASET, null));
        assertEquals(403, denied.getCode());
    }

    @Test
    void skuOutsideGrantIsFilteredAndDetailIsForbidden() {
        NlpTask allowed = task(41L, "task-41", "comment-41", "7002", "LOW_CONFIDENCE");
        NlpTask denied = task(42L, "task-42", "comment-42", "9601", "LOW_CONFIDENCE");
        stub(List.of(allowed, denied), List.of(
                doc(501L, "task-41", 1, "DEEPSEEK", "deepseek-chat", LocalDateTime.of(2026, 11, 24, 8, 0)),
                doc(502L, "task-42", 1, "DEEPSEEK", "deepseek-chat", LocalDateTime.of(2026, 11, 24, 9, 0))));
        NlpReviewDatasetPort port = port(Map.of("comment-41", "京东", "comment-42", "京东"));
        String grants = "alice=" + DATASET + "|sku:7002;bob=" + DATASET;
        ReportAccessGuard.Caller caller = caller("alice", grants);

        Map<String, Object> summary = service(port, grants).summary(caller, DATASET, null, null, null, null);
        assertEquals(1, items(summary).size());
        assertEquals("7002", items(summary).get(0).get("sku"));

        BusinessException deniedEx = assertThrows(BusinessException.class,
                () -> service(port, grants).requireReadable(caller, denied, DATASET, null));
        assertEquals(403, deniedEx.getCode());
        assertTrue(deniedEx.getMessage().contains("9601"), deniedEx.getMessage());
    }

    @Test
    void unknownIdentityGets403BeforeAnyDataIsRead() {
        ReportAccessGuard guard = guard("alice=" + DATASET, "alice");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> guard.requireRead(headers("mallory"), "查看 NLP 复核摘要"));
        assertEquals(403, ex.getCode());
    }

    @Test
    void limitDefaultsToFiveAndCapsAtTwenty() {
        List<NlpTask> tasks = new ArrayList<>();
        List<NlpReviewDoc> docs = new ArrayList<>();
        Map<String, String> inDataset = new LinkedHashMap<>();
        for (int i = 0; i < 25; i++) {
            NlpTask t = task(600L + i, "task-" + i, "comment-" + i, "7002", "LOW_CONFIDENCE");
            tasks.add(t);
            docs.add(doc(700L + i, "task-" + i, 1, "DEEPSEEK", "deepseek-chat",
                    LocalDateTime.of(2026, 11, 25, 0, 0).plusMinutes(i)));
            inDataset.put("comment-" + i, "京东");
        }
        stub(tasks, docs);
        ReportAccessGuard.Caller caller = caller("alice", "alice=" + DATASET);

        Map<String, Object> defaulted = service(port(inDataset)).summary(
                caller, DATASET, null, null, null, null);
        assertEquals(5, items(defaulted).size(), "默认 5 条");
        assertEquals(25, defaulted.get("total"));
        assertTrue((Boolean) defaulted.get("truncated"));
        assertEquals(624L, items(defaulted).get(0).get("taskId"), "最新一条必须在最前");

        Map<String, Object> capped = service(port(inDataset)).summary(
                caller, DATASET, null, null, null, 100);
        assertEquals(20, items(capped).size(), "上限 20 条");
        assertEquals(20, capped.get("limit"));
    }

    @Test
    void emptyListIsNotAnError() {
        when(docRepository.latestDocs(anyCollection(), any(Pageable.class))).thenReturn(List.of());
        Map<String, Object> summary = service(port(Map.of())).summary(
                caller("alice", "alice=" + DATASET), DATASET, null, null, null, null);
        assertEquals(List.of(), items(summary));
        assertEquals(0, summary.get("total"));
        assertEquals(false, summary.get("truncated"));
        assertNotNull(summary.get("timeBasis"));
        verify(taskRepository, never()).findByTaskKeyIn(anyCollection());
    }

    @Test
    void detailIsReadOnlyAndCallsNoModel() {
        NlpTask task = task(51L, "task-51", "comment-51", "7002", "LOW_CONFIDENCE");
        when(taskRepository.findById(51L)).thenReturn(java.util.Optional.of(task));
        when(docRepository.findByTaskKeyOrderByDocVersionAsc("task-51")).thenReturn(List.of(
                doc(801L, "task-51", 1, "DEEPSEEK", "deepseek-chat", LocalDateTime.of(2026, 11, 25, 8, 0))));
        NlpReviewDatasetPort port = port(Map.of("comment-51", "京东"));
        ObjectProvider<BaiduNlpPort> provider = mockProvider();
        NlpDispatchService dispatch = mock(NlpDispatchService.class);
        NlpController controller = controller(service(port), provider, dispatch);

        Map<String, Object> detail = controller.detail(51L, headers("alice"), DATASET, null).getData();

        assertEquals(51L, detail.get("id"));
        assertEquals(1, docs(detail).size());
        // 只读：不调百度、不派发复核任务、不落库
        verifyNoInteractions(provider);
        verifyNoInteractions(dispatch);
        verify(docRepository, never()).save(any());
        verify(taskRepository, never()).save(any());
    }

    // ------------------------------------------------------------------ 夹具

    /** 真实守卫：身份 + grant 都按生产逻辑走，403 不是靠 mock 出来的。 */
    private static ReportAccessGuard guard(String grants, String users) {
        ReportAccessGuard guard = new ReportAccessGuard(
                mock(ReportVersionRepository.class), mock(ReportRecordRepository.class));
        ReflectionTestUtils.setField(guard, "requireAuth", true);
        ReflectionTestUtils.setField(guard, "allowedUsers", users);
        ReflectionTestUtils.setField(guard, "grantsConfig", grants);
        ReflectionTestUtils.setField(guard, "allowedScopeKeys", "");
        ReflectionTestUtils.setField(guard, "demoEnabled", false);
        return guard;
    }

    private static ReportAccessGuard.Caller caller(String user, String grants) {
        ReportAccessGuard guard = guard(grants, user);
        return guard.requireRead(headers(user), "查看 NLP 复核摘要");
    }

    private static HttpHeaders headers(String user) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User", user);
        return headers;
    }

    private NlpReviewSummaryService service(NlpReviewDatasetPort port) {
        return service(port, "alice=" + DATASET + ";bob=" + DATASET);
    }

    private NlpReviewSummaryService service(NlpReviewDatasetPort port, String grants) {
        return new NlpReviewSummaryService(taskRepository, docRepository, port, guard(grants, "alice,bob"));
    }

    private void stub(List<NlpTask> tasks, List<NlpReviewDoc> docs) {
        when(docRepository.latestDocs(anyCollection(), any(Pageable.class))).thenReturn(docs);
        when(taskRepository.findByTaskKeyIn(anyCollection())).thenReturn(tasks);
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<BaiduNlpPort> mockProvider() {
        return mock(ObjectProvider.class);
    }

    private NlpController controller(NlpReviewSummaryService summaryService,
                                     ObjectProvider<BaiduNlpPort> provider, NlpDispatchService dispatch) {
        return new NlpController(taskRepository, docRepository, dispatch,
                mock(NlpGateService.class), mock(NlpPublishService.class), mock(NlpProperties.class),
                provider, mock(AdminGuard.class), summaryService,
                guard("alice=" + DATASET + ";bob=" + DATASET, "alice,bob"));
    }

    /** 假的数据集归属端口：只认自己声明的评论，便于构造「跨数据集」场景。 */
    private static NlpReviewDatasetPort port(Map<String, String> commentToPlatform) {
        return new NlpReviewDatasetPort() {
            @Override
            public Map<String, String> inDataset(String datasetKey, Collection<String> commentIds) {
                Map<String, String> out = new LinkedHashMap<>();
                if (!DATASET.equals(datasetKey) || commentIds == null) {
                    return out;
                }
                for (String id : commentIds) {
                    if (commentToPlatform.containsKey(id)) {
                        out.put(id, commentToPlatform.get(id));
                    }
                }
                return out;
            }

            @Override
            public String batchDatasetOf(String platformCommentId) {
                return DATASET;
            }
        };
    }

    private static NlpTask task(Long id, String taskKey, String commentId, String sku, String gateReason) {
        NlpTask task = new NlpTask();
        task.setId(id);
        task.setTaskKey(taskKey);
        task.setSourceKind("REAL");
        task.setSource("HTTP");
        task.setSourceCommentId(commentId);
        task.setSku(sku);
        task.setGateReason(gateReason);
        task.setStatus("REVIEWED");
        task.setReviewAt(LocalDateTime.of(2026, 11, 21, 10, 30));
        return task;
    }

    private static NlpReviewDoc doc(Long id, String taskKey, int version, String sourceKind,
                                    String model, LocalDateTime createdAt) {
        return doc(id, taskKey, version, sourceKind, model, createdAt, null);
    }

    private static NlpReviewDoc doc(Long id, String taskKey, int version, String sourceKind,
                                    String model, LocalDateTime createdAt, String triggerReason) {
        NlpReviewDoc doc = new NlpReviewDoc();
        doc.setId(id);
        doc.setTaskKey(taskKey);
        doc.setDocVersion(version);
        doc.setSourceKind(sourceKind);
        doc.setModel(model);
        doc.setStatus("NEED_HUMAN");
        doc.setCreatedAt(createdAt);
        // 复核文档里记的是「当时为什么送 DeepSeek」，摘要必须优先取这份历史值
        String reason = triggerReason != null ? triggerReason : ("TEST".equals(sourceKind) ? "TAG_UNCERTAIN" : "LOW_CONFIDENCE");
        doc.setDocJson("{\"triggerReason\":\"" + reason + "\",\"summary\":\"ok\"}");
        return doc;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> summary) {
        return (List<Map<String, Object>>) summary.get("items");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> docs(Map<String, Object> detail) {
        return (List<Map<String, Object>>) detail.get("docs");
    }
}
