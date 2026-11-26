package com.xiaomi.eagle.nlp;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface NlpReviewDocRepository extends JpaRepository<NlpReviewDoc, Long> {

    List<NlpReviewDoc> findByTaskKeyOrderByDocVersionAsc(String taskKey);

    Optional<NlpReviewDoc> findFirstByTaskKeyOrderByDocVersionDesc(String taskKey);

    /**
     * 每个任务的最新一版复核文档（按 {@code task_key} 分组取 {@code max(doc_version)}）。
     *
     * <p>首页摘要必须按「任务」而不是按「文档」出数：同一任务 v1 是 DeepSeek、v2 是人工，
     * 列表里只能出现 v2。否则同一个 taskId 在卡片上出现两次，条数和审核页对不上；
     * 也不能先按时间窗口筛文档再取最大版本——最新版落在窗口外时会退回去展示旧结论。
     *
     * <p>{@code sourceKind} 只认真实走过复核的两类：DEEPSEEK / HUMAN。
     * {@code TEST} 是「DeepSeek 凭证缺失、待联调」的占位文档，不是复核结论。
     */
    @Query("select d from NlpReviewDoc d where d.sourceKind in :kinds "
            + "and d.docVersion = (select max(x.docVersion) from NlpReviewDoc x "
            + "where x.taskKey = d.taskKey and x.sourceKind in :kinds) "
            + "order by d.createdAt desc, d.id desc")
    List<NlpReviewDoc> latestDocs(@Param("kinds") Collection<String> kinds, Pageable pageable);
}
