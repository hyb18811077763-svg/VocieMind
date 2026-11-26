package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.Product;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface ProductRepository extends JpaRepository<Product, Long> {

    long countByCategoryId(Long categoryId);
    long countByBrandId(Long brandId);
    long countByChannelId(Long channelId);

    /** 治理人工确认 SKU 时用来避免重复插入同一标准机型。 */
    boolean existsBySku(String sku);
}
