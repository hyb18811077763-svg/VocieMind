package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.ReviewImportBatch;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface ReviewImportBatchRepository extends JpaRepository<ReviewImportBatch, Long> {

    Optional<ReviewImportBatch> findByBatchNo(String batchNo);

    Page<ReviewImportBatch> findAllByOrderByIdDesc(Pageable pageable);

    /** 日报就绪检查：是否已有导入批次完成（区分「确认为零」和「还没收到数据」）。 */
    long countByStatusIn(Collection<String> statuses);

    /**
     * 日报就绪检查：某个数据集下已完成的批次。
     *
     * <p>必须按数据集过滤——别的数据集的成功批次不能让本任务就绪。
     */
    List<ReviewImportBatch> findByDatasetKeyAndStatusIn(String datasetKey, Collection<String> statuses);

    /**
     * 某个数据集下的全部批次号（新旧两代写法都认：{@code ds:美妆:demo} 与 {@code beauty-demo}）。
     *
     * <p>NLP 复核记录没有自己的 dataset 列，只能靠「评论 → 批次 → 数据集」回推；
     * 少了 legacy 这一路，历史批次的数据会被判成「不属于任何数据集」而从首页消失。
     */
    @Query("select b.batchNo from ReviewImportBatch b "
            + "where b.datasetKey = :datasetKey or b.datasetKey = :legacyKey")
    List<String> findBatchNosByDatasetKey(@Param("datasetKey") String datasetKey,
                                         @Param("legacyKey") String legacyKey);
}
