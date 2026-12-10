package com.xiaomi.eagle.ai.v2.spring;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;

/**
 * 统一使用数据库时钟：多副本机器的本地时钟可能有偏差，租约过期判断必须以共享库为准。
 * 查询失败时退回本机时钟，保证主链路不因读时钟失败而中断（记录告警）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiDatabaseClock {

    private final JdbcTemplate jdbcTemplate;

    public Instant now() {
        try {
            Timestamp ts = jdbcTemplate.queryForObject("select current_timestamp", Timestamp.class);
            return ts == null ? Instant.now() : ts.toInstant();
        } catch (RuntimeException e) {
            log.warn("ai.db clock unavailable, fallback local clock: {}", e.getMessage());
            return Instant.now();
        }
    }
}
