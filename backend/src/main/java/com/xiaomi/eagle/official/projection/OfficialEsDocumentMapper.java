package com.xiaomi.eagle.official.projection;

import com.xiaomi.eagle.official.OfficialDatasetKeys;
import com.xiaomi.eagle.official.OfficialNlpDtos;
import com.xiaomi.eagle.official.OfficialTimes;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mongo 文档 → ES 文档（官方通道专用）。
 *
 * <p>为什么不复用 {@code ReviewDocumentMapper}：那个从 {@code fact_comment_tag} 读标签，
 * 官方结论的标签只在 Mongo 里（上游直接给四级路径），复用会丢掉全部官方标签；
 * 而且它不知道 officialKey / resultVersion / ingestBatchId / contentDigest 这些新字段。
 *
 * <p>分区规则：按<b>原 publishTime</b> 的 Asia/Shanghai 月份落月度索引，
 * 不是按"投影时间"——否则补投历史数据会写进当月分区，按月查数就会漏。
 */
@Component
public class OfficialEsDocumentMapper {

    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyyMM");

    private final OfficialProjectionProperties properties;

    public OfficialEsDocumentMapper(OfficialProjectionProperties properties) {
        this.properties = properties;
    }

    /** 月度物理索引名：prefix-yyyyMM。publishTime 缺失时退回 bizDate，再退回当前月。 */
    public String indexOf(OfficialProjectionTask task) {
        String month = monthOf(task);
        return properties.effectiveIndexPrefix() + "-" + month;
    }

    /** Asia/Shanghai 月份（yyyyMM）；解析失败绝不抛异常，退回 bizDate / 当前月。 */
    public String monthOf(OfficialProjectionTask task) {
        LocalDateTime publish = OfficialTimes.parse(task.publishTime());
        if (publish == null && task.publishEpochMs() > 0) {
            publish = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(task.publishEpochMs()),
                    OfficialTimes.ZONE);
        }
        if (publish != null) {
            return MONTH.format(publish);
        }
        if (task.bizDate() != null && task.bizDate().length() >= 7) {
            return task.bizDate().substring(0, 4) + task.bizDate().substring(5, 7);
        }
        return MONTH.format(LocalDateTime.now(OfficialTimes.ZONE));
    }

    public OfficialEsDoc toDoc(OfficialProjectionTask task, long commentId) {
        long version = task.version();
        return new OfficialEsDoc(commentId, indexOf(task), version, digestOf(task), sourceOf(task, commentId));
    }

    /** 摘要：优先用 Mongo 的 payloadHash（接收时按内容算好的），没有则用内容+版本兜底。 */
    public String digestOf(OfficialProjectionTask task) {
        if (task.payloadHash() != null && !task.payloadHash().isBlank()) {
            return task.payloadHash();
        }
        return OfficialDatasetKeys.sha256Hex("official|" + task.officialKey() + "|" + task.resultVersion()
                + "|" + task.content());
    }

    /**
     * 完整 _source。字段集合必须与 {@code OfficialEsIndexContract} 的 mapping 完全一致：
     * {@code dynamic:strict} 下多一个字段整条 item 就 400（规格 §5.1 风险 1）。
     */
    public Map<String, Object> sourceOf(OfficialProjectionTask task, long commentId) {
        Map<String, Object> src = new LinkedHashMap<>();
        src.put("commentId", commentId);
        src.put("platformCommentId", task.platformCommentId());
        src.put("datasetKey", task.datasetKey());
        src.put("batchNo", task.batchNo());
        src.put("industry", task.industry());
        src.put("simulated", false);
        src.put("sku", task.sku());
        src.put("productId", null);
        src.put("brandId", null);
        src.put("categoryId", null);
        src.put("channelId", null);
        src.put("moduleName", null);
        src.put("source", task.source());
        src.put("sentiment", task.sentiment());
        src.put("sentimentLabel", task.sentimentLabel());
        src.put("score", task.score());
        src.put("publishTime", publishEpochMs(task));
        src.put("bizDate", task.bizDate());
        src.put("content", task.content());
        src.put("appended", false);
        src.put("deleted", false);
        src.put("docVersion", task.version());
        src.put("tags", tagSource(task.tags()));
        src.put("officialKey", task.officialKey());
        src.put("docKind", OfficialDatasetKeys.DOC_KIND);
        src.put("resultVersion", task.resultVersion());
        src.put("ingestBatchId", task.ingestBatchId());
        src.put("contentDigest", digestOf(task));
        return src;
    }

    private long publishEpochMs(OfficialProjectionTask task) {
        if (task.publishEpochMs() > 0) {
            return task.publishEpochMs();
        }
        LocalDateTime publish = OfficialTimes.parse(task.publishTime());
        if (publish != null) {
            return OfficialTimes.epochMs(publish);
        }
        LocalDate biz = task.bizDate() == null ? null : LocalDate.parse(task.bizDate());
        return biz == null ? 0L : OfficialTimes.epochMs(biz.atStartOfDay());
    }

    /**
     * 标签直接来自 Mongo。{@code tagId} 固定 -1：官方标签不一定在维表里，
     * 为了"维表缺失不丢标签"（规格 §3.6），宁可没有 tagId 也要保留 name/path。
     */
    private List<Map<String, Object>> tagSource(List<OfficialNlpDtos.TagItem> tags) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (tags == null) {
            return out;
        }
        for (OfficialNlpDtos.TagItem tag : tags) {
            if (tag == null || tag.name() == null) {
                continue;
            }
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("tagId", -1L);
            t.put("name", tag.name());
            t.put("level", tag.level() == null ? 0 : tag.level());
            t.put("polarity", tag.polarity() == null ? "NEUTRAL" : tag.polarity());
            t.put("path", tag.path() == null ? tag.name() : tag.path());
            out.add(t);
        }
        return out;
    }
}
