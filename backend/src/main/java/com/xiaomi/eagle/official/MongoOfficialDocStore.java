package com.xiaomi.eagle.official;

import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.result.UpdateResult;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * MongoDB 正式结果存储（集合 {@code official_nlp_docs}）。
 *
 * <p>为什么不用 Spring Data Mongo：与项目既有写法一致（{@code NlpPublishService} /
 * {@code MongoReportBodyStore} 都是裸 driver + 惰性客户端），且 Boot 的 Mongo 自动配置已被显式排除。
 *
 * <p>CAS 的坑（规格 §3.5 点名）：{@code upsert(true)} 配 {@code $lt("nlp.resultVersion", v)}
 * 时，文档存在但版本更高会 matched=0 且<b>不会</b>插入，还可能抛 11000。本实现不用"带条件的 upsert"：
 * 先 {@code findOne} 判存在，再决定 insert 还是条件 update，11000 交给上层重读。
 */
@Slf4j
@Component
public class MongoOfficialDocStore implements OfficialDocStore {

    private final OfficialNlpProperties properties;
    private volatile MongoClient client;
    private volatile boolean indexesReady;

    public MongoOfficialDocStore(OfficialNlpProperties properties) {
        this.properties = properties;
    }

    /** 幂等建索引；由接收侧在首次写入前调用一次（enabled=true 时）。 */
    @Override
    public void ensureIndexes() {
        if (indexesReady) {
            return;
        }
        synchronized (this) {
            if (indexesReady) {
                return;
            }
            doEnsureIndexes();
            indexesReady = true;
        }
    }

    private void doEnsureIndexes() {
        MongoCollection<Document> c = collection();
        c.createIndex(Indexes.compoundIndex(Indexes.ascending("datasetKey"), Indexes.ascending("bizDate")),
                new IndexOptions().name("idx_off_ds_day"));
        c.createIndex(Indexes.compoundIndex(Indexes.ascending("syncTask.state"), Indexes.ascending("syncTask.nextAttemptAt")),
                new IndexOptions().name("idx_off_task_due"));
        c.createIndex(Indexes.ascending("syncTask.leaseUntil"),
                new IndexOptions().name("idx_off_task_lease"));
        c.createIndex(Indexes.compoundIndex(Indexes.ascending("source"), Indexes.ascending("sourceCommentId")),
                new IndexOptions().name("idx_off_source_cid"));
    }

    @Override
    public Optional<OfficialNlpDoc> load(String officialKey) {
        if (!StringUtils.hasText(officialKey)) {
            return Optional.empty();
        }
        Document raw = collection().find(Filters.eq("_id", officialKey)).first();
        return Optional.ofNullable(raw).map(this::toDoc);
    }

    @Override
    public boolean insert(OfficialNlpDoc doc) {
        try {
            collection().insertOne(toDocument(doc));
            return true;
        } catch (MongoWriteException e) {
            int code = e.getError() == null ? 0 : e.getError().getCode();
            if (code == 11000) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public boolean replaceIfOlderThan(OfficialNlpDoc doc, int versionThreshold) {
        // 条件写在 filter 里：并发下只有"当前版本仍更小"的那一个能改成功
        UpdateResult result = collection().updateOne(
                Filters.and(Filters.eq("_id", doc.officialKey()),
                        Filters.lt("nlp.resultVersion", versionThreshold)),
                new Document("$set", businessFields(doc)),
                new UpdateOptions().upsert(false));
        return result.getModifiedCount() > 0;
    }

    // ---------------------------------------------------------------- 映射

    private Document toDocument(OfficialNlpDoc doc) {
        Document d = new Document("_id", doc.officialKey());
        d.putAll(businessFields(doc));
        return d;
    }

    /** 顶层业务字段（不含 _id）：insert 与 $set 共用一份，避免两处字段漂移。 */
    private Document businessFields(OfficialNlpDoc doc) {
        Document nlp = new Document("engine", OfficialDatasetKeys.OFFICIAL_ENGINE)
                .append("govVersion", doc.govVersion())
                .append("resultVersion", doc.resultVersion());
        Document syncTask = new Document("taskId", doc.taskId())
                .append("state", doc.state())
                .append("version", doc.syncVersion())
                .append("commentId", doc.commentId())
                .append("esDocId", doc.commentId() == null ? null : String.valueOf(doc.commentId()))
                .append("bizDate", doc.bizDate())
                .append("datasetKey", doc.datasetKey())
                .append("attempts", 0)
                .append("lastError", null)
                .append("nextAttemptAt", null)
                .append("leaseOwner", null)
                .append("leaseUntil", null)
                .append("projectedAt", null)
                .append("esVersion", null)
                .append("stale", false)
                .append("mqMsgId", null);

        List<Document> tags = new ArrayList<>();
        if (doc.tags() != null) {
            for (OfficialNlpDtos.TagItem tag : doc.tags()) {
                tags.add(new Document("name", tag.name())
                        .append("level", tag.level())
                        .append("polarity", tag.polarity())
                        .append("path", tag.path()));
            }
        }

        return new Document("officialKey", doc.officialKey())
                .append("datasetKey", doc.datasetKey())
                .append("industry", doc.industry())
                .append("simulated", false)
                .append("docKind", OfficialDatasetKeys.DOC_KIND)
                .append("source", doc.source())
                .append("sourceCommentId", doc.sourceCommentId())
                .append("platformCommentId", doc.platformCommentId())
                .append("batchNo", doc.batchNo())
                .append("sku", doc.sku())
                .append("content", doc.content())
                .append("publishTime", doc.publishTime())
                .append("publishEpochMs", doc.publishEpochMs())
                .append("bizDate", doc.bizDate())
                .append("sentiment", doc.sentiment())
                .append("sentimentLabel", doc.sentimentLabel())
                .append("quality", doc.quality())
                .append("score", doc.score())
                .append("tags", tags)
                .append("nlp", nlp)
                .append("payloadHash", doc.payloadHash())
                .append("ingestBatchId", doc.ingestBatchId())
                .append("receivedAt", doc.receivedAt())
                .append("updatedAt", doc.updatedAt())
                .append("syncTask", syncTask);
    }

    private OfficialNlpDoc toDoc(Document d) {
        Document nlp = d.get("nlp", Document.class);
        Document sync = d.get("syncTask", Document.class);
        List<OfficialNlpDtos.TagItem> tags = new ArrayList<>();
        List<Document> rawTags = d.getList("tags", Document.class, List.of());
        for (Document tag : rawTags) {
            tags.add(new OfficialNlpDtos.TagItem(str(tag, "name"), integer(tag, "level"),
                    str(tag, "polarity"), str(tag, "path")));
        }
        Number epoch = number(d, "publishEpochMs");
        return new OfficialNlpDoc(
                str(d, "officialKey") == null ? str(d, "_id") : str(d, "officialKey"),
                str(d, "datasetKey"),
                str(d, "industry"),
                str(d, "source"),
                str(d, "sourceCommentId"),
                str(d, "platformCommentId"),
                str(d, "batchNo"),
                str(d, "sku"),
                str(d, "content"),
                str(d, "publishTime"),
                epoch == null ? 0L : epoch.longValue(),
                str(d, "bizDate"),
                integer(d, "sentiment") == null ? 0 : integer(d, "sentiment"),
                str(d, "sentimentLabel"),
                str(d, "quality"),
                integer(d, "score"),
                tags,
                nlp == null || integer(nlp, "govVersion") == null ? 0 : integer(nlp, "govVersion"),
                nlp == null || integer(nlp, "resultVersion") == null ? 0 : integer(nlp, "resultVersion"),
                str(d, "payloadHash"),
                str(d, "ingestBatchId"),
                sync == null || number(sync, "version") == null ? 0L : number(sync, "version").longValue(),
                sync == null ? null : str(sync, "taskId"),
                sync == null ? null : str(sync, "state"),
                sync == null ? null : (number(sync, "commentId") == null ? null : number(sync, "commentId").longValue()),
                str(d, "receivedAt"),
                str(d, "updatedAt"));
    }

    private static String str(Document d, String key) {
        Object v = d.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private static Integer integer(Document d, String key) {
        Number n = number(d, key);
        return n == null ? null : n.intValue();
    }

    private static Number number(Document d, String key) {
        Object v = d == null ? null : d.get(key);
        return v instanceof Number n ? n : null;
    }

    // ---------------------------------------------------------------- 连接

    private MongoCollection<Document> collection() {
        if (client == null) {
            synchronized (this) {
                if (client == null) {
                    client = MongoClients.create(resolveUri());
                    log.info("official NLP mongo client created db={} collection={}",
                            properties.getMongodbDatabase(), properties.getMongodbCollection());
                }
            }
        }
        return client.getDatabase(properties.getMongodbDatabase())
                .getCollection(properties.getMongodbCollection());
    }

    private String resolveUri() {
        String uri = StringUtils.hasText(properties.getMongodbUri())
                ? properties.getMongodbUri()
                : System.getenv().getOrDefault("EAGLE_REPORT_MONGODB_URI", "");
        if (!StringUtils.hasText(uri)) {
            throw new OfficialStoreUnavailable(
                    "MongoDB 未配置（eagle.nlp.official.mongodb-uri / EAGLE_REPORT_MONGODB_URI）："
                            + "正式结果无真源可落，拒绝接收");
        }
        return uri;
    }

    @PreDestroy
    public void close() {
        MongoClient c = client;
        if (c != null) {
            try {
                c.close();
            } catch (RuntimeException e) {
                log.warn("关闭 official mongo client 失败: {}", e.getMessage());
            }
        }
    }
}
