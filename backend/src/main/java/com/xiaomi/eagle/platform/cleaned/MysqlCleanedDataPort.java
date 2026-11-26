package com.xiaomi.eagle.platform.cleaned;

import com.xiaomi.eagle.platform.PlatformProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 按需 JDBC 探测已导入的正式契约库 {@code eagle_beauty_demo}。
 * 不用第二套 Spring DataSource，避免启动时连不上 MySQL 把整个 MVP 拖垮。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MysqlCleanedDataPort implements CleanedDataPort {

    private final PlatformProperties properties;

    @Override
    public CleanedDbStatus status() {
        PlatformProperties.CleanedDb db = properties.getCleanedDb();
        if (db == null || !db.isEnabled()) {
            return CleanedDbStatus.builder()
                    .enabled(false)
                    .connected(false)
                    .note("清洗库探测已关闭，现有 H2 演示不受影响")
                    .build();
        }
        if (!StringUtils.hasText(db.getUrl())) {
            return CleanedDbStatus.builder()
                    .enabled(true)
                    .connected(false)
                    .error("未配置 eagle.platform.cleaned-db.url")
                    .build();
        }
        if (!StringUtils.hasText(db.getPassword())) {
            return CleanedDbStatus.builder()
                    .enabled(true)
                    .connected(false)
                    .database(databaseName(db.getUrl()))
                    .error("未配置 EAGLE_PLATFORM_DB_PASSWORD，已跳过连接")
                    .note("请在启动环境中注入密码，不要写入 application.yml")
                    .build();
        }

        String database = databaseName(db.getUrl());
        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
        } catch (ClassNotFoundException e) {
            return CleanedDbStatus.builder()
                    .enabled(true)
                    .connected(false)
                    .database(database)
                    .error("缺少 MySQL 驱动")
                    .build();
        }

        DriverManager.setLoginTimeout(3);
        try (Connection conn = DriverManager.getConnection(
                db.getUrl(), db.getUsername(), db.getPassword());
             Statement stmt = conn.createStatement()) {
            Long content = scalar(stmt, "SELECT COUNT(*) FROM content");
            Long product = scalar(stmt, "SELECT COUNT(*) FROM product");
            Long category = scalar(stmt, "SELECT COUNT(*) FROM category");
            Map<String, Long> quality = new LinkedHashMap<>();
            try (ResultSet rs = stmt.executeQuery(
                    "SELECT quality_level, COUNT(*) AS cnt FROM content GROUP BY quality_level")) {
                while (rs.next()) {
                    quality.put(rs.getString(1), rs.getLong(2));
                }
            }
            return CleanedDbStatus.builder()
                    .enabled(true)
                    .connected(true)
                    .database(database)
                    .contentCount(content)
                    .productCount(product)
                    .categoryCount(category)
                    .qualityLevels(quality)
                    .note("只读探测正式契约库，未改写数据，也未切换 MVP 主库")
                    .build();
        } catch (Exception e) {
            log.warn("cleaned-db probe failed type={}", e.getClass().getSimpleName());
            return CleanedDbStatus.builder()
                    .enabled(true)
                    .connected(false)
                    .database(database)
                    .error("连接失败：" + e.getClass().getSimpleName())
                    .note("请确认 mysql-standalone 已启动，且库名是 eagle_beauty_demo")
                    .build();
        }
    }

    private Long scalar(Statement stmt, String sql) throws Exception {
        try (ResultSet rs = stmt.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    private String databaseName(String url) {
        if (url == null) {
            return null;
        }
        String rest = url;
        int scheme = rest.indexOf("://");
        if (scheme >= 0) {
            rest = rest.substring(scheme + 3);
        }
        int slash = rest.indexOf('/');
        if (slash < 0) {
            return null;
        }
        String name = rest.substring(slash + 1);
        int q = name.indexOf('?');
        return q >= 0 ? name.substring(0, q) : name;
    }
}
