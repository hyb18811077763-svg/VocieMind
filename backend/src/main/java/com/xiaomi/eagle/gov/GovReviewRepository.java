package com.xiaomi.eagle.gov;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface GovReviewRepository extends JpaRepository<GovReview, Long> {

    Page<GovReview> findByStatusOrderByIdDesc(String status, Pageable pageable);

    Page<GovReview> findAllByOrderByIdDesc(Pageable pageable);

    Optional<GovReview> findByReviewKey(String reviewKey);

    long countByStatus(String status);
}
