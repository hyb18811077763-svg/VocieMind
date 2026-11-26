package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.Category;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface CategoryRepository extends JpaRepository<Category, Long> {

    java.util.List<Category> findByParentIdOrderByIdAsc(Long parentId);

    java.util.List<Category> findByLevelOrderByIdAsc(Integer level);

    long countByParentId(Long parentId);

    java.util.Optional<Category> findFirstByNameAndLevel(String name, Integer level);
}
