package com.xiaomi.eagle.query;

import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.entity.SourceIdMapping;
import com.xiaomi.eagle.repository.ProductRepository;
import com.xiaomi.eagle.repository.SourceIdMappingRepository;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/** {@link ProductCatalogPort} 的 JPA 实现：读 dim_product 与 cfg_source_id_map。 */
@Component
public class JpaProductCatalogPort implements ProductCatalogPort {

    private final ProductRepository productRepository;
    private final SourceIdMappingRepository sourceIdMappingRepository;

    public JpaProductCatalogPort(ProductRepository productRepository,
                                 SourceIdMappingRepository sourceIdMappingRepository) {
        this.productRepository = productRepository;
        this.sourceIdMappingRepository = sourceIdMappingRepository;
    }

    @Override
    public List<Row> products() {
        List<Row> rows = new ArrayList<>();
        for (Product product : productRepository.findAll()) {
            rows.add(new Row(product.getId(), product.getSku(), product.getTitle(), product.getStatus(),
                    product.getExternalSkuId(), product.getBrandId(), product.getCategoryId()));
        }
        return rows;
    }

    @Override
    public List<AliasRow> aliases() {
        List<AliasRow> rows = new ArrayList<>();
        for (SourceIdMapping mapping : sourceIdMappingRepository.findAll()) {
            rows.add(new AliasRow(mapping.getEntityType(), mapping.getSourceId(), mapping.getLocalId()));
        }
        return rows;
    }
}
