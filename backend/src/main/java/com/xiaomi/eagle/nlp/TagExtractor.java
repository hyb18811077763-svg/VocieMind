package com.xiaomi.eagle.nlp;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 标签抽取（四级）。
 *
 * <p>命中三级标签的关键词后向上补齐一级 / 二级；情感极性由关键词本身的正负向决定，
 * 生成的四级标签 = 三级标签 + 「正向评价」/「负向评价」。
 */
@Component
public class TagExtractor {

    /** 抽取结果：三级定义 + 极性。 */
    public record Hit(TagTaxonomy.L3Def def, boolean positive) {
    }

    public List<Hit> extract(String content) {
        List<Hit> hits = new ArrayList<>();
        if (content == null || content.isBlank()) {
            return hits;
        }
        String text = content.trim();
        for (TagTaxonomy.L3Def def : TagTaxonomy.DEFS) {
            boolean positive = false;
            boolean negative = false;
            for (String w : def.positiveWords()) {
                if (text.contains(w)) {
                    positive = true;
                    break;
                }
            }
            for (String w : def.negativeWords()) {
                if (text.contains(w)) {
                    negative = true;
                    break;
                }
            }
            if (positive && !negative) {
                hits.add(new Hit(def, true));
            } else if (negative && !positive) {
                hits.add(new Hit(def, false));
            } else if (positive && negative) {
                hits.add(new Hit(def, false));
            }
        }
        return hits;
    }

    /** 命中的关键词（用于聚焦点展示）。 */
    public Set<String> matchedKeywords(String content, TagTaxonomy.L3Def def) {
        Set<String> set = new LinkedHashSet<>();
        if (content == null) {
            return set;
        }
        for (String w : def.positiveWords()) {
            if (content.contains(w)) {
                set.add(w);
            }
        }
        for (String w : def.negativeWords()) {
            if (content.contains(w)) {
                set.add(w);
            }
        }
        return set;
    }
}
