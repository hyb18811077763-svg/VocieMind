package com.xiaomi.eagle.test.nlp;

import com.xiaomi.eagle.nlp.BaiduNlpPort;
import com.xiaomi.eagle.nlp.DeepSeekReviewService;
import com.xiaomi.eagle.nlp.NlpDispatchService;
import com.xiaomi.eagle.nlp.NlpGateService;
import com.xiaomi.eagle.nlp.NlpProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * NLP 门禁的单元测试（不连百度、不连 DeepSeek，均为构造数据或注入的假端口）。
 *
 * <p>重点防三类回归：
 * 1. 把「不确定」判成「通过」——低置信度/无证据/标签不认识必须进复核；
 * 2. 把「已确认的负面」判成「中性无观点」——情感与标签是两个独立结论，标签缺失不能改情感；
 * 3. 幂等键漏掉治理版本——版本升级后的新结论会被当成重复丢弃。
 */
class NlpGateTest {

    private NlpProperties properties;
    private NlpGateService gate;

    @BeforeEach
    void setUp() {
        properties = new NlpProperties();
        properties.setMinConfidence(0.75);
        gate = new NlpGateService(properties);
    }

    private BaiduNlpPort.BaiduJudgement judgement(int sentiment, double confidence,
                                                 BaiduNlpPort.Opinion... opinions) {
        return new BaiduNlpPort.BaiduJudgement(sentiment, sentiment > 0 ? "好评" : (sentiment < 0 ? "差评" : "中评"),
                confidence, List.of(opinions), "{}");
    }

    /** 注入用的假端口：不发任何真实请求。 */
    private static class FakeBaidu implements BaiduNlpPort {
        private final BaiduJudgement result;
        private final RuntimeException failure;

        FakeBaidu(BaiduJudgement result, RuntimeException failure) {
            this.result = result;
            this.failure = failure;
        }

        @Override
        public boolean configured() {
            return true;
        }

        @Override
        public BaiduJudgement analyze(String content) {
            if (failure != null) {
                throw failure;
            }
            return result;
        }
    }

    @Test
    @DisplayName("低置信度必须进复核，不能当通过")
    void lowConfidenceGoesToReview() {
        NlpGateService.Decision d = gate.decide(judgement(1, 0.4,
                new BaiduNlpPort.Opinion("运行速度", "很流畅", "positive")));
        assertEquals("REVIEW", d.status());
        assertEquals("LOW_CONFIDENCE", d.reason());
        assertEquals(NlpGateService.SENTIMENT_UNCERTAIN, d.sentimentVerdict());
        assertTrue(d.tags().isEmpty(), "低置信度不能带出可发布标签");
    }

    @Test
    @DisplayName("观点没有原文证据进复核")
    void opinionWithoutEvidenceGoesToReview() {
        NlpGateService.Decision d = gate.decide(judgement(-1, 0.9,
                new BaiduNlpPort.Opinion("主板发热", "  ", "negative")));
        assertEquals("REVIEW", d.status());
        assertEquals("OPINION_NO_EVIDENCE", d.reason());
        assertEquals(NlpGateService.SENTIMENT_NEGATIVE, d.sentimentVerdict(),
                "标签没证据不等于情感要退回中性");
        assertEquals(NlpGateService.TAG_UNCERTAIN, d.tagVerdict());
    }

    @Test
    @DisplayName("标签不在标签树里进复核，不硬塞到某一类")
    void unknownTagGoesToReview() {
        NlpGateService.Decision d = gate.decide(judgement(0, 0.9,
                new BaiduNlpPort.Opinion("外星人信号", "有外星人", "neutral")));
        assertEquals("REVIEW", d.status());
        assertEquals("TAG_UNMAPPED", d.reason());
    }

    @Test
    @DisplayName("有效中性可以通过，标签结论是「确认无标签」")
    void neutralWithoutOpinionPasses() {
        NlpGateService.Decision d = gate.decide(judgement(0, 0.95));
        assertEquals("PASS", d.status());
        assertTrue(d.tags().isEmpty());
        assertEquals("NEUTRAL_NO_OPINION", d.reason());
        assertEquals(NlpGateService.SENTIMENT_NEUTRAL, d.sentimentVerdict());
        assertEquals(NlpGateService.TAG_NONE, d.tagVerdict(), "零观点 + 中性 = 明确无槽点");
    }

    @Test
    @DisplayName("标签能落到标签树时通过并带出标准标签")
    void mappedTagPasses() {
        String tag = gate.taxonomyTags().iterator().next();
        NlpGateService.Decision d = gate.decide(judgement(1, 0.92,
                new BaiduNlpPort.Opinion(tag, "原文片段", "positive")));
        assertEquals("PASS", d.status());
        assertEquals(List.of(tag), d.tags());
        assertEquals(NlpGateService.TAG_TAGGED, d.tagVerdict());
    }

    @Test
    @DisplayName("证据为空或越界情感都进复核")
    void invalidSentimentGoesToReview() {
        assertEquals("SENTIMENT_INVALID", gate.decide(judgement(5, 0.99)).reason());
        assertEquals("NO_JUDGEMENT", gate.decide(null).reason());
    }

    @Test
    @DisplayName("幂等键：同输入稳定，治理版本变了就是新任务")
    void taskKeyIncludesGovVersion() {
        String a = NlpDispatchService.taskKey("HTTP", "demo-1", 9);
        String b = NlpDispatchService.taskKey("HTTP", "demo-1", 9);
        String c = NlpDispatchService.taskKey("HTTP", "demo-1", 10);
        assertEquals(a, b);
        assertNotEquals(a, c);
        assertEquals(64, a.length());
    }

    @Test
    @DisplayName("送模型前脱敏手机号与邮箱，普通语义保留")
    void maskRemovesPersonalData() {
        String masked = DeepSeekReviewService.mask("联系我 13812345678 或 a.b@test.com，屏幕偏黄");
        assertFalse(masked.contains("13812345678"));
        assertFalse(masked.contains("a.b@test.com"));
        assertTrue(masked.contains("屏幕偏黄"));
    }

    // ---------------------------------------------------------------- 情感 / 标签拆分

    @Test
    @DisplayName("实测场景：差评 conf=0.9997 且观点为空 → 情感仍是负面，标签待核验（不是中性无观点）")
    void negativeWithEmptyOpinionsKeepsSentiment() {
        NlpGateService.Decision d = gate.decide(judgement(-1, 0.9997));
        assertEquals("REVIEW", d.status(), "标签没证据必须复核，不能直接发布");
        assertEquals("TAG_UNCERTAIN", d.reason());
        assertNotEquals("NEUTRAL_NO_OPINION", d.reason(), "负面评论不能被记成中性无观点");
        assertEquals(NlpGateService.SENTIMENT_NEGATIVE, d.sentimentVerdict());
        assertEquals(NlpGateService.TAG_UNCERTAIN, d.tagVerdict());
        assertTrue(d.tags().isEmpty());
    }

    @Test
    @DisplayName("负面 + 观点全部空标签 = 只抽到空语义 → 待核验，情感不变")
    void negativeWithBlankTagOpinionsStaysNegative() {
        NlpGateService.Decision d = gate.decide(judgement(-1, 0.93,
                new BaiduNlpPort.Opinion("  ", "电池掉电太快", "negative")));
        assertEquals("REVIEW", d.status());
        assertEquals("TAG_UNCERTAIN", d.reason());
        assertEquals(NlpGateService.SENTIMENT_NEGATIVE, d.sentimentVerdict());
    }

    @Test
    @DisplayName("负面 + 只抽到部分观点 → 待核验（抱怨没被抽全）")
    void negativeWithPartialOpinionsGoesToReview() {
        NlpGateService.Decision d = gate.decide(judgement(-1, 0.91,
                new BaiduNlpPort.Opinion("主板发热", "烫手", "negative"),
                new BaiduNlpPort.Opinion("", "客服也不理人", "negative")));
        assertEquals("REVIEW", d.status());
        assertEquals("OPINION_PARTIAL", d.reason());
        assertEquals(NlpGateService.SENTIMENT_NEGATIVE, d.sentimentVerdict());
        assertEquals(NlpGateService.TAG_UNCERTAIN, d.tagVerdict());
    }

    @Test
    @DisplayName("负面 + 有证据有标签的槽点 → 通过，负面与标签都保留")
    void negativeWithMappedComplaintPasses() {
        NlpGateService.Decision d = gate.decide(judgement(-1, 0.97,
                new BaiduNlpPort.Opinion("主板发热", "用一会就烫手", "negative")));
        assertEquals("PASS", d.status());
        assertEquals(List.of("主板发热"), d.tags());
        assertEquals(NlpGateService.SENTIMENT_NEGATIVE, d.sentimentVerdict());
        assertEquals(NlpGateService.TAG_TAGGED, d.tagVerdict());
    }

    @Test
    @DisplayName("正面 + 零观点 = 明确无槽点，可以发布")
    void positiveWithoutOpinionPassesAsNoTag() {
        NlpGateService.Decision d = gate.decide(judgement(1, 0.96));
        assertEquals("PASS", d.status());
        assertEquals(NlpGateService.SENTIMENT_POSITIVE, d.sentimentVerdict());
        assertEquals(NlpGateService.TAG_NONE, d.tagVerdict());
        assertTrue(d.tags().isEmpty());
    }

    @Test
    @DisplayName("情感与标签冲突（差评却只有正向观点）→ 只送复核，情感保持负面")
    void sentimentTagConflictGoesToReview() {
        NlpGateService.Decision d = gate.decide(judgement(-1, 0.95,
                new BaiduNlpPort.Opinion("运行速度", "挺快的", "positive")));
        assertEquals("REVIEW", d.status());
        assertEquals("TAG_SENTIMENT_CONFLICT", d.reason());
        assertEquals(NlpGateService.SENTIMENT_NEGATIVE, d.sentimentVerdict());
        assertEquals(NlpGateService.TAG_UNCERTAIN, d.tagVerdict());
    }

    @Test
    @DisplayName("百度超时（假端口）→ 技术故障，不是语义不确定、不送复核")
    void timeoutIsTechnicalFailureNotSemantic() {
        FakeBaidu fake = new FakeBaidu(null,
                new BaiduNlpPort.Technical("百度 NLP 调用失败", new java.net.SocketTimeoutException("Read timed out")));
        NlpGateService.Decision d = null;
        try {
            fake.analyze("屏幕有划痕");
            fail("假端口应当抛出技术故障");
        } catch (BaiduNlpPort.Technical e) {
            d = gate.technicalFailure(e);
        }
        assertNotNull(d);
        assertEquals(NlpGateService.TECHNICAL_FAILURE, d.status());
        assertEquals("BAIDU_TECHNICAL_TIMEOUT", d.reason());
        assertNotEquals(NlpGateService.TAG_UNCERTAIN, d.tagVerdict());
        assertNotEquals(NlpGateService.SENTIMENT_UNCERTAIN, d.sentimentVerdict());
        assertTrue(d.tags().isEmpty());
    }

    @Test
    @DisplayName("百度 5xx（假端口）→ 技术故障 HTTP_5XX")
    void serverErrorIsTechnicalFailure() {
        FakeBaidu fake = new FakeBaidu(null, new BaiduNlpPort.Technical("百度接口 HTTP 503"));
        try {
            fake.analyze("屏幕有划痕");
            fail("假端口应当抛出技术故障");
        } catch (BaiduNlpPort.Technical e) {
            NlpGateService.Decision d = gate.technicalFailure(e);
            assertEquals("BAIDU_TECHNICAL_HTTP_5XX", d.reason());
            assertEquals(NlpGateService.TECHNICAL_FAILURE, d.status());
        }
    }

    @Test
    @DisplayName("通过阈值默认值不变（0.75），且阈值与原因分别可见")
    void defaultThresholdUnchanged() {
        assertEquals(0.75, new NlpProperties().getMinConfidence(), 1e-9);
        NlpGateService.Decision d = gate.decide(judgement(-1, 0.6));
        assertEquals(0.75, d.confidenceThreshold(), 1e-9, "判定时要记录实际使用的阈值");
        assertEquals("LOW_CONFIDENCE", d.reason(), "阈值没被调低来掩盖问题");
        assertEquals("REVIEW", d.status());
    }
}
