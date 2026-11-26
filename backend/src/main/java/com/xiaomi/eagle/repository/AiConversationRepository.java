package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.AiConversation;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/** 会话仓库：所有查询都必须带 ownerHash，防止猜 UUID 越权。 */
public interface AiConversationRepository extends JpaRepository<AiConversation, String> {

    Page<AiConversation> findByOwnerHashAndDeletedAtIsNullOrderByUpdatedAtDescIdDesc(
            String ownerHash, Pageable pageable);

    Optional<AiConversation> findByIdAndOwnerHashAndDeletedAtIsNull(String id, String ownerHash);

    List<AiConversation> findByOwnerHashAndDeletedAtIsNull(String ownerHash);

    Optional<AiConversation> findByIdAndOwnerHash(String id, String ownerHash);
}
