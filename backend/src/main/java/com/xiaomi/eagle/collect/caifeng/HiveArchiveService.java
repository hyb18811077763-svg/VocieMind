package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.collect.config.CollectV3Properties;
import com.xiaomi.eagle.collect.contract.CollectResultMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Hive 原始归档（确定性写入）。
 *
 * <p>归档单元 = 一次结果的一个分片，键为 {@code taskId:resultKey:chunkIndex}
 * （下面统一叫 archive_key）。归档表按 {@code (dt, batch_id, archive_key)} 三级分区，
 * 每个单元独占一个分区，写入用 {@code INSERT OVERWRITE ... PARTITION (...)}：
 * 同一个键写第二次只会覆盖自己那一份，不会追加出第二份。
 *
 * <p>为什么不用「唯一索引 + 追加写入」：MySQL 的唯一索引管不到 Hive 的追加，
 * 消费者超时重投或旧请求迟到都会多写一份。把幂等放进写入方式里才成立。
 *
 * <p>文件格式 TEXTFILE，字段分隔为默认 0x01，写入前清洗控制字符，
 * 避免一条评论里的换行把一行拆成两行。
 *
 * <p>每次操作现开连接、用完即关；所有调用都经过 {@link HiveCallGuard}，
 * 超时后消费线程不再被卡住。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class HiveArchiveService {

    /** 归档表：原始商品。 */
    public static final String TABLE_PRODUCT = "raw_product_archive";
    /** 归档表：原始评论。 */
    public static final String TABLE_COMMENT = "raw_comment_archive";

    private final CollectV3Properties properties;
    private final HiveCallGuard guard;

    /** 建库建表，幂等；失败后允许下次重试。旧版 (dt,batch_id) 两表保留，历史数据不动。 */
    public void ensureSchema() {
        guard.call("建表", abort -> {
            try (Connection conn = connect(abort); Statement st = conn.createStatement()) {
                String db = properties.getHive().getDatabase();
                st.execute("CREATE DATABASE IF NOT EXISTS " + db);
                st.execute("CREATE TABLE IF NOT EXISTS " + db + "." + TABLE_PRODUCT + " ("
                        + "task_id BIGINT, event_id STRING, result_key STRING, chunk_index INT, "
                        + "source STRING, source_product_id STRING, source_title STRING, "
                        + "collected_at STRING, payload STRING"
                        + ") PARTITIONED BY (dt STRING, batch_id BIGINT, archive_key STRING) STORED AS TEXTFILE");
                st.execute("CREATE TABLE IF NOT EXISTS " + db + "." + TABLE_COMMENT + " ("
                        + "task_id BIGINT, event_id STRING, result_key STRING, chunk_index INT, "
                        + "source STRING, source_product_id STRING, source_comment_id STRING, "
                        + "content STRING, publish_time STRING, score INT, collected_at STRING, raw_payload STRING"
                        + ") PARTITIONED BY (dt STRING, batch_id BIGINT, archive_key STRING) STORED AS TEXTFILE");
                return null;
            } catch (Exception e) {
                throw new IllegalStateException("Hive 归档表初始化失败: " + e.getMessage(), e);
            }
        });
    }

    /** 写入原始商品单元（整分区覆盖），返回写入行数。 */
    public int writeProductUnit(String dt, long batchId, String archiveKey, long taskId, String eventId,
                                String resultKey, int chunkIndex, String source, String sourceProductId,
                                String sourceTitle, String collectedAt, String payload) {
        return guard.call("写商品", abort -> {
            String values = "(" + taskId + ","
                    + lit(eventId) + ","
                    + lit(resultKey) + ","
                    + chunkIndex + ","
                    + lit(source) + ","
                    + lit(sourceProductId) + ","
                    + lit(sourceTitle) + ","
                    + lit(collectedAt) + ","
                    + lit(payload) + ")";
            return overwrite(TABLE_PRODUCT, dt, batchId, archiveKey, values, abort);
        });
    }

    /** 写入原始评论单元（整分区覆盖），返回写入行数。 */
    public int writeCommentUnit(String dt, long batchId, String archiveKey, long taskId, String eventId,
                                String resultKey, int chunkIndex, String source, String sourceProductId,
                                String collectedAt, List<CollectResultMessage.ResultComment> comments) {
        if (comments == null || comments.isEmpty()) {
            return 0;
        }
        return guard.call("写评论", abort -> {
            StringBuilder values = new StringBuilder();
            for (int i = 0; i < comments.size(); i++) {
                CollectResultMessage.ResultComment c = comments.get(i);
                if (i > 0) {
                    values.append(',');
                }
                values.append('(').append(taskId).append(',')
                        .append(lit(eventId)).append(',')
                        .append(lit(resultKey)).append(',')
                        .append(chunkIndex).append(',')
                        .append(lit(source)).append(',')
                        .append(lit(sourceProductId)).append(',')
                        .append(lit(c.sourceCommentId())).append(',')
                        .append(lit(c.content())).append(',')
                        .append(lit(c.publishTime())).append(',')
                        .append(c.score() == null ? "NULL" : String.valueOf(c.score())).append(',')
                        .append(lit(collectedAt)).append(',')
                        .append(lit(rawCommentPayload(c)))
                        .append(')');
            }
            return overwrite(TABLE_COMMENT, dt, batchId, archiveKey, values.toString(), abort);
        });
    }

    /** 单元行数：分区裁剪后是本地取数，毫秒级。 */
    public long countUnit(String table, String dt, long batchId, String archiveKey) {
        checkTable(table);
        return guard.call("统计 " + table, abort -> {
            String sql = "SELECT COUNT(*) FROM " + properties.getHive().getDatabase() + "." + table
                    + " WHERE " + partition(dt, batchId, archiveKey);
            try (Connection conn = connect(abort); Statement st = conn.createStatement()) {
                st.setQueryTimeout(Math.max(properties.getHive().getStatementTimeoutSeconds(), 30));
                try (ResultSet rs = st.executeQuery(sql)) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            } catch (Exception e) {
                throw new IllegalStateException("Hive 归档回查失败: " + e.getMessage(), e);
            }
        });
    }

    /** 单元内稳定明细 ID（评论的 source_comment_id），用于「按 ID 核对」而不只看条数。 */
    public List<String> commentIdsUnit(String dt, long batchId, String archiveKey) {
        return guard.call("读取评论明细", abort -> {
            String sql = "SELECT source_comment_id FROM " + properties.getHive().getDatabase() + "." + TABLE_COMMENT
                    + " WHERE " + partition(dt, batchId, archiveKey);
            List<String> ids = new ArrayList<>();
            try (Connection conn = connect(abort); Statement st = conn.createStatement()) {
                st.setQueryTimeout(Math.max(properties.getHive().getStatementTimeoutSeconds(), 30));
                try (ResultSet rs = st.executeQuery(sql)) {
                    while (rs.next()) {
                        ids.add(rs.getString(1));
                    }
                }
                return ids;
            } catch (Exception e) {
                throw new IllegalStateException("Hive 明细读取失败: " + e.getMessage(), e);
            }
        });
    }

    /** 连通性探测，供运维与启动自检使用。 */
    public boolean ping() {
        try {
            return Boolean.TRUE.equals(guard.call("连通性探测", abort -> {
                try (Connection conn = connect(abort); Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("SELECT 1")) {
                    return rs.next();
                } catch (Exception e) {
                    throw new IllegalStateException(e.getMessage(), e);
                }
            }));
        } catch (Exception e) {
            log.warn("Hive 不可用: {}", e.getMessage());
            return false;
        }
    }

    // ------------------------------------------------------------------ 内部

    /** 整分区覆盖写入：同一个 archive_key 重写只保留最后一次的内容。 */
    private int overwrite(String table, String dt, long batchId, String archiveKey, String values,
                          HiveCallGuard.Abort abort) {
        String db = properties.getHive().getDatabase();
        String sql = "INSERT OVERWRITE TABLE " + db + "." + table
                + " PARTITION (dt=" + lit(dt) + ", batch_id=" + batchId + ", archive_key=" + lit(archiveKey) + ")"
                + " VALUES " + values;
        try (Connection conn = connect(abort); Statement st = conn.createStatement()) {
            st.setQueryTimeout(Math.max(properties.getHive().getStatementTimeoutSeconds(), 30));
            st.execute(sql);
            int updated = st.getUpdateCount();
            return updated > 0 ? updated : -1;
        } catch (Exception e) {
            throw new IllegalStateException("Hive 写入 " + table + " 失败: " + e.getMessage(), e);
        }
    }

    private Connection connect(HiveCallGuard.Abort abort) throws Exception {
        Class.forName("org.apache.hive.jdbc.HiveDriver");
        DriverManager.setLoginTimeout(Math.max(properties.getHive().getConnectTimeoutMs() / 1000, 1));
        Connection conn = DriverManager.getConnection(properties.getHive().getUrl(),
                properties.getHive().getUser(), properties.getHive().getPassword());
        // 超时看门狗要靠它关连接：Thrift socket 没有读超时，close 是唯一能打断的办法
        abort.register(conn);
        // 简单投射/过滤走本地取数，别为了 COUNT 起一个分布式作业
        try (Statement st = conn.createStatement()) {
            st.execute("SET hive.fetch.task.conversion=more");
        } catch (Exception e) {
            log.warn("Hive 会话参数设置失败（不影响写入，只影响回查速度）: {}", e.getMessage());
        }
        return conn;
    }

    private static String partition(String dt, long batchId, String archiveKey) {
        return "dt=" + lit(dt) + " AND batch_id=" + batchId + " AND archive_key=" + lit(archiveKey);
    }

    private static void checkTable(String table) {
        if (!TABLE_PRODUCT.equals(table) && !TABLE_COMMENT.equals(table)) {
            throw new IllegalArgumentException("未知归档表: " + table);
        }
    }

    /** Hive 字符串字面量：单引号与反斜杠转义，换行/回车压成空格（TEXTFILE 以换行分行）。 */
    static String lit(String raw) {
        if (raw == null) {
            return "NULL";
        }
        String s = raw.replace("\\", "\\\\")
                .replace("'", "''")
                .replace("\r\n", " ")
                .replace("\n", " ")
                .replace("\r", " ");
        return "'" + s + "'";
    }

    /** 评论行的原始载荷（保留来源字段，便于下游重放解析）。 */
    static String rawCommentPayload(CollectResultMessage.ResultComment c) {
        String id = c.sourceCommentId() == null ? "" : c.sourceCommentId()
                .replace("\\", "\\\\").replace("\"", "'")
                .replace("\n", " ").replace("\r", " ");
        return "[{\"sourceCommentId\":\"" + id + "\"}]";
    }
}
