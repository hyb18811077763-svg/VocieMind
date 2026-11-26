package com.xiaomi.eagle.nlp;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 百度初判之后的任务级门禁：什么算通过、什么必须转复核。
 *
 * <p><b>情感与标签是两个独立结论</b>，这是本类的核心约束：
 * <ul>
 *   <li>情感：有可信负面就保留负面。标签抽不出来只是「不知道槽点在哪」，不是「没有负面」；</li>
 *   <li>标签：只有明确「无标签」才算标签确认（中性/正面且百度零观点的明确无槽点），
 *       空返回、只抽到部分观点、观点缺原文证据、标签不在标签树、情感与观点极性相反，
 *       一律记「待核验」，绝不写成 NEUTRAL_NO_OPINION；</li>
 *   <li>技术故障（超时/5xx/认证失败）与语义不确定分开：前者不送语义复核，走重试或失败，
 *       否则会把「调用不通」写成「内容无观点」。</li>
 * </ul>
 *
 * <p>复核只送不确定项：LOW_CONFIDENCE / TAG_UNCERTAIN / 情感与标签冲突。阈值与原因分别记录在
 * {@link Decision} 上（{@code confidenceThreshold} + {@code reason}），不靠调阈值掩盖问题。
 */
@Service
public class NlpGateService {

    /** 任务级结论：可以自动发布。 */
    public static final String PASS = "PASS";
    /** 任务级结论：必须复核（语义不确定）。 */
    public static final String REVIEW = "REVIEW";
    /** 任务级结论：技术故障，不送语义复核，按重试/失败处理。 */
    public static final String TECHNICAL_FAILURE = "TECHNICAL_FAILURE";

    public static final String SENTIMENT_POSITIVE = "CONFIRMED_POSITIVE";
    public static final String SENTIMENT_NEGATIVE = "CONFIRMED_NEGATIVE";
    public static final String SENTIMENT_NEUTRAL = "CONFIRMED_NEUTRAL";
    public static final String SENTIMENT_UNCERTAIN = "SENTIMENT_UNCERTAIN";
    public static final String SENTIMENT_INVALID = "SENTIMENT_INVALID";
    public static final String SENTIMENT_MISSING = "NO_JUDGEMENT";
    public static final String SENTIMENT_TECHNICAL = "TECHNICAL_FAILURE";

    public static final String TAG_TAGGED = "TAGGED";
    public static final String TAG_NONE = "NO_TAG_CONFIRMED";
    public static final String TAG_UNCERTAIN = "TAG_UNCERTAIN";
    public static final String TAG_TECHNICAL = "TECHNICAL_FAILURE";

    /**
     * 门禁结论。
     *
     * @param status              PASS / REVIEW / TECHNICAL_FAILURE
     * @param reason              原因代码（PASS 且带标签时为 null）
     * @param tags                已落标签树的三级标签
     * @param sentimentVerdict    情感结论，与标签结论无关
     * @param tagVerdict          标签结论：TAGGED / NO_TAG_CONFIRMED / TAG_UNCERTAIN / TECHNICAL_FAILURE
     * @param confidenceThreshold 本次判定实际使用的置信度阈值（记录用，便于事后对账）
     */
    public record Decision(String status, String reason, List<String> tags,
                           String sentimentVerdict, String tagVerdict, double confidenceThreshold) {

        public boolean pass() {
            return PASS.equals(status);
        }

        public boolean technical() {
            return TECHNICAL_FAILURE.equals(status);
        }
    }

    private final NlpProperties properties;
    private final Set<String> taxonomy = new LinkedHashSet<>();

    public NlpGateService(NlpProperties properties) {
        this.properties = properties;
        for (TagTaxonomy.L3Def def : TagTaxonomy.DEFS) {
            taxonomy.add(def.l3());
        }
    }

    public Set<String> taxonomyTags() {
        return taxonomy;
    }

    public Decision decide(BaiduNlpPort.BaiduJudgement judgement) {
        double threshold = properties.getMinConfidence();
        if (judgement == null) {
            return new Decision(REVIEW, "NO_JUDGEMENT", List.of(),
                    SENTIMENT_MISSING, TAG_UNCERTAIN, threshold);
        }
        if (judgement.sentiment() < -1 || judgement.sentiment() > 1) {
            return new Decision(REVIEW, "SENTIMENT_INVALID", List.of(),
                    SENTIMENT_INVALID, TAG_UNCERTAIN, threshold);
        }
        // 置信度不足：情感与标签都不足以下结论，但不改写情感，只是不自动发布
        if (judgement.confidence() < threshold) {
            return new Decision(REVIEW, "LOW_CONFIDENCE", List.of(),
                    SENTIMENT_UNCERTAIN, TAG_UNCERTAIN, threshold);
        }

        String sentiment = sentimentVerdictOf(judgement.sentiment());
        List<BaiduNlpPort.Opinion> named = new ArrayList<>();
        int blankTag = 0;
        if (judgement.opinions() != null) {
            for (BaiduNlpPort.Opinion opinion : judgement.opinions()) {
                // 标签为空的条目等于「百度没抽到观点」，不是一条可用观点
                if (opinion == null || opinion.tag() == null || opinion.tag().isBlank()) {
                    blankTag++;
                    continue;
                }
                named.add(opinion);
            }
        }

        if (named.isEmpty()) {
            // 明确的「无观点」只有中性/正面成立：负面却抽不到槽点是标签待核验，
            // 情感仍然是负面——这里绝不能返回 NEUTRAL_NO_OPINION。
            if (SENTIMENT_NEGATIVE.equals(sentiment)) {
                return new Decision(REVIEW, "TAG_UNCERTAIN", List.of(),
                        sentiment, TAG_UNCERTAIN, threshold);
            }
            return new Decision(PASS,
                    SENTIMENT_NEUTRAL.equals(sentiment) ? "NEUTRAL_NO_OPINION" : null,
                    List.of(), sentiment, TAG_NONE, threshold);
        }

        // 观点非空但缺原文证据 = 标签没证据，待核验，情感不退让
        for (BaiduNlpPort.Opinion opinion : named) {
            if (opinion.evidence() == null || opinion.evidence().isBlank()) {
                return new Decision(REVIEW, "OPINION_NO_EVIDENCE", List.of(),
                        sentiment, TAG_UNCERTAIN, threshold);
            }
        }

        // 只抽到部分观点（还有空标签条目）又判成负面：抱怨没被抽全 → 标签待核验
        if (blankTag > 0 && SENTIMENT_NEGATIVE.equals(sentiment)) {
            return new Decision(REVIEW, "OPINION_PARTIAL", List.of(),
                    sentiment, TAG_UNCERTAIN, threshold);
        }

        List<String> tags = new ArrayList<>();
        List<String> polarities = new ArrayList<>();
        for (BaiduNlpPort.Opinion opinion : named) {
            String mapped = map(opinion.tag());
            if (mapped == null) {
                return new Decision(REVIEW, "TAG_UNMAPPED", List.of(),
                        sentiment, TAG_UNCERTAIN, threshold);
            }
            if (!tags.contains(mapped)) {
                tags.add(mapped);
            }
            polarities.add(polarity(opinion.polarity()));
        }
        if (conflicts(sentiment, polarities)) {
            // 情感与标签互相打脸：可能是标签抽错，也可能是情感判错，只有复核能定
            return new Decision(REVIEW, "TAG_SENTIMENT_CONFLICT", tags,
                    sentiment, TAG_UNCERTAIN, threshold);
        }
        return new Decision(PASS, null, tags, sentiment, TAG_TAGGED, threshold);
    }

    /**
     * 技术故障结论：超时 / 5xx / 认证失败不送语义复核，改为重试或失败。
     * 这样「调不通」不会被写成「无观点」，也不会被写成「中性」。
     */
    public Decision technicalFailure(BaiduNlpPort.Technical failure) {
        String kind = failure == null ? BaiduNlpPort.Technical.UNKNOWN : failure.kind();
        return new Decision(TECHNICAL_FAILURE, "BAIDU_TECHNICAL_" + kind, List.of(),
                SENTIMENT_TECHNICAL, TAG_TECHNICAL, properties.getMinConfidence());
    }

    private static String sentimentVerdictOf(int sentiment) {
        if (sentiment < 0) {
            return SENTIMENT_NEGATIVE;
        }
        return sentiment > 0 ? SENTIMENT_POSITIVE : SENTIMENT_NEUTRAL;
    }

    /** 百度观点极性：0/negative 负向，1/neutral 中性，2/positive 正向；不认识的一律当未知。 */
    private static String polarity(String raw) {
        if (raw == null) {
            return "UNKNOWN";
        }
        String p = raw.trim().toLowerCase(Locale.ROOT);
        return switch (p) {
            case "0", "-1", "neg", "negative" -> "NEGATIVE";
            case "1", "neu", "neutral" -> "NEUTRAL";
            case "2", "pos", "positive" -> "POSITIVE";
            default -> "UNKNOWN";
        };
    }

    /** 只在极性明确相反时判冲突；未知极性不制造复核项。 */
    private static boolean conflicts(String sentiment, List<String> polarities) {
        boolean positive = polarities.contains("POSITIVE");
        boolean negative = polarities.contains("NEGATIVE");
        if (SENTIMENT_NEGATIVE.equals(sentiment)) {
            return positive && !negative;
        }
        if (SENTIMENT_POSITIVE.equals(sentiment)) {
            return negative && !positive;
        }
        return false;
    }

    /** 只在标签树里找，不做同义词猜测：映射不到就是复核项，不是随便归到某一类。 */
    private String map(String tag) {
        if (tag == null || tag.isBlank()) {
            return null;
        }
        String t = tag.trim();
        if (taxonomy.contains(t)) {
            return t;
        }
        for (String candidate : taxonomy) {
            if (candidate.contains(t) || t.contains(candidate)) {
                return candidate;
            }
        }
        return null;
    }
}
