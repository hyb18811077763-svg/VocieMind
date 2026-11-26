package com.xiaomi.eagle.nlp;

import com.xiaomi.eagle.common.Constants;
import lombok.Getter;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * 情感识别（韭葱工程 · Java 规则版）。
 *
 * <p>原项目用 ALBERT / 飞桨 / 大模型做训练 + 预测；MVP 用词典 + 否定词翻转实现同样的输入输出契约，
 * 后续把本类替换为「HTTP 调 Python 预测服务」即可，平台侧代码零改动。
 *
 * <p>口语约定：好评约 1、中评 0、差评 -1。
 */
@Component
public class SentimentAnalyzer {

    /** 词条 → 权重。 */
    private static final List<Entry> LEXICON = buildLexicon();

    private record Entry(String word, int weight) {
    }

    /** 否定前缀，命中则翻转极性。 */
    private static final String NEGATIONS = "不没未无别莫勿";

    private static List<Entry> buildLexicon() {
        List<Entry> list = new ArrayList<>();

        // 强正向
        list.addAll(entries(2, "很好", "非常好", "非常棒", "完美", "惊艳", "强烈推荐", "超值", "性价比高",
                "质量好", "无异味", "运行流畅", "丝滑", "无敌", "值得买", "超出预期", "非常满意", "物超所值",
                "做工精致", "质感很好", "省心", "靠谱"));
        // 弱正向
        list.addAll(entries(1, "不错", "满意", "喜欢", "好看", "清晰", "流畅", "实惠", "推荐", "棒", "舒服",
                "正常", "良好", "划算", "方便", "顺手", "高级", "精致", "耐用", "给力", "优秀", "挺好", "不错呀",
                "外观漂亮", "颜值高", "手感好", "响应快", "够用", "稳定"));
        // 中性
        list.addAll(entries(0, "一般", "普通", "还可以", "中规中矩", "凑合", "将就", "平平无奇", "就那样",
                "不好不坏", "一般般"));
        // 弱负向
        list.addAll(entries(-1, "有点小问题", "小问题", "有点", "略", "稍差", "瑕疵", "不够好", "费电",
                "慢", "噪音", "遗憾", "塑料感", "笨重"));
        // 强负向
        list.addAll(entries(-2, "发热", "主板发热", "烫手", "很烫", "闪退", "死机", "崩溃", "卡顿", "退货",
                "投诉", "垃圾", "坏了", "不能用", "报废", "漏电", "掉漆", "暗屏", "绿屏", "失灵", "虚标",
                "欺骗", "维权", "后悔", "差评", "很差", "一言难尽", "忍不了", "劝退", "碎屏", "划痕", "降频",
                "开裂", "不响应", "到不了货"));

        // 长词优先，避免「不错」被拆成「不」+「错」
        list.sort(Comparator.comparingInt((Entry e) -> e.word().length()).reversed());
        return list;
    }

    private static List<Entry> entries(int weight, String... words) {
        return Arrays.stream(words).map(w -> new Entry(w, weight)).toList();
    }

    /** 识别结果。 */
    @Getter
    public static class Result {
        private final int score;
        private final String label;
        private final List<String> hits;

        Result(int score, String label, List<String> hits) {
            this.score = score;
            this.label = label;
            this.hits = hits;
        }
    }

    /**
     * 对评论正文做整句情感判定。
     */
    public Result analyze(String content) {
        if (content == null || content.isBlank()) {
            return new Result(0, Constants.SA_MID, List.of());
        }
        String text = content.trim();
        boolean[] claimed = new boolean[text.length()];
        int score = 0;
        List<String> hits = new ArrayList<>();

        for (Entry entry : LEXICON) {
            String word = entry.word();
            int from = 0;
            while (true) {
                int idx = text.indexOf(word, from);
                if (idx < 0) {
                    break;
                }
                from = idx + 1;
                if (claimed[idx]) {
                    continue;
                }
                boolean overlap = false;
                for (int i = idx; i < idx + word.length(); i++) {
                    if (claimed[i]) {
                        overlap = true;
                        break;
                    }
                }
                if (overlap) {
                    continue;
                }
                int weight = entry.weight();
                // 否定前缀翻转：「不卡顿」→ 正向；「不满意」→ 负向
                int prev = idx - 1;
                while (prev >= 0 && Character.isWhitespace(text.charAt(prev))) {
                    prev--;
                }
                boolean negated = prev >= 0 && NEGATIONS.indexOf(text.charAt(prev)) >= 0;
                if (negated) {
                    weight = weight > 0 ? -1 : (weight < 0 ? 1 : 0);
                }
                if (weight != 0) {
                    score += weight;
                    hits.add(negated ? "不" + word : word);
                }
                for (int i = idx; i < idx + word.length(); i++) {
                    claimed[i] = true;
                }
            }
        }

        String label;
        if (score >= 1) {
            label = Constants.SA_GOOD;
        } else if (score <= -1) {
            label = Constants.SA_BAD;
        } else {
            label = Constants.SA_MID;
        }
        return new Result(score, label, hits);
    }
}
