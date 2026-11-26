package com.xiaomi.eagle.report;

import com.mongodb.MongoBulkWriteException;
import com.mongodb.MongoException;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;

/**
 * MongoDB 不可变数据快照文档（生产实现，{@code eagle.report.body-store=mongo} 时启用）。
 *
 * <p>写入语义：
 * <ol>
 *   <li>以 {@code reportVersionId} 为 {@code _id}，{@code insertOne} 只写一次；</li>
 *   <li>重复写命中唯一键（E11000）时回读比 {@code sha256}：相同即幂等，不同即冲突；</li>
 *   <li>写上必须读回确认（写入确认），读不到按失败处理，发布事务不提交。</li>
 * </ol>
 *
 * <p>连接延迟建立：没有配置 {@code eagle.report.mongodb-uri} 时不影响应用启动，
 * 只在真正发布时失败——与正文存储的行为一致。
 */
@Slf4j
public class MongoSnapshotDocStore implements ReportSnapshotDocStore {

    private final String uri;
    private final String database;
    private final String collection;

    private volatile MongoClient client;

    public MongoSnapshotDocStore(String uri, String database, String collection) {
        this.uri = uri;
        this.database = database;
        this.collection = collection;
    }

    @Override
    public String putIfAbsent(String docId, String sha256, String body) {
        MongoCollection<Document> coll = collection();
        Document doc = new Document("_id", docId)
                .append("docType", "report_snapshot")
                .append("sha256", sha256)
                .append("body", body);
        try {
            coll.insertOne(doc);
        } catch (MongoWriteException e) {
            if (e.getError().getCode() == 11000) {
                return verifyExisting(coll, docId, sha256);
            }
            throw new IllegalStateException("MongoDB 快照写入失败 docId=" + docId, e);
        } catch (MongoBulkWriteException e) {
            throw new IllegalStateException("MongoDB 快照写入失败 docId=" + docId, e);
        } catch (MongoException e) {
            throw new IllegalStateException("MongoDB 快照写入失败 docId=" + docId, e);
        }
        // 写入确认：写成功但读不到，等于没写
        Document stored = coll.find(Filters.eq("_id", docId)).first();
        if (stored == null) {
            throw new IllegalStateException("MongoDB 快照写入后不可读 docId=" + docId);
        }
        if (!sha256.equals(stored.getString("sha256"))) {
            throw new IllegalStateException("MongoDB 快照写入后摘要不一致 docId=" + docId);
        }
        return sha256;
    }

    private String verifyExisting(MongoCollection<Document> coll, String docId, String sha256) {
        Document existing = coll.find(Filters.eq("_id", docId)).first();
        if (existing == null) {
            throw new IllegalStateException("MongoDB 快照冲突后不可读 docId=" + docId);
        }
        String stored = existing.getString("sha256");
        if (!sha256.equals(stored)) {
            throw new ReportContentConflictException("同一快照文档已存在不同内容 docId=" + docId
                    + " existing=" + stored + " incoming=" + sha256);
        }
        return stored;
    }

    @Override
    public String read(String docId) {
        try {
            Document doc = collection().find(Filters.eq("_id", docId)).first();
            return doc == null ? null : doc.getString("body");
        } catch (MongoException e) {
            log.warn("mongo snapshot read failed docId={} err={}", docId, e.getMessage());
            return null;
        }
    }

    @Override
    public String kind() {
        return "MONGO";
    }

    private MongoCollection<Document> collection() {
        if (uri == null || uri.isBlank()) {
            throw new IllegalStateException("未配置 eagle.report.mongodb-uri，无法写入报告快照");
        }
        if (client == null) {
            synchronized (this) {
                if (client == null) {
                    client = MongoClients.create(uri);
                }
            }
        }
        return client.getDatabase(database).getCollection(collection);
    }
}
