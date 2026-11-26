package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.AiQaCache;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Optional;

@Repository
public interface AiQaCacheRepository extends JpaRepository<AiQaCache, Long> {

    Optional<AiQaCache> findByQuestionIdAndCacheDate(String questionId, LocalDate cacheDate);
}
