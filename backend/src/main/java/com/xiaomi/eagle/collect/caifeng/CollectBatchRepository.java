package com.xiaomi.eagle.collect.caifeng;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/** 批次仓储。 */
public interface CollectBatchRepository extends JpaRepository<CollectBatch, Long> {

    Optional<CollectBatch> findByTriggerKey(String triggerKey);

    List<CollectBatch> findAllByOrderByIdDesc();

    /**
     * 行锁读取批次。
     *
     * <p>同一批次的终态写入（改任务、写后继事件、阻断后继、汇总批次）都先锁这一行，
     * 于是「最后两个任务同时完成」也不会各自汇总出一个中间状态。
     * 必须在事务内调用，锁随事务提交释放。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select b from CollectBatch b where b.id = :id")
    Optional<CollectBatch> lockById(@Param("id") Long id);

    List<CollectBatch> findTop200ByOrderByIdDesc();
}
