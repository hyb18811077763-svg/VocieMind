package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.Tag;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface TagRepository extends JpaRepository<Tag, Long> {

    java.util.List<Tag> findByLevelOrderByIdAsc(Integer level);

    java.util.Optional<Tag> findFirstByNameAndLevel(String name, Integer level);

    long countByParentId(Long parentId);
}
