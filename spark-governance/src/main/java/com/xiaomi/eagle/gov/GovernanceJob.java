package com.xiaomi.eagle.gov;

import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SaveMode;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.api.java.UDF1;
import org.apache.spark.sql.api.java.UDF2;
import org.apache.spark.sql.expressions.Window;
import org.apache.spark.sql.expressions.WindowSpec;
import org.apache.spark.sql.types.DataTypes;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.apache.spark.sql.functions.*;

/**
 * 治理作业（L0～L4）：读 Hive 原始归档 → 治理 → 写治理结果（按治理版本分区）→ 登记进度与复核任务。
 *
 * <p>为什么是独立作业：治理是有状态批处理，跑在 Spark 里；在线接口只读结果，
 * 不把 Spark 依赖塞进 Spring Boot（计划书明确要求）。
 *
 * <p>为什么按「已核验归档」驱动而不是按发布时间：迟到、补采、批次乱序都会让发布时间与入库时间错位，
 * 只有 {@code collect_archive.status='VERIFIED'} 才是「这一份结果确实落好了」的证据；
 * 进度表 {@code gov_archive_progress} 用归档键做唯一键，重复运行天然幂等。
 *
 * <p>为什么 HS2 的元数据不直接用：本机 HiveServer2 是内嵌 Derby metastore，外部进程连不上 9083，
 * 所以 Spark 直接读 warehouse 里的表目录（同一套 dt/batch_id/archive_key 分区），
 * 治理结果写到 /opt/governance 再由 HS2 注册为外部表。
 */
public final class GovernanceJob {

    /** 规则版本：任何会改变治理结论的调整都必须 +1，便于回溯「这条结论是谁判的」。 */
    static final String RULE_VERSION = "gov-1.0.0";

    private static final DateTimeFormatter TS_OUT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String RISK_SKU_UNRESOLVED = "SKU_UNRESOLVED";
    private static final String RISK_TIME_MISSING = "PUBLISH_TIME_MISSING";
    private static final String RISK_OUT_OF_WINDOW = "OUT_OF_WINDOW";
    private static final String RISK_SCORE = "SCORE_INVALID";
    private static final String RISK_SIMILAR = "SIMILAR_TEXT";
    private static final String RISK_DUP = "DUPLICATE_IDENTITY";

    public static void main(String[] args) {
        Map<String, String> opt = parseArgs(args);
        String jdbcUrl = need(opt, "mysql.url");
        String user = need(opt, "mysql.user");
        String password = opt.getOrDefault("mysql.password", "");
        String rawDir = opt.getOrDefault("hive.raw-dir",
                "/opt/hive/data/warehouse/voicemind_collect.db/raw_comment_archive");
        String outRoot = opt.getOrDefault("gov.out-dir", "/opt/governance/gov_comment");
        String decisionRoot = opt.getOrDefault("gov.decision-dir", "/opt/governance/gov_decision");
        String master = opt.getOrDefault("spark.master", "local[2]");

        // Spark 的类加载器与系统类加载器不同，Class.forName 之后 DriverManager 仍可能说
        // 「No suitable driver」，必须显式 registerDriver 一次
        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
            java.sql.DriverManager.registerDriver(new com.mysql.cj.jdbc.Driver());
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("缺少 MySQL 驱动，请用 --jars 传入 mysql-connector-j", e);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("注册 MySQL 驱动失败: " + e.getMessage(), e);
        }

        try (Connection conn = DriverManager.getConnection(jdbcUrl, user, password)) {
            List<Archive> verified = verifiedArchives(conn);
            Map<String, String> progress = progressStatus(conn);
            Map<String, String> decisions = confirmedDecisions(conn);

            List<Archive> todo = new ArrayList<>();
            boolean force = "true".equalsIgnoreCase(opt.getOrDefault("force", "false"));
            for (Archive a : verified) {
                String st = progress.get(a.archiveKey);
                // force 是给「规则版本升级 / 本机重算」用的显式开关；平时只处理没处理过的
                if (force || st == null || "PENDING_REFLOW".equals(st) || "FAILED".equals(st)) {
                    todo.add(a);
                }
            }
            // 有未回流的人工结论时，即使没有新归档也要重算：结论本身就是一次输入变化
            if (todo.isEmpty() && decisions.isEmpty()) {
                log("NO_NEW_ARCHIVES 已核验归档 " + verified.size() + " 份都已处理，且没有待回流结论");
                return;
            }

            int govVersion = nextVersion(conn);
            String runKey = "gov-" + govVersion + "-" + UUID.randomUUID().toString().substring(0, 8);
            insertRun(conn, runKey, govVersion, verified.size());

            SparkSession spark = SparkSession.builder()
                    .appName("voicemind-governance")
                    .master(master)
                    .config("spark.ui.enabled", "false")
                    .config("spark.sql.session.timeZone", "Asia/Shanghai")
                    .config("spark.sql.shuffle.partitions", "4")
                    .getOrCreate();
            try {
                Dataset<Row> governed = govern(spark, rawDir, verified, decisions);
                Dataset<Row> output = governed
                        .withColumn("gov_version", lit(govVersion))
                        .select("archive_key", "task_id", "execution_version", "batch_id", "dt", "source",
                                "source_product_id", "source_comment_id", "content", "publish_time",
                                "publish_time_norm", "score", "collected_at", "sku", "dedupe_status",
                                "duplicate_of", "fingerprint", "simhash", "risk_flags", "gate",
                                "gate_reason", "rule_version", "gov_at", "gov_version");

                output.write().mode(SaveMode.Overwrite)
                        .partitionBy("gov_version")
                        .parquet(outRoot);

                if (!decisions.isEmpty()) {
                    writeDecisionSnapshot(conn, spark, decisionRoot, decisions.keySet(), govVersion);
                }

                Map<String, Long> counts = new HashMap<>();
                for (Row r : output.groupBy("gate").count().collectAsList()) {
                    counts.put(r.getString(0), r.getLong(1));
                }
                long reviewRows = counts.getOrDefault("REVIEW", 0L);
                long passRows = counts.getOrDefault("PASS", 0L);
                long rejectedRows = counts.getOrDefault("REJECTED", 0L);
                long dupRows = output.filter(col("dedupe_status").equalTo("DUP_SAME_IDENTITY")).count();
                long rawRows = output.count();

                List<Row> reviewList = output.filter(col("gate").equalTo("REVIEW"))
                        .select("archive_key", "task_id", "execution_version", "batch_id", "source",
                                "source_product_id", "source_comment_id", "sku", "content", "publish_time",
                                "risk_flags")
                        .collectAsList();
                int newReviews = upsertReviews(conn, reviewList);

                markArchivesProcessed(conn, verified, govVersion);
                markDecisionsApplied(conn, decisions.keySet(), govVersion);
            supersedeStaleReviews(conn, govVersion);
                finishRun(conn, runKey, govVersion, verified.size(), (int) rawRows, (int) passRows,
                        (int) reviewRows, (int) rejectedRows, (int) dupRows, newReviews);

                log("GOV_DONE version=" + govVersion + " archives=" + verified.size() + " raw=" + rawRows
                        + " pass=" + passRows + " review=" + reviewRows + " rejected=" + rejectedRows
                        + " dup=" + dupRows + " newReviews=" + newReviews + " out=" + outRoot);
            } catch (RuntimeException e) {
                finishRunFailed(conn, runKey, e.getMessage());
                throw e;
            } finally {
                spark.stop();
            }
        } catch (Exception e) {
            throw new IllegalStateException("治理作业失败: " + e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------- 治理主体

    private static Dataset<Row> govern(SparkSession spark, String rawDir, List<Archive> verified,
                                       Map<String, String> decisions) {
        // input_file_name() 返回的是 file: URI，路径里的 % 又被转义成 %25，
        // 所以归档键要解到稳定为止（最多三次），否则永远匹配不上台账里的 archive_key
        spark.udf().register("gov_decode", (UDF1<String, String>) s -> {
            if (s == null) {
                return null;
            }
            String cur = s;
            for (int i = 0; i < 3 && cur.contains("%"); i++) {
                String next = URLDecoder.decode(cur, StandardCharsets.UTF_8);
                if (next.equals(cur)) {
                    break;
                }
                cur = next;
            }
            return cur;
        }, DataTypes.StringType);
        spark.udf().register("gov_clean", (UDF1<String, String>) GovernanceJob::clean, DataTypes.StringType);
        spark.udf().register("gov_norm_ts", (UDF1<String, String>) GovernanceJob::normTime, DataTypes.StringType);
        spark.udf().register("gov_simhash", (UDF1<String, String>) GovernanceJob::simhash, DataTypes.StringType);
        spark.udf().register("gov_fp", (UDF2<String, String, String>) GovernanceJob::fingerprint, DataTypes.StringType);
        spark.udf().register("gov_hamming", (UDF2<String, String, Integer>) GovernanceJob::hamming, DataTypes.IntegerType);

        Set<String> allowed = new HashSet<>();
        for (Archive a : verified) {
            allowed.add(a.archiveKey);
        }

        Dataset<Row> parsed = spark.read().text(rawDir)
                .filter(col("value").isNotNull())
                // limit=-1 才保留尾部空字段；默认会吃掉空串，导致最后几列错位、整行被 size 过滤
                .select(split(col("value"), "\u0001", -1).as("f"), input_file_name().as("path"))
                .filter(size(col("f")).geq(12))
                .select(
                        expr("gov_decode(regexp_extract(path, 'archive_key=([^/]+)', 1))").as("archive_key"),
                        regexp_extract(col("path"), "batch_id=(\\d+)", 1).cast(DataTypes.LongType).as("path_batch_id"),
                        regexp_extract(col("path"), "dt=([0-9-]+)", 1).as("path_dt"),
                        col("f").getItem(0).cast(DataTypes.LongType).as("task_id"),
                        col("f").getItem(4).as("source"),
                        col("f").getItem(5).as("source_product_id"),
                        col("f").getItem(6).as("source_comment_id"),
                        col("f").getItem(7).as("content_raw"),
                        col("f").getItem(8).as("publish_time"),
                        col("f").getItem(9).cast(DataTypes.IntegerType).as("score"),
                        col("f").getItem(10).as("collected_at"));

        // 只治理已核验归档：warehouse 里可能残留未核验/失败尝试的分区
        List<String> allowedList = new ArrayList<>(allowed);
        parsed = parsed.filter(col("archive_key").isin(allowedList.toArray()));
        if (parsed.limit(1).count() == 0) {
            throw new IllegalStateException("已核验归档在 Hive 目录里找不到任何行，检查 raw-dir 与归档键");
        }
        // 执行版本来自归档台账，不从原始行猜：补偿后的 v2 归档必须能区分出来
        List<Row> meta = new ArrayList<>();
        for (Archive a : verified) {
            meta.add(org.apache.spark.sql.RowFactory.create(a.archiveKey, a.executionVersion, a.taskId, a.batchId));
        }
        Dataset<Row> archiveMeta = spark.createDataFrame(meta, new org.apache.spark.sql.types.StructType()
                .add("archive_key", DataTypes.StringType)
                .add("execution_version", DataTypes.IntegerType)
                .add("archive_task_id", DataTypes.LongType)
                .add("archive_batch_id", DataTypes.LongType));
        parsed = parsed.join(archiveMeta, "archive_key");

        Dataset<Row> cleaned = parsed
                .withColumn("content", callUDF("gov_clean", col("content_raw")))
                .withColumn("publish_time_norm", callUDF("gov_norm_ts", col("publish_time")))
                // collected_at 是 ISO offset（2026-11-25T13:06:45.93+08:00），用 try_to_timestamp 容忍格式差异：
                // 治理不该因为一条时间戳写歪就整批失败
                .withColumn("collected_ts", expr("try_to_timestamp(collected_at)"))
                .withColumn("publish_ts", expr("try_to_timestamp(publish_time_norm)"))
                .withColumn("fingerprint", callUDF("gov_fp", col("source"),
                        concat_ws("\u0001", col("source_comment_id"), col("content"))))
                .withColumn("simhash", callUDF("gov_simhash", col("content")))
                .withColumn("reject_reason",
                        when(col("source_comment_id").isNull().or(trim(col("source_comment_id")).equalTo("")),
                                lit("NO_IDENTITY"))
                        .when(col("content").isNull().or(length(col("content")).lt(4)), lit("EMPTY_OR_TOO_SHORT"))
                        .when(col("content").rlike("(?i)(加微信|加v信|加vx|代购|刷单|www\\.|https?://)"),
                                lit("SPAM_PATTERN"))
                        .otherwise(lit((String) null)));

        // L2 跨批次去重：同一个「来源 + 来源评论 ID」只留最早的一条，其余标重复但不删除
        WindowSpec identity = Window.partitionBy("source", "source_comment_id")
                .orderBy(col("collected_ts").asc_nulls_last(), col("archive_key").asc());
        Dataset<Row> ranked = cleaned
                .withColumn("rn", row_number().over(identity))
                .withColumn("first_archive", first("archive_key").over(identity))
                .withColumn("dedupe_status",
                        when(col("rn").gt(1), lit("DUP_SAME_IDENTITY")).otherwise(lit("UNIQUE")))
                .withColumn("duplicate_of",
                        when(col("rn").gt(1), col("first_archive")).otherwise(lit((String) null)));

        // SimHash 相近只作为线索：不同评论 ID 的同文/近似文本必须保留，交人工判断
        Dataset<Row> sh = ranked.select(col("source_comment_id").as("id"), col("simhash").as("h"),
                        substring(col("simhash"), 1, 4).as("p"))
                .filter(col("h").isNotNull()).distinct();
        Dataset<Row> near = sh.as("a")
                .join(sh.as("b"), col("a.p").equalTo(col("b.p")).and(col("a.id").notEqual(col("b.id"))))
                .filter(callUDF("gov_hamming", col("a.h"), col("b.h")).leq(3))
                .select(col("a.id").as("near_id")).distinct();

        // L3 SKU 关联：商品维表是唯一口径，关联不上就是风险而不是猜
        String jdbcUrl = System.getProperty("gov.mysql.url");
        Dataset<Row> dim = spark.read().format("jdbc")
                .option("url", jdbcUrl)
                .option("dbtable", "(select sku from dim_product where status is null or status <> 'DELETED') p")
                .option("driver", "com.mysql.cj.jdbc.Driver")
                .option("user", System.getProperty("gov.mysql.user"))
                .option("password", System.getProperty("gov.mysql.password", ""))
                .load()
                .select(col("sku").as("dim_sku"))
                .distinct();

        Dataset<Row> joined = ranked
                .join(near, ranked.col("source_comment_id").equalTo(near.col("near_id")), "left")
                .join(dim, ranked.col("source_product_id").equalTo(dim.col("dim_sku")), "left");

        // L4 风险判定：每一项都能说出「为什么可能是脏数据」，不确定的一律进复核
        // SIMILAR_TEXT 只是线索：不同身份的同文评论必须保留，仅凭文本不能把人推进复核队列
        Dataset<Row> risked = joined
                .withColumn("review_flags", concat_ws(",",
                        when(col("dim_sku").isNull(), lit(RISK_SKU_UNRESOLVED)),
                        when(col("publish_time_norm").isNull(), lit(RISK_TIME_MISSING)),
                        when(col("publish_ts").isNotNull().and(
                                        col("publish_ts").lt(date_sub(current_date(), 400))
                                                .or(col("publish_ts").gt(date_add(current_date(), 1)))),
                                lit(RISK_OUT_OF_WINDOW)),
                        when(col("score").isNull().or(col("score").lt(1)).or(col("score").gt(5)), lit(RISK_SCORE))))
                .withColumn("risk_flags", concat_ws(",",
                        when(col("review_flags").isNotNull().and(length(col("review_flags")).gt(0)),
                                col("review_flags")),
                        when(col("near_id").isNotNull(), lit(RISK_SIMILAR))))
                .withColumn("sku", col("dim_sku"))
                .withColumn("review_key", callUDF("gov_fp", col("archive_key"),
                        concat_ws("\u0001", col("source"), col("source_comment_id"))));

        // 人工结论回流：确认过的 SKU 在本轮生效，并把对应风险项摘掉
        if (!decisions.isEmpty()) {
            List<Row> rows = new ArrayList<>();
            for (Map.Entry<String, String> e : decisions.entrySet()) {
                rows.add(org.apache.spark.sql.RowFactory.create(e.getKey(), e.getValue()));
            }
            Dataset<Row> dec = spark.createDataFrame(rows, new org.apache.spark.sql.types.StructType()
                    .add("review_key", DataTypes.StringType).add("decision_sku", DataTypes.StringType));
            risked = risked.join(dec, "review_key", "left")
                    .withColumn("sku", coalesce(col("decision_sku"), col("sku")))
                    .withColumn("review_flags",
                            when(col("decision_sku").isNotNull(),
                                    trim(regexp_replace(regexp_replace(col("review_flags"),
                                            RISK_SKU_UNRESOLVED + ",", ""), "," + RISK_SKU_UNRESOLVED + "$", "")))
                                    .otherwise(col("review_flags")))
                    .withColumn("risk_flags",
                            when(col("decision_sku").isNotNull(),
                                    trim(regexp_replace(regexp_replace(col("risk_flags"),
                                            RISK_SKU_UNRESOLVED + ",", ""), "," + RISK_SKU_UNRESOLVED + "$", "")))
                                    .otherwise(col("risk_flags")))
                    .drop("decision_sku");
        }

        return risked
                .withColumn("batch_id", coalesce(col("archive_batch_id"), col("path_batch_id"), lit(0L)))
                .withColumn("tool_task_id", coalesce(col("archive_task_id"), col("task_id")))
                .withColumn("dt", col("path_dt"))
                .withColumn("risk_flags", when(col("risk_flags").isNull(), lit("")).otherwise(col("risk_flags")))
                .withColumn("review_flags", when(col("review_flags").isNull(), lit("")).otherwise(col("review_flags")))
                .withColumn("gate", when(col("reject_reason").isNotNull(), lit("REJECTED"))
                        .when(col("rn").gt(1), lit("DUPLICATE"))
                        .when(length(col("review_flags")).gt(0), lit("REVIEW"))
                        .otherwise(lit("PASS")))
                .withColumn("gate_reason", when(col("reject_reason").isNotNull(), col("reject_reason"))
                        .when(col("rn").gt(1), lit(RISK_DUP))
                        .otherwise(lit((String) null)))
                .withColumn("task_id", col("tool_task_id"))
                .withColumn("rule_version", lit(RULE_VERSION))
                .withColumn("gov_at", lit(LocalDateTime.now().format(TS_OUT)));
    }

    // ---------------------------------------------------------------- 文本工具

    /** L0：去控制字符/零宽字符、压缩空白；不做「改写内容」，原样保留语义。 */
    static String clean(String s) {
        if (s == null) {
            return null;
        }
        String t = s.replaceAll("[\\u0000-\\u001F\\u007F]", " ")
                .replaceAll("[\\u200B-\\u200D\\uFEFF]", "")
                .replaceAll("\\s+", " ")
                .trim();
        return t.isEmpty() ? null : t;
    }

    /** 发布时间归一：只认得出年月日时分秒的才归一，认不出就留空交复核，不猜。 */
    static String normTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String t = raw.trim().replace('T', ' ');
        String[] patterns = {"yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-MM-dd", "yyyy/MM/dd HH:mm:ss",
                "yyyy/MM/dd HH:mm", "yyyy/MM/dd"};
        for (String p : patterns) {
            try {
                LocalDateTime dt = p.contains("H")
                        ? LocalDateTime.parse(t, DateTimeFormatter.ofPattern(p))
                        : LocalDate.parse(t, DateTimeFormatter.ofPattern(p)).atStartOfDay();
                return dt.format(TS_OUT);
            } catch (RuntimeException ignored) {
                // 试下一种格式
            }
        }
        return null;
    }

    /** SimHash：按 2-gram 分片，中文短评论也能得到稳定指纹；只用于「相近」线索。 */
    static String simhash(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        String s = content.replaceAll("\\s+", "");
        int[] vector = new int[64];
        List<String> tokens = new ArrayList<>();
        if (s.length() <= 2) {
            tokens.add(s);
        } else {
            for (int i = 0; i + 2 <= s.length(); i++) {
                tokens.add(s.substring(i, i + 2));
            }
        }
        for (String token : tokens) {
            long h = md5Long(token);
            for (int b = 0; b < 64; b++) {
                vector[b] += ((h >>> b) & 1L) == 1L ? 1 : -1;
            }
        }
        long out = 0L;
        for (int b = 0; b < 64; b++) {
            if (vector[b] > 0) {
                out |= (1L << b);
            }
        }
        return String.format("%016x", out);
    }

    static int hamming(String a, String b) {
        if (a == null || b == null) {
            return 64;
        }
        return Long.bitCount(Long.parseUnsignedLong(a, 16) ^ Long.parseUnsignedLong(b, 16));
    }

    static String fingerprint(String a, String b) {
        return sha256((a == null ? "" : a) + "|" + (b == null ? "" : b));
    }

    private static long md5Long(String token) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(token.getBytes(StandardCharsets.UTF_8));
            long v = 0L;
            for (int i = 0; i < 8; i++) {
                v = (v << 8) | (d[i] & 0xFFL);
            }
            return v;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------- MySQL 台账

    private record Archive(String archiveKey, long taskId, int executionVersion, long batchId, String dt) {
    }

    private static List<Archive> verifiedArchives(Connection conn) throws Exception {
        List<Archive> list = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("select archive_key, task_id, execution_version, batch_id, dt "
                     + "from collect_archive where status = 'VERIFIED' order by id")) {
            while (rs.next()) {
                list.add(new Archive(rs.getString(1), rs.getLong(2), rs.getInt(3), rs.getLong(4), rs.getString(5)));
            }
        }
        return list;
    }

    private static Map<String, String> progressStatus(Connection conn) throws Exception {
        Map<String, String> map = new HashMap<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("select archive_key, status from gov_archive_progress")) {
            while (rs.next()) {
                map.put(rs.getString(1), rs.getString(2));
            }
        }
        return map;
    }

    private static Map<String, String> confirmedDecisions(Connection conn) throws Exception {
        Map<String, String> map = new LinkedHashMap<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("select review_key, decision_sku from gov_review "
                     + "where status = 'CONFIRMED' and decision_sku is not null")) {
            while (rs.next()) {
                map.put(rs.getString(1), rs.getString(2));
            }
        }
        return map;
    }

    private static int nextVersion(Connection conn) throws Exception {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("select coalesce(max(gov_version), 0) from gov_run")) {
            return rs.next() ? rs.getInt(1) + 1 : 1;
        }
    }

    private static void insertRun(Connection conn, String runKey, int version, int archives) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("insert into gov_run "
                + "(run_key, gov_version, archives, status, started_at) values (?,?,?,?,now())")) {
            ps.setString(1, runKey);
            ps.setInt(2, version);
            ps.setInt(3, archives);
            ps.setString(4, "RUNNING");
            ps.executeUpdate();
        }
    }

    private static void finishRun(Connection conn, String runKey, int version, int archives, int raw, int pass,
                                  int review, int rejected, int dup, int newReviews) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("update gov_run set archives=?, raw_rows=?, pass_rows=?, "
                + "review_rows=?, rejected_rows=?, dup_rows=?, status=?, note=?, finished_at=now() where run_key=?")) {
            ps.setInt(1, archives);
            ps.setInt(2, raw);
            ps.setInt(3, pass);
            ps.setInt(4, review);
            ps.setInt(5, rejected);
            ps.setInt(6, dup);
            ps.setString(7, "SUCCESS");
            ps.setString(8, "新复核任务 " + newReviews + " 条");
            ps.setString(9, runKey);
            ps.executeUpdate();
        }
    }

    private static void finishRunFailed(Connection conn, String runKey, String error) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(
                "update gov_run set status='FAILED', note=?, finished_at=now() where run_key=?")) {
            ps.setString(1, error == null ? "unknown" : error.substring(0, Math.min(300, error.length())));
            ps.setString(2, runKey);
            ps.executeUpdate();
        }
    }

    private static void markArchivesProcessed(Connection conn, List<Archive> archives, int version) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("insert into gov_archive_progress "
                + "(archive_key, task_id, execution_version, batch_id, dt, status, gov_version, attempts, updated_at) "
                + "values (?,?,?,?,?,'PROCESSED',?,1,now()) "
                + "on duplicate key update status='PROCESSED', gov_version=values(gov_version), "
                + "attempts=attempts+1, last_error=null, updated_at=now()")) {
            for (Archive a : archives) {
                ps.setString(1, a.archiveKey);
                ps.setLong(2, a.taskId);
                ps.setInt(3, a.executionVersion);
                ps.setLong(4, a.batchId);
                ps.setString(5, a.dt);
                ps.setInt(6, version);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    /** 新版本里已不再有风险的旧复核项作废，避免 Vue 上永远挂着「待处理」。
     *
     * <p>只作废 PENDING：CONFIRMED 走 APPLIED，SUPERSEDED 本身不再变更。
     * 依据是「本版本重新治理后该归档不再出现在风险集合里」，而不是按发布时间猜。
     */
    private static void supersedeStaleReviews(Connection conn, int version) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("update gov_review set status='SUPERSEDED', "
                + "applied_gov_version=?, updated_at=now() where status='PENDING' "
                + "and (gov_version is null or gov_version < ?)")) {
            ps.setInt(1, version);
            ps.setInt(2, version);
            int n = ps.executeUpdate();
            if (n > 0) {
                System.out.println("[GOV] SUPERSEDED_REVIEWS " + n);
            }
        }
    }

    private static int upsertReviews(Connection conn, List<Row> rows) throws Exception {
        if (rows.isEmpty()) {
            return 0;
        }
        int inserted = 0;
        try (PreparedStatement ps = conn.prepareStatement("insert ignore into gov_review "
                + "(review_key, archive_key, task_id, execution_version, batch_id, source, source_product_id, "
                + "source_comment_id, sku, content, publish_time, risk_flags, status, gov_version, created_at, updated_at) "
                + "values (?,?,?,?,?,?,?,?,?,?,?,?,'PENDING',?,now(),now())")) {
            for (Row r : rows) {
                String key = fingerprint(r.getAs("archive_key"),
                        r.getAs("source") + "\u0001" + r.getAs("source_comment_id"));
                ps.setString(1, key);
                ps.setString(2, r.getAs("archive_key"));
                ps.setObject(3, r.getAs("task_id"));
                ps.setInt(4, r.getAs("execution_version") == null ? 1 : r.getAs("execution_version"));
                ps.setObject(5, r.getAs("batch_id"));
                ps.setString(6, r.getAs("source"));
                ps.setString(7, r.getAs("source_product_id"));
                ps.setString(8, r.getAs("source_comment_id"));
                ps.setString(9, r.getAs("sku"));
                ps.setString(10, r.getAs("content"));
                ps.setString(11, r.getAs("publish_time"));
                ps.setString(12, r.getAs("risk_flags"));
                ps.setInt(13, 0);
                inserted += ps.executeUpdate();
            }
        }
        return inserted;
    }

    private static void markDecisionsApplied(Connection conn, Set<String> keys, int version) throws Exception {
        if (keys.isEmpty()) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement("update gov_review set status='APPLIED', "
                + "applied_gov_version=?, updated_at=now() where review_key=? and status='CONFIRMED'")) {
            for (String k : keys) {
                ps.setInt(1, version);
                ps.setString(2, k);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static void writeDecisionSnapshot(Connection conn, SparkSession spark, String root,
                                              Set<String> keys, int version) throws Exception {
        List<Row> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("select review_key, archive_key, source_comment_id, "
                + "decision_sku, risk_flags, decision_note, decided_by, decided_at from gov_review where review_key=?")) {
            for (String k : keys) {
                ps.setString(1, k);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        java.sql.Timestamp at = rs.getTimestamp(8);
                        rows.add(org.apache.spark.sql.RowFactory.create(rs.getString(1), rs.getString(2),
                                rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
                                rs.getString(7), at == null ? null : at.toLocalDateTime().format(TS_OUT)));
                    }
                }
            }
        }
        if (rows.isEmpty()) {
            return;
        }
        Dataset<Row> df = spark.createDataFrame(rows, new org.apache.spark.sql.types.StructType()
                .add("review_key", DataTypes.StringType).add("archive_key", DataTypes.StringType)
                .add("source_comment_id", DataTypes.StringType).add("sku", DataTypes.StringType)
                .add("risk_flags", DataTypes.StringType).add("decision_note", DataTypes.StringType)
                .add("decided_by", DataTypes.StringType).add("decided_at", DataTypes.StringType)
                .add("gov_version", DataTypes.IntegerType));
        df = df.withColumn("gov_version", lit(version));
        df.write().mode(SaveMode.Overwrite).partitionBy("gov_version").parquet(root);
    }

    // ---------------------------------------------------------------- 参数

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> map = new HashMap<>();
        for (String a : args) {
            int i = a.indexOf('=');
            if (i > 0) {
                String k = a.startsWith("--") ? a.substring(2, i) : a.substring(0, i);
                map.put(k, a.substring(i + 1));
            }
        }
        // Spark 里 JDBC 读取发生在 executor 侧，System property 是最省事的传递方式
        System.setProperty("gov.mysql.url", map.getOrDefault("mysql.url", ""));
        System.setProperty("gov.mysql.user", map.getOrDefault("mysql.user", ""));
        System.setProperty("gov.mysql.password", map.getOrDefault("mysql.password", ""));
        return map;
    }

    private static String need(Map<String, String> map, String key) {
        String v = map.get(key);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("缺少参数 --" + key);
        }
        return v;
    }

    private static void log(String msg) {
        System.out.println("[GOV] " + msg);
    }
}
