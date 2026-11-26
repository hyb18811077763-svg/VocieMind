package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.OfficialDatasetKeys;
import com.xiaomi.eagle.official.OfficialNlpDtos;
import com.xiaomi.eagle.official.OfficialPayloadHash;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 键规则与 payloadHash 规范化。
 *
 * <p>这几条是全链路的地基：officialKey 漂移会让同一评论裂成多份真源，
 * payloadHash 对顺序敏感会让"同版本重投"变成 CONFLICT，直接把上游堵死。
 */
class OfficialDatasetKeysTest {

    private static final String DATASET = "ds:美妆:official";

    @Test
    @DisplayName("官方数据集判定：只认 ds:<industry>:official")
    void isOfficialOnlyMatchesOfficialShape() {
        assertTrue(OfficialDatasetKeys.isOfficial(DATASET));
        assertTrue(OfficialDatasetKeys.isOfficial("ds:家电:official"));
        assertFalse(OfficialDatasetKeys.isOfficial("ds:美妆:demo"));
        assertFalse(OfficialDatasetKeys.isOfficial("ds:美妆:official2"));
        assertFalse(OfficialDatasetKeys.isOfficial("ds::official"));
        assertFalse(OfficialDatasetKeys.isOfficial("off:ds:美妆:official"));
        assertFalse(OfficialDatasetKeys.isOfficial(null));
    }

    @Test
    @DisplayName("officialKey / commentKey 只由 datasetKey+source+sourceCommentId 决定")
    void identityIgnoresSkuAndContent() {
        String a = OfficialDatasetKeys.officialKeyOf(DATASET, "jd", "100234");
        String b = OfficialDatasetKeys.officialKeyOf(DATASET, " JD ", " 100234 ");
        String other = OfficialDatasetKeys.officialKeyOf(DATASET, "jd", "100235");

        assertEquals(a, b, "source 大小写/空白不该改变身份");
        assertNotEquals(a, other);
        assertEquals("off:jd:100234", OfficialDatasetKeys.platformCommentIdOf("jd", "100234"),
                "载体幂等键必须带 off: 前缀，避免和 Excel 导入撞唯一索引");
        assertEquals(DATASET, OfficialDatasetKeys.datasetKeyOf(a), "能从 _id 反解数据集键");
        assertNotEquals(OfficialDatasetKeys.officialKeyOf("ds:家电:official", "jd", "100234"), a,
                "不同数据集的同一条评论必须是两份文档");
    }

    @Test
    @DisplayName("taskId 随版本变化，eventId 随版本+摘要变化且稳定")
    void taskAndEventIdsAreStable() {
        String key = OfficialDatasetKeys.officialKeyOf(DATASET, "jd", "100234");
        assertEquals(key + ":v3", OfficialDatasetKeys.taskIdOf(key, 3));

        String e1 = OfficialDatasetKeys.eventIdOf(key, 3, "hash-a");
        assertEquals(e1, OfficialDatasetKeys.eventIdOf(key, 3, "hash-a"), "同输入必须同事件 ID");
        assertNotEquals(e1, OfficialDatasetKeys.eventIdOf(key, 4, "hash-a"));
        assertNotEquals(e1, OfficialDatasetKeys.eventIdOf(key, 3, "hash-b"));
    }

    @Test
    @DisplayName("payloadHash 忽略标签数组顺序与空白，只对内容敏感")
    void payloadHashIgnoresOrderAndWhitespace() {
        OfficialNlpDtos.TagItem hot = new OfficialNlpDtos.TagItem("发热严重", 4, "NEGATIVE", "产品体验 / 发热");
        OfficialNlpDtos.TagItem loud = new OfficialNlpDtos.TagItem("噪音大", 3, "NEGATIVE", "产品体验 / 噪音");

        String a = OfficialPayloadHash.payloadHash("100234", "主板发热严重", "7002", "2026-11-25 10:12:00",
                2, -1, "差评", List.of(hot, loud));
        String b = OfficialPayloadHash.payloadHash("100234", " 主板发热严重 ", "7002", "2026-11-25 10:12:00",
                2, -1, "差评", List.of(loud, hot));
        String c = OfficialPayloadHash.payloadHash("100234", "主板烫手", "7002", "2026-11-25 10:12:00",
                2, -1, "差评", List.of(hot, loud));
        String d = OfficialPayloadHash.payloadHash("100234", "主板发热严重", "7003", "2026-11-25 10:12:00",
                2, -1, "差评", List.of(hot, loud));

        assertEquals(a, b, "标签顺序与首尾空白不是语义");
        assertNotEquals(a, c, "正文变化必须换摘要");
        assertNotEquals(a, d, "SKU 变化必须换摘要（否则修正会被当成幂等丢掉）");
    }

    @Test
    @DisplayName("batchHash 对条目顺序不敏感，但对条数/内容敏感")
    void batchHashIgnoresItemOrder() {
        String h1 = OfficialPayloadHash.payloadHash("1", "a", "7002", "2026-11-25 10:12:00", 2, -1, "差评", List.of());
        String h2 = OfficialPayloadHash.payloadHash("2", "b", "7002", "2026-11-25 10:12:00", 2, 1, "好评", List.of());

        String a = OfficialPayloadHash.batchHash(DATASET, "jd", 10, 1, List.of(h1, h2));
        String b = OfficialPayloadHash.batchHash(DATASET, "jd", 10, 1, List.of(h2, h1));
        String c = OfficialPayloadHash.batchHash(DATASET, "jd", 10, 1, List.of(h1));

        assertEquals(a, b);
        assertNotEquals(a, c);
        assertNotEquals(a, OfficialPayloadHash.batchHash(DATASET, "jd", 11, 1, List.of(h1, h2)),
                "治理版本变化必须换批次摘要");
    }

    @Test
    @DisplayName("空标签不影响摘要（null 与空数组等价）")
    void nullAndEmptyTagsAreEquivalent() {
        assertEquals(OfficialPayloadHash.payloadHash("1", "a", null, "2026-11-25 10:12:00", null, 0, "中评", null),
                OfficialPayloadHash.payloadHash("1", "a", null, "2026-11-25 10:12:00", null, 0, "中评", List.of()));
    }
}
