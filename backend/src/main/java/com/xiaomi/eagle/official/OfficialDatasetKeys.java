package com.xiaomi.eagle.official;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * 官方通道的键规则（唯一判定入口）。
 *
 * <p>三条键各有明确职责，不能互相替代：
 * <ul>
 *   <li>{@link #officialKeyOf}：Mongo {@code _id}，代表"这条评论的当前正式结果"，
 *       <b>与 resultVersion 无关</b>——改判是覆盖同一文档，版本写在 {@code nlp.resultVersion}；</li>
 *   <li>{@link #taskIdOf}：不可变同步任务 ID（一次结论一个），供 MQ 幂等与状态机使用；</li>
 *   <li>{@link #platformCommentIdOf}：MySQL 载体行 {@code fact_comment.platform_comment_id} 的幂等键，
 *       必须带 {@code off:} 前缀，否则会和 Excel 导入的同名评论撞唯一索引（规格 R5）。</li>
 * </ul>
 *
 * <p>{@code officialKey} 不含 SKU / 内容：上游修正 SKU 或改判都不能换身份，
 * 否则同一评论会在 Mongo 里裂成多份"当前结果"。
 */
public final class OfficialDatasetKeys {

    public static final String KEY_PREFIX = "off:";
    public static final String OFFICIAL_ENGINE = "nlp-official";
    public static final String DOC_KIND = "OFFICIAL_NLP";
    /** officialKey 里 hash 段的长度：source|sourceCommentId 的 sha256 前 16 位。 */
    private static final int HASH_LEN = 16;

    private OfficialDatasetKeys() {
    }

    /** 官方数据集判定：{@code ds:<industry>:official}。旧导入入口用这个拒绝写官方数据集。 */
    public static boolean isOfficial(String datasetKey) {
        if (datasetKey == null) {
            return false;
        }
        String v = datasetKey.trim();
        if (!v.startsWith("ds:") || !v.endsWith(":official")) {
            return false;
        }
        String industry = v.substring(3, v.length() - ":official".length());
        return !industry.isEmpty() && industry.indexOf(':') < 0 && !industry.contains(" ");
    }

    /** off:&lt;datasetKey&gt;:&lt;sha256(source|sourceCommentId)[0..16]&gt; —— 同一评论永远同 key。 */
    public static String officialKeyOf(String datasetKey, String source, String sourceCommentId) {
        String ds = require(datasetKey, "datasetKey");
        String s = normalizeSource(source);
        String cid = require(sourceCommentId, "sourceCommentId");
        String hash = sha256Hex(s + "|" + cid).substring(0, HASH_LEN);
        return KEY_PREFIX + ds + ":" + hash;
    }

    /** 每次新结论一个不可变 taskId：&lt;officialKey&gt;:v&lt;resultVersion&gt;。 */
    public static String taskIdOf(String officialKey, int resultVersion) {
        return require(officialKey, "officialKey") + ":v" + resultVersion;
    }

    /** MongoDB 主键 → 数据集键；officialKey 形如 off:&lt;datasetKey&gt;:&lt;hash&gt;，取倒数第二段之前。 */
    public static String datasetKeyOf(String officialKey) {
        String key = require(officialKey, "officialKey");
        int last = key.lastIndexOf(':');
        if (last <= KEY_PREFIX.length()) {
            throw new IllegalArgumentException("officialKey 格式不合法: " + officialKey);
        }
        return key.substring(KEY_PREFIX.length(), last);
    }

    /** 载体评论幂等键：off:&lt;source&gt;:&lt;sourceCommentId&gt;。 */
    public static String platformCommentIdOf(String source, String sourceCommentId) {
        return KEY_PREFIX + normalizeSource(source) + ":" + require(sourceCommentId, "sourceCommentId");
    }

    /** 写入 fact_comment.batch_no，按治理版本区分（同一评论不同治理版本可追溯）。 */
    public static String batchNoOf(int govVersion) {
        return "OFFICIAL-" + govVersion;
    }

    /** 稳定事件 ID：officialKey + resultVersion + payloadHash，重投同一内容必得同一 ID。 */
    public static String eventIdOf(String officialKey, int resultVersion, String payloadHash) {
        String hash = sha256Hex(officialKey + "|" + resultVersion + "|" + payloadHash);
        return "evt:" + hash.substring(0, 24);
    }

    public static String sha256Hex(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] out = md.digest((raw == null ? "" : raw).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (byte b : out) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static String normalizeSource(String source) {
        String v = require(source, "source").toLowerCase(Locale.ROOT);
        if (!v.matches("[a-z0-9_-]{1,40}")) {
            throw new IllegalArgumentException("source 只能是字母/数字/下划线/短横线: " + source);
        }
        return v;
    }

    private static String require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
        return value.trim();
    }
}
