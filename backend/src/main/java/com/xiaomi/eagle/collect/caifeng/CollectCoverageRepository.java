package com.xiaomi.eagle.collect.caifeng;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

@Transactional
public interface CollectCoverageRepository extends JpaRepository<CollectCoverage, Long> {

    Optional<CollectCoverage> findByScopeKeyAndBizDate(String scopeKey, LocalDate bizDate);

    List<CollectCoverage> findByScopeKeyAndBizDateBetweenOrderByBizDateAsc(
            String scopeKey, LocalDate from, LocalDate to);

    List<CollectCoverage> findByTaskId(Long taskId);

    /** 某商品在窗口内的逐日覆盖（就绪判定用：窗口含首尾）。 */
    List<CollectCoverage> findByProductIdAndBizDateBetweenOrderByBizDateAsc(
            Long productId, LocalDate from, LocalDate to);

    /** 窗口内所有商品的逐日覆盖（全盘聚合用）。 */
    List<CollectCoverage> findByBizDateBetweenOrderByBizDateAsc(LocalDate from, LocalDate to);

    /** 该商品历史上是否有过台账：用来区分「台账在用但本窗口缺」和「采集层根本没覆盖这个商品」。 */
    long countByProductId(Long productId);

    /**
     * 该商品历史上出现过的平台集合：平台=null 之外的显式平台核对时，
     * 用来区分「这个平台从来没跟踪过（NOT_TRACKED）」与「跟踪过但本窗口没采（缺预期台账）」。
     */
    @Query("select distinct c.platform from CollectCoverage c where c.productId = :productId")
    List<String> findDistinctPlatformsByProductId(@Param("productId") Long productId);

    List<CollectCoverage> findByBatchIdOrderByBizDateAsc(Long batchId);

    /** 待补偿：失败留下的缺口。 */
    List<CollectCoverage> findByStatusOrderByBizDateAsc(String status);
}
