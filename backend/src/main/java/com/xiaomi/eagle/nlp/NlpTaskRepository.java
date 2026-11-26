package com.xiaomi.eagle.nlp;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface NlpTaskRepository extends JpaRepository<NlpTask, Long> {

    Optional<NlpTask> findByTaskKey(String taskKey);

    boolean existsByTaskKey(String taskKey);

    List<NlpTask> findByStatusInOrderByIdAsc(Collection<String> statuses, Pageable pageable);

    List<NlpTask> findByStatusOrderByIdAsc(String status);

    /** 本地已同步的最大治理版本：恢复 WAITING_BAIDU 时用来排除旧版本任务。 */
    @Query("select max(t.govVersion) from NlpTask t")
    Integer maxGovVersion();

    long countByStatus(String status);

    /** 只计算当前治理版本的待处理项，避免把旧版本任务重复算成当前缺口。 */
    long countByGovVersionAndStatusIn(Integer govVersion, Collection<String> statuses);

    /**
     * 新治理版本到达后，把旧版本上还没走完的任务作废（已发布的不动，靠 ES 版本单调性保护）。
     *
     * <p>TEST 来源必须排除：复核测试任务不挂在任何治理版本上，被普通换版清掉后
     * 演示/复核样本会莫名消失（实测 TEST 467 被一次治理换版作废）。
     */
    @Modifying
    @Transactional
    @Query("update NlpTask t set t.status = 'SUPERSEDED', t.updatedAt = current_timestamp "
            + "where t.govVersion < :version and (t.sourceKind is null or t.sourceKind <> 'TEST') "
            + "and t.status in ('PENDING','WAITING_BAIDU','WAITING_MODEL','REVIEWING')")
    int supersedeOlderThan(@Param("version") int version);

    long countByStatusAndSourceKind(String status, String sourceKind);

    /** 首页摘要：按 task_key 批量取任务，避免逐个 findById 把一次卡片渲染变成 N 次查询。 */
    List<NlpTask> findByTaskKeyIn(Collection<String> taskKeys);

    @Query("select t from NlpTask t where (:status is null or t.status = :status) "
            + "and (:kind is null or t.sourceKind = :kind) "
            + "and (:q is null or t.sourceCommentId like concat('%', :q, '%') "
            + "     or t.content like concat('%', :q, '%')) order by t.id desc")
    Page<NlpTask> search(@Param("status") String status, @Param("kind") String kind,
                         @Param("q") String q, Pageable pageable);
}
