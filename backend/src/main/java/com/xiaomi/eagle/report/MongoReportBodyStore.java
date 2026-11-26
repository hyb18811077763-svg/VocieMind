package com.xiaomi.eagle.report;

import com.mongodb.MongoException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.ReplaceOptions;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * MongoDB 正文存储（生产开关：{@code eagle.report.body-store=mongo}）。
 *
 * <p>时序图要求：MongoDB 写入成功且可读，才推进 MySQL 发布指针。所以这里
 * <ul>
 *   <li>写用 {@code replaceOne(upsert)}，以版本 ID 为 {@code _id}，重试天然幂等；</li>
 *   <li>写后立刻按 ID 读回校验，读不到就抛异常，发布事务回滚，指针不动；</li>
 *   <li>连接延迟建立：没有配 {@code mongodb-uri} 时不影响应用启动，只在真正发布时失败。</li>
 * </ul>
 *
 * <p>快照正文同样可以放进这个集合（{@code docType=snapshot}），首版快照仍留在关系库，
 * 因为校验与重试都要在事务里读它。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "eagle.report.body-store", havingValue = "mongo")
public class MongoReportBodyStore implements ReportBodyStore {

    private final String uri;
    private final String database;
    private final String collection;

    private volatile MongoClient client;

    public MongoReportBodyStore(@Value("${eagle.report.mongodb-uri:}") String uri,
                                @Value("${eagle.report.mongodb-database:eagle}") String database,
                                @Value("${eagle.report.mongodb-collection:report_bodies}") String collection) {
        this.uri = uri;
        this.database = database;
        this.collection = collection;
    }

    @Override
    public void write(ReportVersion version, String body) {
        String sha256 = ReportDigest.sha256(body);
        try {
            Document existing = collection().find(Filters.eq("_id", version.getId())).first();
            if (existing != null) {
                String stored = existing.getString("sha256");
                if (stored != null && !stored.equals(sha256)) {
                    // 同一版本被写入不同内容：绝不覆盖，交给调用方判冲突
                    throw new ReportContentConflictException("同一版本正文已存在不同内容 version="
                            + version.getId() + " existing=" + stored + " incoming=" + sha256);
                }
            }
            collection().replaceOne(Filters.and(Filters.eq("_id", version.getId()),
                            Filters.or(Filters.exists("sha256", false), Filters.eq("sha256", sha256))),
                    new Document("_id", version.getId())
                            .append("docType", "report")
                            .append("recordId", version.getRecordId())
                            .append("runId", version.getRunId())
                            .append("snapshotId", version.getSnapshotId())
                            .append("versionNo", version.getVersionNo())
                            .append("sha256", sha256)
                            .append("body", body),
                    new ReplaceOptions().upsert(true));
        } catch (MongoException e) {
            throw new IllegalStateException("MongoDB 正文写入失败 version=" + version.getId(), e);
        }
        // 写完必须读回：写成功但读不到，等于没写；读到的摘要也要对得上
        String stored;
        try {
            Document doc = collection().find(Filters.eq("_id", version.getId())).first();
            stored = doc == null ? null : doc.getString("sha256");
        } catch (MongoException e) {
            log.warn("mongo read-back failed version={} err={}", version.getId(), e.getMessage());
            stored = null;
        }
        if (stored == null) {
            throw new IllegalStateException("MongoDB 正文写入后不可读 version=" + version.getId());
        }
        if (!sha256.equals(stored)) {
            throw new IllegalStateException("MongoDB 正文写入后摘要不一致 version=" + version.getId());
        }
    }

    @Override
    public String read(ReportVersion version) {
        try {
            Document doc = collection().find(Filters.eq("_id", version.getId())).first();
            return doc == null ? null : doc.getString("body");
        } catch (MongoException e) {
            log.warn("mongo read failed version={} err={}", version.getId(), e.getMessage());
            return null;
        }
    }

    @Override
    public String kind() {
        return "MONGO";
    }

    private MongoCollection<Document> collection() {
        if (uri == null || uri.isBlank()) {
            throw new IllegalStateException("未配置 eagle.report.mongodb-uri，无法写入报告正文");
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
