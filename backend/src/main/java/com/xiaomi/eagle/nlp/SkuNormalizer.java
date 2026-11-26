package com.xiaomi.eagle.nlp;

import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * 标准机型归一（长标题 → 标准 SKU）。
 *
 * <p>原项目由 NLP 模型输出标准机型；MVP 用「已知 SKU 白名单 + 最长匹配 + 营销词裁剪」实现相同契约。
 */
@Component
public class SkuNormalizer {

    /** 已知 SKU 白名单，长词优先。 */
    private static final List<String> KNOWN_SKUS = List.of(
            "小米15 Ultra", "小米15 Pro", "小米15",
            "小米14 Ultra", "小米14 Pro", "小米14",
            "小米13 Ultra", "小米13 Pro", "小米13",
            "Redmi K80", "Redmi K70", "Redmi K60", "Redmi Note 13",
            "小米平板7 Pro", "小米平板7", "小米平板6 Pro", "小米平板6",
            "小米电视A55", "小米电视A65", "小米电视S Pro", "小米电视EA",
            "小米笔记本Air 14", "小米笔记本Pro 14",
            "小米手环9", "小米手表S4", "小米 buds 5",
            "小米空气净化器4 Pro", "小米扫地机器人",
            "红米Note 13", "华为 Mate 60 Pro", "华为 Mate 60",
            "vivo X100 Pro", "OPPO Find X7", "iPhone 15 Pro");

    /** 营销词，裁剪标题时剔除。 */
    private static final List<String> MARKETING = Arrays.asList(
            "官方正品", "国行", "现货", "顺丰包邮", "限时特惠", "新品上市", "全国联保",
            "赠品多多", "支持花呗", "分期免息", "以旧换新", "礼盒装", "套餐", "官方旗舰店",
            "徕卡光学镜头", "徕卡", "骁龙", "处理器", "第二代", "5G", "双卡", "全网通",
            "12GB+256GB", "16GB+512GB", "8GB+128GB");

    public String normalize(String title) {
        if (title == null || title.isBlank()) {
            return "未知机型";
        }
        String text = title.trim();
        // 1) 白名单最长匹配
        String best = KNOWN_SKUS.stream()
                .filter(text::contains)
                .max(Comparator.comparingInt(String::length))
                .orElse(null);
        if (best != null) {
            return best;
        }
        // 2) 裁剪营销词后取首个片段
        String cleaned = text;
        for (String m : MARKETING) {
            cleaned = cleaned.replace(m, " ");
        }
        cleaned = cleaned.replaceAll("\\s+", " ").trim();
        int cut = cleaned.indexOf(' ');
        String head = cut > 0 ? cleaned.substring(0, cut) : cleaned;
        if (head.length() > 32) {
            head = head.substring(0, 32);
        }
        return head.isEmpty() ? "未知机型" : head;
    }
}
