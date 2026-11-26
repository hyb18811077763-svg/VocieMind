package com.xiaomi.eagle.collect.caifeng;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** 归档台账仓储。 */
@Transactional // 条件更新必须自带事务：消费者/轮询线程调用时没有外层事务
public interface CollectArchiveRepository extends JpaRepository<CollectArchive, Long> {

    Optional<CollectArchive> findByTaskIdAndResultKeyAndChunkIndex(Long taskId, String resultKey, Integer chunkIndex);

    List<CollectArchive> findByTaskIdAndResultKey(Long taskId, String resultKey);

    List<CollectArchive> findByTaskId(Long taskId);

    long countByTaskIdAndResultKeyAndStatus(Long taskId, String resultKey, String status);

    long countByTaskIdAndResultKeyAndChunkTotal(Long taskId, String resultKey, Integer chunkTotal);

    /**
     * 领取归档权：同一个键在同一时刻只有一个执行者能写 Hive。
     *
     * <p>条件里带「租约过期即可接管」：上一个执行者卡在 Hive 上（Thrift 没有读超时）时，
     * 租约到期后可以由别的消费线程接手。旧请求可能还在跑，所以 Hive 写入必须是
     * 按 archive_key 整分区覆盖的确定性写入，迟到的那次只会覆盖成同样的内容。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectArchive a set a.status = 'CLAIMED', a.claimOwner = :owner, "
            + "a.claimExpiresAt = :expires, a.attempts = a.attempts + 1 "
            + "where a.id = :id and (a.status = 'PENDING' "
            + "or (a.status = 'CLAIMED' and (a.claimExpiresAt is null or a.claimExpiresAt <= :now)))")
    int claim(@Param("id") Long id, @Param("owner") String owner,
              @Param("expires") LocalDateTime expires, @Param("now") LocalDateTime now);

    /** 核对通过：记下实际条数，清掉租约。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectArchive a set a.status = 'VERIFIED', a.commentRows = :comments, "
            + "a.productRows = :products, a.archivedAt = :now, a.lastError = null, "
            + "a.claimOwner = null, a.claimExpiresAt = null where a.id = :id")
    int markVerified(@Param("id") Long id, @Param("comments") int comments,
                     @Param("products") int products, @Param("now") LocalDateTime now);

    /** 退回：未通过校验回 PENDING 等下次重试，重试耗尽则收敛 FAILED。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CollectArchive a set a.status = :status, a.lastError = :error, "
            + "a.claimOwner = null, a.claimExpiresAt = null where a.id = :id")
    int release(@Param("id") Long id, @Param("status") String status, @Param("error") String error);
}
