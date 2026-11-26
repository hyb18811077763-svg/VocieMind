package com.xiaomi.eagle.official;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * payloadHash 规范化：同一份结论必须得到同一个摘要，否则"同版本重投"会被误判成冲突。
 *
 * <p>规范化规则（评审必须逐条对照）：
 * <ul>
 *   <li>只取业务字段，JSON 里多送的任何字段都不参与——上游加个 traceId 不该导致 CONFLICT；</li>
 *   <li>tags 按规范化字符串排序后参与摘要——标签数组顺序不是语义；</li>
 *   <li>字段用"长度前缀"拼接，避免 {@code a|b} 与 {@code a|b} 之类的拼接歧义；</li>
 *   <li>content 只 trim 首尾空白（传输带来的空白不改变语义），内部空白保留；</li>
 *   <li>版本号、批次号、接收时间不参与摘要——同一个结论被不同批次重投仍是同一个摘要。</li>
 * </ul>
 */
public final class OfficialPayloadHash {

    private static final String SEP = "\u001f";

    private OfficialPayloadHash() {
    }

    /** 单条结论摘要。入参必须是已规范化（sentiment/label 已自洽、时间已格式化）的值。 */
    public static String payloadHash(String sourceCommentId, String content, String sku, String publishTime,
                                     Integer score, int sentiment, String sentimentLabel,
                                     List<OfficialNlpDtos.TagItem> tags) {
        StringBuilder sb = new StringBuilder("official-item/v1");
        append(sb, sourceCommentId);
        append(sb, trim(content));
        append(sb, trim(sku));
        append(sb, publishTime);
        append(sb, score == null ? null : score.toString());
        append(sb, Integer.toString(sentiment));
        append(sb, trim(sentimentLabel));
        append(sb, tagsDigest(tags));
        return OfficialDatasetKeys.sha256Hex(sb.toString());
    }

    /**
     * 批次摘要：同 batchId 重投必须内容一致。
     *
     * <p>条目摘要排序后参与——上游重投时把 entries 顺序打乱不算内容变更；
     * 少一条/多一条/换内容则必然不同。
     */
    public static String batchHash(String datasetKey, String source, Integer govVersion, int resultVersion,
                                   List<String> itemHashes) {
        StringBuilder sb = new StringBuilder("official-batch/v1");
        append(sb, datasetKey);
        append(sb, source);
        append(sb, govVersion == null ? null : govVersion.toString());
        append(sb, Integer.toString(resultVersion));
        List<String> sorted = itemHashes == null ? List.of() : new ArrayList<>(itemHashes);
        sorted.sort(Comparator.naturalOrder());
        append(sb, String.join(",", sorted));
        return OfficialDatasetKeys.sha256Hex(sb.toString());
    }

    /** tags 的规范化摘要：排序 + 空标签剔除（上游多送一个空对象不改变结论）。 */
    public static String tagsDigest(List<OfficialNlpDtos.TagItem> tags) {
        if (tags == null || tags.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (OfficialNlpDtos.TagItem tag : tags) {
            if (tag == null || tag.name() == null || tag.name().isBlank()) {
                continue;
            }
            parts.add(canonicalTag(tag));
        }
        parts.sort(Comparator.naturalOrder());
        return String.join(SEP, parts);
    }

    public static String canonicalTag(OfficialNlpDtos.TagItem tag) {
        StringBuilder sb = new StringBuilder();
        append(sb, trim(tag.name()));
        append(sb, tag.level() == null ? "0" : tag.level().toString());
        append(sb, trim(tag.polarity()));
        append(sb, trim(tag.path()));
        return sb.toString();
    }

    /** 长度前缀，消除分隔符歧义："3:abc"。 */
    private static void append(StringBuilder sb, String value) {
        String v = value == null ? "" : value;
        sb.append(v.length()).append(':').append(v).append(SEP);
    }

    private static String trim(String v) {
        return v == null ? null : v.trim();
    }
}
