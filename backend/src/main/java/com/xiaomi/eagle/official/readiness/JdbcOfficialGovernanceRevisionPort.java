package com.xiaomi.eagle.official.readiness;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 从 {@code gov_run} 读最大已完成治理版本（Spark 治理任务每次成功运行登记一行 SUCCESS）。
 *
 * <p>表还没建 / 从未成功运行过时返回 {@code null}（无法核验 ≠ 版本 0）。
 * 连接类故障抛 {@link RuntimeException} 交给调用方降级成 UNKNOWN；
 * 「表不存在」（例如 H2 单测或尚未执行治理脚本的环境）按 null 处理，避免把「治理还没上线」
 * 误报成「存储挂了」。
 */
@Slf4j
@Component
public class JdbcOfficialGovernanceRevisionPort implements OfficialGovernanceRevisionPort {

    private static final String SQL =
            "select max(gov_version) from gov_run where status = 'SUCCESS'";

    private final JdbcTemplate jdbc;

    public JdbcOfficialGovernanceRevisionPort(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String currentRevision(String datasetKey) {
        try {
            Long version = jdbc.queryForObject(SQL, Long.class);
            return version == null ? null : version.toString();
        } catch (DataAccessException e) {
            if (missingTable(e)) {
                log.debug("official 就绪检查：gov_run 尚不存在，治理修订按未知处理: {}", e.getMessage());
                return null;
            }
            throw e;
        }
    }

    private static boolean missingTable(Throwable e) {
        for (Throwable current = e; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase();
                if (lower.contains("doesn't exist") || lower.contains("does not exist")
                        || lower.contains("not found") || lower.contains("undefined table")) {
                    return true;
                }
            }
        }
        return false;
    }
}
