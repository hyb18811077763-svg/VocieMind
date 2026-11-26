package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.CommentIndex;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

public interface CommentIndexRepository extends JpaRepository<CommentIndex, Long>,
        JpaSpecificationExecutor<CommentIndex> {
}
