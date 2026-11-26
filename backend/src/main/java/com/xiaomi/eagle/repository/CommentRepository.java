package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.Comment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface CommentRepository extends JpaRepository<Comment, Long>,
        JpaSpecificationExecutor<Comment> {

    long countByProductIdAndPlatformCommentId(Long productId, String platformCommentId);

    boolean existsByPlatformCommentId(String platformCommentId);

    long countByPublishTimeBetween(LocalDateTime start, LocalDateTime end);

    /** 商品日报的就绪与快照都按「商品 + 同范围」计数，口径与 ES 侧 window(sku) 一致。 */
    long countBySkuAndPublishTimeBetween(String sku, LocalDateTime start, LocalDateTime end);

    /**
     * NLP 复核摘要的数据集归属：一次取回候选评论的「平台 / 批次号」。
     *
     * <p>只取这三列，不取正文——摘要接口的硬约束是「不返回评论原文」，
     * 连查询都不应该把 content 拉进内存。
     */
    @Query("select c.platformCommentId, c.source, c.batchNo from Comment c "
            + "where c.platformCommentId in :commentIds")
    List<Object[]> findScopeRows(@Param("commentIds") java.util.Collection<String> commentIds);

    /** 详情复核用：这条评论是从哪个导入批次来的（没有批次返回空列表）。 */
    @Query("select c.batchNo from Comment c where c.platformCommentId = :commentId")
    List<String> findBatchNosByPlatformCommentId(@Param("commentId") String commentId);

    /**
     * 「别的数据集」的评论数：评论归属只能由导入批次决定（种子数据没有批次，属于演示数据集）。
     *
     * <p>官方通道的载体没有导入批次，非官方范围必须另行排除 nlp-official，避免永久卡在源与索引数量不等。
     * <p>口径 = 当天总数 − 别的数据集的批次数。缺这一层，本日的 151 条里会混进别的数据集导入的
     * 评论，和 ES 侧（按 datasetKey 精确过滤）永远对不上账。
     */
    @Query("select count(c) from Comment c where c.publishTime >= :start and c.publishTime < :end "
            + "and (c.batchNo in (select b.batchNo from ReviewImportBatch b where b.datasetKey is not null "
            + "and b.datasetKey <> :datasetKey and b.datasetKey <> :legacyKey) "
            + "or (:datasetKey not like '%:official' and c.engine = 'nlp-official'))")
    long countForeignDatasetBetween(@Param("datasetKey") String datasetKey,
                                    @Param("legacyKey") String legacyKey,
                                    @Param("start") LocalDateTime start,
                                    @Param("end") LocalDateTime end);

    @Query("select count(c) from Comment c where c.sku = :sku and c.publishTime >= :start "
            + "and c.publishTime < :end "
            + "and (c.batchNo in (select b.batchNo from ReviewImportBatch b where b.datasetKey is not null "
            + "and b.datasetKey <> :datasetKey and b.datasetKey <> :legacyKey) "
            + "or (:datasetKey not like '%:official' and c.engine = 'nlp-official'))")
    long countForeignDatasetSkuBetween(@Param("datasetKey") String datasetKey,
                                       @Param("legacyKey") String legacyKey,
                                       @Param("sku") String sku,
                                       @Param("start") LocalDateTime start,
                                       @Param("end") LocalDateTime end);

    /** 回填游标：按主键升序逐页搬运，重跑从中断处继续。 */
    List<Comment> findByIdGreaterThanOrderByIdAsc(Long id, org.springframework.data.domain.Pageable pageable);

    /** 重建索引用：按发布时间窗口顺序扫，避免一次性装载全表。 */
    java.util.List<Comment> findByPublishTimeGreaterThanEqualAndPublishTimeLessThanOrderByIdAsc(
            java.time.LocalDateTime start, java.time.LocalDateTime end, org.springframework.data.domain.Pageable pageable);

    /**
     * 重建索引分页：游标是主键，不是发布时间。
     *
     * <p>按发布时间做游标时，同一秒里有多条评论（批量导入很常见）会被整批跳过，
     * 重建后索引条数会少于源表。
     */
    java.util.List<Comment> findByIdGreaterThanAndPublishTimeGreaterThanEqualAndPublishTimeLessThanOrderByIdAsc(
            Long id, java.time.LocalDateTime start, java.time.LocalDateTime end,
            org.springframework.data.domain.Pageable pageable);

    @Query("select coalesce(max(c.id), 0) from Comment c")
    Long maxCommentId();

    @Query("select c.platformCommentId from Comment c")
    List<String> findAllPlatformCommentIds();

    List<Comment> findByPlatformCommentIdIn(java.util.Collection<String> platformCommentIds);

    @Query("select c from Comment c where c.sku = :sku")
    List<Comment> findBySku(@Param("sku") String sku);

    List<Comment> findByBatchNo(String batchNo);

    Optional<Comment> findFirstByPublishTimeNotNullOrderByPublishTimeAsc();

    Optional<Comment> findFirstByPublishTimeNotNullOrderByPublishTimeDesc();

    long countByCategoryId(Long categoryId);

    long countByBrandId(Long brandId);

    long countByChannelId(Long channelId);

    long countByProductId(Long productId);
}

