package com.xiaomi.eagle.test.nlp;

import com.xiaomi.eagle.nlp.BaiduNlpPort;
import com.xiaomi.eagle.nlp.DeepSeekReviewService;
import com.xiaomi.eagle.nlp.NlpDispatchService;
import com.xiaomi.eagle.nlp.NlpGateService;
import com.xiaomi.eagle.nlp.NlpProperties;
import com.xiaomi.eagle.nlp.NlpPublishService;
import com.xiaomi.eagle.nlp.NlpReviewDoc;
import com.xiaomi.eagle.nlp.NlpTask;
import com.xiaomi.eagle.nlp.NlpTaskRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 调度层的门禁接线：情感/标签两个结论要分别落库，复核只送不确定项，技术故障不送复核。
 *
 * <p>百度用注入的假端口，不发真实请求；DeepSeek / 发布均为 mock，
 * 断言的是「任务往哪走、库里记了什么」，不是外部服务行为。
 */
class NlpGateSplitDispatchTest {

    private NlpProperties properties;
    private NlpGateService gate;
    private NlpTaskRepository repository;
    private DeepSeekReviewService review;
    private NlpPublishService publish;
    private ObjectProvider<BaiduNlpPort> baiduProvider;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        properties = new NlpProperties();
        properties.setMinConfidence(0.75);
        gate = new NlpGateService(properties);
        repository = mock(NlpTaskRepository.class);
        review = mock(DeepSeekReviewService.class);
        publish = mock(NlpPublishService.class);
        baiduProvider = mock(ObjectProvider.class);

        when(repository.save(any(NlpTask.class))).thenAnswer(inv -> inv.getArgument(0));
        when(repository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));
        NlpReviewDoc doc = new NlpReviewDoc();
        doc.setStatus("NEED_HUMAN");
        when(review.review(any(NlpTask.class))).thenReturn(doc);
    }

    private NlpTask task() {
        NlpTask task = new NlpTask();
        task.setTaskKey("tk-neg");
        task.setGovVersion(12);
        task.setSource("HTTP");
        task.setSourceCommentId("c-neg");
        task.setSku("7002");
        task.setSourceKind("PROD");
        task.setContent("用了三天就花屏，客服还不回");
        task.setStatus(NlpTask.PENDING);
        return task;
    }

    private void withPort(BaiduNlpPort port) {
        when(baiduProvider.getIfAvailable()).thenReturn(port);
    }

    private static BaiduNlpPort portReturning(BaiduNlpPort.BaiduJudgement judgement) {
        return new BaiduNlpPort() {
            @Override
            public boolean configured() {
                return true;
            }

            @Override
            public BaiduJudgement analyze(String content) {
                return judgement;
            }
        };
    }

    private static BaiduNlpPort portFailing(RuntimeException failure) {
        return new BaiduNlpPort() {
            @Override
            public boolean configured() {
                return true;
            }

            @Override
            public BaiduJudgement analyze(String content) {
                throw failure;
            }
        };
    }

    @Test
    @DisplayName("差评 + 观点空：进复核，库里情感负面、标签待核验，绝不发布")
    void negativeWithoutOpinionsIsReviewedNotPublished() {
        withPort(portReturning(new BaiduNlpPort.BaiduJudgement(-1, "差评", 0.9997, List.of(), "{}")));
        when(repository.findByStatusInOrderByIdAsc(any(), any())).thenReturn(List.of(task()));
        NlpDispatchService service = new NlpDispatchService(properties, repository, gate, review, publish, baiduProvider);

        Map<String, Integer> stats = service.process();

        verify(publish, never()).publish(any(NlpTask.class));
        verify(review).review(any(NlpTask.class));
        assertEquals(1, stats.get("NEED_HUMAN"));
    }

    @Test
    @DisplayName("差评 + 观点空：落库字段是「情感负面 / 标签待核验 / 原因 TAG_UNCERTAIN」")
    void negativeWithoutOpinionsRecordsSplitVerdicts() {
        NlpTask task = task();
        withPort(portReturning(new BaiduNlpPort.BaiduJudgement(-1, "差评", 0.9997, List.of(), "{}")));
        when(repository.findByStatusInOrderByIdAsc(any(), any())).thenReturn(List.of(task));
        NlpDispatchService service = new NlpDispatchService(properties, repository, gate, review, publish, baiduProvider);

        service.process();

        assertEquals(NlpTask.REVIEWING, task.getStatus());
        assertEquals("TAG_UNCERTAIN", task.getGateReason());
        assertEquals(NlpGateService.SENTIMENT_NEGATIVE, task.getGateSentiment());
        assertEquals(NlpGateService.TAG_UNCERTAIN, task.getGateTag());
        assertEquals(0.75, task.getGateThreshold(), 1e-9);
        assertEquals("差评", task.getBaiduSentiment(), "已确认的负面不能被改写");
        assertNull(task.getTags());
        assertNotEquals("NEUTRAL_NO_OPINION", task.getGateReason());
    }

    @Test
    @DisplayName("百度超时：记技术故障并重试，不进语义复核、不发布")
    void timeoutRetriesAsTechnicalFailure() {
        NlpTask task = task();
        withPort(portFailing(new BaiduNlpPort.Technical("百度 NLP 调用失败", new SocketTimeoutException("Read timed out"))));
        when(repository.findByStatusInOrderByIdAsc(any(), any())).thenReturn(List.of(task));
        NlpDispatchService service = new NlpDispatchService(properties, repository, gate, review, publish, baiduProvider);

        Map<String, Integer> stats = service.process();

        assertEquals(1, stats.get("BAIDU_TECHNICAL_TIMEOUT"));
        assertEquals(NlpTask.PENDING, task.getStatus(), "技术故障只重试，不留在复核");
        assertEquals(1, task.getAttempts());
        assertEquals(NlpGateService.TECHNICAL_FAILURE, task.getGateSentiment());
        assertEquals(NlpGateService.TECHNICAL_FAILURE, task.getGateTag());
        assertNull(task.getBaiduSentiment(), "调不通不能凭空写情感");
        verify(review, never()).review(any(NlpTask.class));
        verify(publish, never()).publish(any(NlpTask.class));
    }

    @Test
    @DisplayName("WAITING_BAIDU 恢复：只重排队当前治理版本，旧版本不复活")
    void resumeOnlyRequeuesCurrentVersion() {
        NlpTask stale = task();
        stale.setTaskKey("tk-stale");
        stale.setGovVersion(9);
        stale.setStatus(NlpTask.WAITING_BAIDU);
        stale.setBaiduSkipReason("百度未配置");

        NlpTask current = task();
        current.setTaskKey("tk-cur");
        current.setGovVersion(12);
        current.setStatus(NlpTask.WAITING_BAIDU);
        current.setBaiduSkipReason("百度未配置");

        when(repository.findByStatusOrderByIdAsc(NlpTask.WAITING_BAIDU)).thenReturn(List.of(stale, current));
        when(repository.maxGovVersion()).thenReturn(12);
        NlpDispatchService service = new NlpDispatchService(properties, repository, gate, review, publish, baiduProvider);

        int requeued = service.resumeWaitingBaidu();

        assertEquals(1, requeued);
        assertEquals(NlpTask.WAITING_BAIDU, stale.getStatus(), "旧版本交给 supersede 作废，不在这里复活");
        assertEquals(NlpTask.PENDING, current.getStatus());
        assertNull(current.getBaiduSkipReason(), "恢复后不再挂「未配置」原因");
    }
}
