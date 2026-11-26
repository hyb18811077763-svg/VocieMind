package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.search.sync.ReviewSyncState;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/** 索引回填进度。 */
public interface ReviewSyncStateRepository extends JpaRepository<ReviewSyncState, Long> {

    Optional<ReviewSyncState> findFirstByStatusOrderByIdDesc(String status);

    Optional<ReviewSyncState> findFirstByOrderByIdDesc();
}
