package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.Brand;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface BrandRepository extends JpaRepository<Brand, Long> {

    long countByCompanyId(Long companyId);
}
