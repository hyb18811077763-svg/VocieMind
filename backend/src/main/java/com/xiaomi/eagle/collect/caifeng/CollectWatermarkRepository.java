package com.xiaomi.eagle.collect.caifeng;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Transactional
public interface CollectWatermarkRepository extends JpaRepository<CollectWatermark, Long> {

    Optional<CollectWatermark> findByScopeKey(String scopeKey);

    List<CollectWatermark> findAllByOrderByIdAsc();

    /**
     * 行锁住这个范围的水位：同一范围的规划必须串行。
     *
     * <p>不加锁时两个请求会同时算出「这一天缺」，随后靠覆盖表唯一键兜底——那会抛冲突异常，
     * 用户看到 409 而不是「已跳过」。先锁再算，才有一致的跳过语义。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from CollectWatermark w where w.scopeKey = :scopeKey")
    Optional<CollectWatermark> lockByScopeKey(@Param("scopeKey") String scopeKey);
}
