package com.xiaomi.eagle.gov;

import com.xiaomi.eagle.entity.Product;
import com.xiaomi.eagle.nlp.NlpProperties;
import com.xiaomi.eagle.repository.ProductRepository;
import jakarta.persistence.EntityManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 治理记录查询与人工结论回流。 */
@Slf4j
@Service
public class GovService {

    private final GovReviewRepository reviewRepository;
    private final ProductRepository productRepository;
    private final NlpProperties properties;
    private final EntityManager entityManager;

    public GovService(GovReviewRepository reviewRepository, ProductRepository productRepository,
                      NlpProperties properties, EntityManager entityManager) {
        this.reviewRepository = reviewRepository;
        this.productRepository = productRepository;
        this.properties = properties;
        this.entityManager = entityManager;
    }

    /** 确认结论：更新商品映射 + 标记该归档待重算（下一轮 Spark 读结论重算）。 */
    @Transactional
    public Map<String, Object> confirm(long id, String sku, String note, String operator) {
        GovReview review = reviewRepository.findById(id).orElseThrow(
                () -> new com.xiaomi.eagle.common.BusinessException(404, "复核记录不存在"));
        if (!GovReview.PENDING.equals(review.getStatus()) && !GovReview.APPLIED.equals(review.getStatus())) {
            throw new com.xiaomi.eagle.common.BusinessException(409,
                    "该记录已是 " + review.getStatus() + "，不能再次确认");
        }
        if (sku != null && !sku.isBlank()) {
            // 确认 SKU 时同步补商品维表：下次治理就能自动关联上，不用再人工点
            if (!productRepository.existsBySku(sku.trim())) {
                Product product = new Product();
                product.setSku(sku.trim());
                product.setTitle("人工确认 " + sku.trim());
                productRepository.save(product);
            }
            review.setDecisionSku(sku.trim());
        }
        review.setDecisionNote(note);
        review.setDecidedBy(operator);
        review.setDecidedAt(LocalDateTime.now());
        review.setStatus(GovReview.CONFIRMED);
        review.setUpdatedAt(LocalDateTime.now());
        reviewRepository.save(review);

        entityManager.createNativeQuery("update gov_archive_progress set status = 'PENDING_REFLOW', "
                        + "pending_review_key = :key, updated_at = now() where archive_key = :archive")
                .setParameter("key", review.getReviewKey())
                .setParameter("archive", review.getArchiveKey())
                .executeUpdate();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", review.getId());
        result.put("status", review.getStatus());
        result.put("sku", review.getDecisionSku());
        result.put("archiveKey", review.getArchiveKey());
        result.put("nextStep", "下一轮 Spark 治理会读取该结论并重算，成功后标记 APPLIED");
        return result;
    }

    /** 治理记录：直接读 Hive 最新治理版本，按门禁过滤。 */
    public Map<String, Object> records(String gate, int limit) {
        String sql = "select gov_version, gate, dedupe_status, risk_flags, source, source_comment_id, sku, "
                + "content, publish_time from " + properties.getGovDatabase() + "." + properties.getGovTable()
                + " where gov_version = (select max(gov_version) from " + properties.getGovDatabase() + "."
                + properties.getGovTable() + ")"
                + (gate == null || gate.isBlank() ? "" : " and gate = ?")
                + " order by gate, source_comment_id limit " + Math.min(Math.max(limit, 1), 200);
        List<Map<String, Object>> rows = new ArrayList<>();
        Long version = null;
        try {
            Class.forName("org.apache.hive.jdbc.HiveDriver");
            DriverManager.setLoginTimeout(properties.getHiveTimeoutSeconds());
            try (Connection conn = DriverManager.getConnection(properties.getHiveUrl(), "hive", "");
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                if (gate != null && !gate.isBlank()) {
                    ps.setString(1, gate);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        version = rs.getLong(1);
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("govVersion", rs.getLong(1));
                        row.put("gate", rs.getString(2));
                        row.put("dedupeStatus", rs.getString(3));
                        row.put("riskFlags", rs.getString(4));
                        row.put("source", rs.getString(5));
                        row.put("sourceCommentId", rs.getString(6));
                        row.put("sku", rs.getString(7));
                        row.put("content", rs.getString(8));
                        row.put("publishTime", rs.getString(9));
                        rows.add(row);
                    }
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("读取治理结果失败: " + e.getMessage(), e);
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("govVersion", version);
        map.put("items", rows);
        return map;
    }
}
