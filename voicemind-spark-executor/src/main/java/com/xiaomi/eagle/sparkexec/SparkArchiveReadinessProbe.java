package com.xiaomi.eagle.sparkexec;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 采集归档水位探测器：提交 Spark 治理前先核对 {@code raw_capture}（或已归档采集批次）是否存在新数据，
 * 无新归档且未强制补跑时直接登记 {@code NO_NEW_ARCHIVES}，避免空耗 Spark 资源。
 */
@Slf4j
@Component
public class SparkArchiveReadinessProbe {

    private final JdbcTemplate jdbcTemplate;
    private final boolean probeMysqlArchives;

    public SparkArchiveReadinessProbe(
            JdbcTemplate jdbcTemplate,
            @Value("${voicemind.spark.probe-mysql-archives:true}") boolean probeMysqlArchives) {
        this.jdbcTemplate = jdbcTemplate;
        this.probeMysqlArchives = probeMysqlArchives;
    }

    public record ArchiveSnapshot(boolean hasArchives, String watermark) {
    }

    public ArchiveSnapshot currentWatermark() {
        if (!probeMysqlArchives || jdbcTemplate == null) {
            return new ArchiveSnapshot(true, "unprobed");
        }
        try {
            Long maxRawId = queryLongOrZero("SELECT COALESCE(MAX(id), 0) FROM raw_capture");
            Long totalRaw = queryLongOrZero("SELECT COUNT(1) FROM raw_capture");
            if (maxRawId <= 0 && totalRaw <= 0) {
                return new ArchiveSnapshot(false, "raw:0:0");
            }
            return new ArchiveSnapshot(true, "raw:" + maxRawId + ":" + totalRaw);
        } catch (Exception e) {
            // 测试库或独立库未建 raw_capture 时不误杀，交由脚本内的精确归档核对兜底
            log.debug("raw_capture watermark probe skipped: {}", e.getMessage());
            return new ArchiveSnapshot(true, "script-managed");
        }
    }

    private Long queryLongOrZero(String sql) {
        Long val = jdbcTemplate.queryForObject(sql, Long.class);
        return val == null ? 0L : val;
    }
}
