package com.xiaomi.eagle.test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.config.BeautyDemoProperties;
import com.xiaomi.eagle.service.BeautyDemoImportService;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 导入前校验：缺文件字段、坏引用、非法情感必须明确失败。 */
class BeautyImportValidationTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private BeautyDemoImportService service() {
        BeautyDemoProperties props = new BeautyDemoProperties();
        return new BeautyDemoImportService(props, mapper, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    @Test
    void illegalSentimentFails() {
        byte[] snapshot = snapshot().getBytes(StandardCharsets.UTF_8);
        byte[] manifest = "{\"industry\":\"美妆\"}".getBytes(StandardCharsets.UTF_8);
        byte[] results = (comment("s1", "POSITIVE") + comment("s2", "UNKNOWN")).getBytes(StandardCharsets.UTF_8);
        BeautyDemoImportService.ResourcePack pack = service().parsePack(results, snapshot, manifest);
        BusinessException ex = assertThrows(BusinessException.class, () -> service().validate(pack));
        assertTrue(ex.getMessage().contains("非法情感"));
    }

    @Test
    void missingDimensionRefFails() {
        byte[] snapshot = snapshot().getBytes(StandardCharsets.UTF_8);
        byte[] manifest = "{\"industry\":\"美妆\"}".getBytes(StandardCharsets.UTF_8);
        String row = comment("s1", "NEGATIVE").replace("beauty-demo-0-a", "missing-sku");
        BeautyDemoImportService.ResourcePack pack = service().parsePack(row.getBytes(StandardCharsets.UTF_8), snapshot, manifest);
        BusinessException ex = assertThrows(BusinessException.class, () -> service().validate(pack));
        assertTrue(ex.getMessage().contains("不存在的商品"));
    }

    @Test
    void duplicateCommentIdFails() {
        byte[] snapshot = snapshot().getBytes(StandardCharsets.UTF_8);
        byte[] manifest = "{\"industry\":\"美妆\"}".getBytes(StandardCharsets.UTF_8);
        String rows = comment("dup", "POSITIVE") + comment("dup", "NEUTRAL");
        BeautyDemoImportService.ResourcePack pack = service().parsePack(rows.getBytes(StandardCharsets.UTF_8), snapshot, manifest);
        BusinessException ex = assertThrows(BusinessException.class, () -> service().validate(pack));
        assertTrue(ex.getMessage().contains("重复"));
    }

    private String comment(String id, String sentiment) {
        return """
                {"commentId":"%s","contentOriginal":"模拟正文","sentiment":"%s","brandId":"beauty-demo-brand","categoryId":"beauty-demo-category-0","skuId":"beauty-demo-0-a","publishedAt":"2026-11-12T01:00:00.000Z","tags":[{"tagId":"beauty-demo-tag-moisture-negative","level":4}]}
                """.formatted(id, sentiment);
    }

    private String snapshot() {
        return """
                {"companies":[{"id":"beauty-demo-company","name":"演示公司"}],"brands":[{"id":"beauty-demo-brand","companyId":"beauty-demo-company","name":"演示品牌"}],"categories":[{"id":"beauty-demo-category-0","name":"护肤精华","level":1,"parentId":null}],"products":[{"id":"beauty-demo-0-a","brandId":"beauty-demo-brand","categoryId":"beauty-demo-category-0","name":"演示护肤精华A"}],"tags":[{"id":"beauty-demo-module-0","name":"产品","level":1,"parentId":null,"polarity":"NONE"},{"id":"beauty-demo-object-moisture","name":"保湿","level":2,"parentId":"beauty-demo-module-0","polarity":"NONE"},{"id":"beauty-demo-object-moisture-item","name":"保湿体验","level":3,"parentId":"beauty-demo-object-moisture","polarity":"NONE"},{"id":"beauty-demo-tag-moisture-negative","name":"保湿负向","level":4,"parentId":"beauty-demo-object-moisture-item","polarity":"NEGATIVE"}]}
                """;
    }
}
