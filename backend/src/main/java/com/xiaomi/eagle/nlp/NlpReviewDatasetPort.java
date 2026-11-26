package com.xiaomi.eagle.nlp;

import java.util.Collection;
import java.util.Map;

/**
 * NLP 任务 → 数据集归属的唯一判定入口。
 *
 * <p>为什么需要它：{@code nlp_task} 表本身没有 {@code dataset_key} 列（治理结果里没有这个维度），
 * 所以「这条复核记录属于哪个数据集」只能回到评论本身的归属去判定，规则与看板 / 问答 / 导出完全一致：
 * 评论的归属由导入批次 {@code review_import_batch.dataset_key} 决定（新旧两代写法都认），
 * <b>没有批次的种子评论只属于演示数据集</b>。
 *
 * <p>抽成端口而不是直接注入 {@code CommentRepository}：
 * <ul>
 *   <li>首页摘要要能写「数据集越权不进列表」的单测，不必为此把 MySQL 拉起来；</li>
 *   <li>数据集归属的规则只有这一处实现，改口径时不会出现「看板一套、NLP 一套」。</li>
 * </ul>
 */
public interface NlpReviewDatasetPort {

    /**
     * 批量判定：只返回属于 {@code datasetKey} 的评论。
     *
     * @param datasetKey 形如 {@code ds:美妆:demo}（服务端已校验过的数据集键）
     * @param commentIds 候选评论 ID（{@code nlp_task.source_comment_id}）
     * @return 评论 ID → 平台名；评论表没写平台时值为 {@code null}。<b>不在该数据集的评论不出现</b>
     */
    Map<String, String> inDataset(String datasetKey, Collection<String> commentIds);

    /**
     * 评论所属批次的原始数据集键，用于详情接口按任务自身范围复核。
     *
     * <p>返回值可能是历史写法（{@code beauty-demo} / {@code user}）或新写法（{@code ds:美妆:user}），
     * 由调用方归一；评论不存在或没有批次时返回 {@code null}。
     */
    String batchDatasetOf(String platformCommentId);
}
