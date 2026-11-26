package com.xiaomi.eagle.official.es;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.official.projection.OfficialProjectionProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 官方通道的 ES 索引契约（mapping v2 + 索引命名）。
 *
 * <p>为什么不改 {@code ReviewIndexGateway.mappingJson()}：那个 mapping 已经被旧索引的
 * {@code dynamic:strict} 固化，改常量不会更新已存在的索引（规格 §10 第 14 条），
 * 而改旧网关的写入目标/版本语义会同时影响旧导入链路。本轮只<b>新增</b>物理索引：
 *
 * <pre>
 *   月度物理索引  eagle-mvp-reviews-official-v2[-sandbox]-yyyyMM
 *   读别名        eagle-mvp-reviews-official[-sandbox]  (指向全部月度索引)
 * </pre>
 *
 * <p>新增 4 个官方字段（officialKey / docKind / resultVersion / ingestBatchId）+ contentDigest：
 * strict 下少一个字段整条 bulk item 就 400，所以 mapping 与写入代码必须同批上线。
 */
@Component
public class OfficialEsIndexContract {

    private final ObjectMapper mapper = new ObjectMapper();
    private final OfficialProjectionProperties properties;

    public OfficialEsIndexContract(OfficialProjectionProperties properties) {
        this.properties = properties;
    }

    public String readTarget() {
        return properties.effectiveReadAlias();
    }

    public ObjectNode mapping() {
        ObjectNode root = mapper.createObjectNode();
        ObjectNode settings = root.putObject("settings");
        settings.put("number_of_shards", 1);
        settings.put("number_of_replicas", 0);
        settings.put("refresh_interval", "1s");

        ObjectNode mappings = root.putObject("mappings");
        mappings.put("dynamic", "strict");
        ObjectNode props = mappings.putObject("properties");
        keyword(props, "platformCommentId");
        keyword(props, "datasetKey");
        keyword(props, "batchNo");
        keyword(props, "industry");
        props.putObject("simulated").put("type", "boolean");
        keyword(props, "sku");
        for (String numeric : List.of("commentId", "productId", "brandId", "categoryId", "channelId")) {
            props.putObject(numeric).put("type", "long");
        }
        keyword(props, "moduleName");
        keyword(props, "source");
        props.putObject("sentiment").put("type", "integer");
        keyword(props, "sentimentLabel");
        props.putObject("score").put("type", "integer");
        props.putObject("publishTime").put("type", "date");
        keyword(props, "bizDate");
        ObjectNode content = props.putObject("content");
        content.put("type", "text");
        content.put("analyzer", "standard");
        content.putObject("fields").putObject("keyword").put("type", "keyword").put("ignore_above", 512);
        props.putObject("appended").put("type", "boolean");
        props.putObject("deleted").put("type", "boolean");
        props.putObject("docVersion").put("type", "long");

        ObjectNode tags = props.putObject("tags");
        tags.put("type", "nested");
        ObjectNode tagProps = tags.putObject("properties");
        tagProps.putObject("tagId").put("type", "long");
        keyword(tagProps, "name");
        tagProps.putObject("level").put("type", "integer");
        keyword(tagProps, "polarity");
        keyword(tagProps, "path");

        // ---- 官方通道新增字段（规格 §5.1）
        keyword(props, "officialKey");
        keyword(props, "docKind");
        props.putObject("resultVersion").put("type", "long");
        keyword(props, "ingestBatchId");
        keyword(props, "contentDigest");

        ObjectNode meta = mappings.putObject("_meta");
        meta.put("application", "eagle-mvp");
        meta.put("writeMode", "OFFICIAL");
        meta.put("schemaVersion", properties.getSchemaVersion());
        meta.put("indexPrefix", properties.effectiveIndexPrefix());
        return root;
    }

    private void keyword(ObjectNode props, String name) {
        props.putObject(name).put("type", "keyword");
    }
}
