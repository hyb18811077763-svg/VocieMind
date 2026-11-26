package com.xiaomi.eagle.service;

import java.time.LocalDateTime;

/**
 * 原始评论 —— 爬虫抓回来的「还没有情感、没有标准机型、没有标签」的原料。
 *
 * <p>对应原架构里「原始 HTML / JSON → 落原始库」之后的形态。
 *
 * @param sentiment 情感标注（"好评" / "中评" / "差评"）。为 null 时由整句情感分析模型推断；
 *                  用于外部数据集自带情感标签的场景（如带 label 列的评论语料）。
 */
public record RawComment(String platformCommentId,
                          String content,
                          Integer score,
                          LocalDateTime publishTime,
                          Boolean appended,
                          String sentiment) {

    /** 便捷构造：不带情感标注，走模型推断。 */
    public static RawComment of(String platformCommentId, String content, Integer score,
                                LocalDateTime publishTime, Boolean appended) {
        return new RawComment(platformCommentId, content, score, publishTime, appended, null);
    }
}
