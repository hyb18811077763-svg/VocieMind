package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.reconcile.OfficialReconcileRecord;
import jakarta.persistence.Column;
import jakarta.persistence.Table;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DDL 守卫：{@code db/official-index-projection-20261125.sql} 必须覆盖实体映射的每一列。
 *
 * <p>与 5A 的 {@code OfficialSchemaDdlTest} 同一个理由：本地 H2 用 update 会自动补列，
 * 生产 profile 是 validate——DDL 少一列就是启动即失败。这里用反射读实体，
 * 避免"实体改名了、DDL 忘了改"这种只在生产暴露的问题。
 */
class OfficialIndexProjectionDdlTest {

    private static final String DDL_RESOURCE = "/db/official-index-projection-20261125.sql";

    @Test
    @DisplayName("审计表 DDL 与 JPA 实体逐列一致（含表名与索引）")
    void ddlCoversEveryMappedColumn() throws Exception {
        String ddl = readDdl();
        assertFalse(ddl.isBlank(), "DDL 不能被清空");

        Table table = OfficialReconcileRecord.class.getAnnotation(Table.class);
        assertNotNull(table, "实体必须有 @Table");
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS " + table.name()),
                "DDL 缺表 " + table.name());
        assertTrue(ddl.contains("idx_official_reconcile_key"), "缺 official_key 索引");
        assertTrue(ddl.contains("idx_official_reconcile_created"), "缺 created_at 索引");

        List<String> missing = new ArrayList<>();
        for (Field field : OfficialReconcileRecord.class.getDeclaredFields()) {
            if (field.getAnnotation(jakarta.persistence.Id.class) != null
                    || java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            Column column = field.getAnnotation(Column.class);
            String name = column != null && !column.name().isBlank() ? column.name() : camelToSnake(field.getName());
            if (!ddl.contains(" " + name + " ") && !ddl.contains("(" + name)) {
                missing.add(name);
            }
        }
        assertTrue(missing.isEmpty(), "DDL 缺列: " + missing);
    }

    @Test
    @DisplayName("DDL 只新增官方 v2 通道，不碰 v1 正式索引")
    void ddlOnlyTargetsOfficialV2Channel() throws Exception {
        String ddl = readDdl();
        assertTrue(ddl.contains("eagle-mvp-reviews-official-v2"), "必须写明 v2 前缀");
        assertTrue(ddl.contains("_aliases"), "必须写明别名挂载步骤");
        assertTrue(ddl.contains("official_nlp_docs"), "必须说明 officialKey 来源");
    }

    private String readDdl() throws Exception {
        try (InputStream in = getClass().getResourceAsStream(DDL_RESOURCE)) {
            assertNotNull(in, "找不到 " + DDL_RESOURCE);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String camelToSnake(String name) {
        StringBuilder sb = new StringBuilder();
        for (char c : name.toCharArray()) {
            if (Character.isUpperCase(c)) {
                sb.append('_').append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
