package com.xiaomi.eagle.test.official;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DDL 完整性守卫：{@code db/official-nlp-20261125.sql} 必须覆盖实体映射的每一列。
 *
 * <p>为什么值得一条测试：本地 H2 是 {@code ddl-auto=update}，实体多一列也能跑；
 * 生产 profile 是 {@code validate}，DDL 少一列就是"启动即失败"。
 * 前四层的 {@code review_index_outbox} 至今没有生产 DDL，正是缺了这道闸。
 */
@DataJpaTest
class OfficialSchemaDdlTest {

    private static final String DDL_RESOURCE = "/db/official-nlp-20261125.sql";
    private static final String[] TABLES = {
            "official_nlp_ingest_batch", "official_nlp_ingest_item", "official_nlp_change_audit"
    };
    private static final Pattern COLUMN_LINE = Pattern.compile("^\\s{2}([a-z][a-z0-9_]*)\\s+(?:BIGINT|INT|VARCHAR|DATETIME|DATE|CHAR|TINYINT)",
            Pattern.MULTILINE);

    @Autowired
    private DataSource dataSource;

    @Test
    @DisplayName("DDL 内每张表的列与 JPA 映射完全一致（少一列生产启动就会失败）")
    void ddlCoversEveryMappedColumn() throws Exception {
        String ddl = readDdl();
        assertFalse(ddl.isBlank());

        for (String table : TABLES) {
            Set<String> inDdl = ddlColumns(ddl, table);
            Set<String> inEntity = entityColumns(table);
            assertFalse(inDdl.isEmpty(), "DDL 里没有解析到表 " + table);
            assertEquals(inEntity, inDdl, "表 " + table + " 的列集合必须与实体一致");
        }
    }

    @Test
    @DisplayName("幂等键/唯一键在 DDL 里显式声明")
    void ddlDeclaresIdempotencyKeys() throws Exception {
        String ddl = readDdl().toLowerCase(Locale.ROOT);
        assertTrue(ddl.contains("unique key uk_official_ingest (ingest_batch_id)"), "批次幂等键");
        assertTrue(ddl.contains("unique key uk_official_item (ingest_batch_id, event_id)"), "成员补登幂等键");
        assertTrue(ddl.contains("key idx_official_audit_batch (ingest_batch_id)"));
    }

    private static String readDdl() throws Exception {
        try (InputStream in = OfficialSchemaDdlTest.class.getResourceAsStream(DDL_RESOURCE)) {
            assertNotNull(in, "找不到资源 " + DDL_RESOURCE);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** 从 CREATE TABLE 块里取列名（跳过 UNIQUE KEY / KEY / PRIMARY KEY 行）。 */
    private static Set<String> ddlColumns(String ddl, String table) {
        String marker = "CREATE TABLE IF NOT EXISTS " + table + " (";
        int start = ddl.indexOf(marker);
        assertTrue(start >= 0, "DDL 缺少建表语句: " + table);
        int end = ddl.indexOf(") ENGINE=", start);
        assertTrue(end > start, "建表语句没有正常结束: " + table);
        String block = ddl.substring(start + marker.length(), end);
        Set<String> cols = new LinkedHashSet<>();
        Matcher m = COLUMN_LINE.matcher(block);
        while (m.find()) {
            cols.add(m.group(1).toLowerCase(Locale.ROOT));
        }
        return cols;
    }

    private Set<String> entityColumns(String table) throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            Set<String> cols = readColumns(meta, table);
            if (cols.isEmpty()) {
                cols = readColumns(meta, table.toUpperCase(Locale.ROOT));
            }
            return cols;
        }
    }

    private static Set<String> readColumns(DatabaseMetaData meta, String table) throws Exception {
        Set<String> cols = new LinkedHashSet<>();
        try (ResultSet rs = meta.getColumns(null, null, table, null)) {
            while (rs.next()) {
                cols.add(rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
            }
        }
        return cols;
    }
}
