package com.xiaomi.eagle.ai.v2.spring;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface AiRouteDraftEntityRepository extends JpaRepository<AiRouteDraftEntity, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from AiRouteDraftEntity d where d.sessionId = :sessionId")
    Optional<AiRouteDraftEntity> lockBySessionId(@Param("sessionId") String sessionId);

    Optional<AiRouteDraftEntity> findBySessionId(String sessionId);

    @Modifying
    @Query("delete from AiRouteDraftEntity d where d.sessionId = :sessionId")
    int deleteBySession(@Param("sessionId") String sessionId);
}
