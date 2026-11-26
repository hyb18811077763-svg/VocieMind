package com.xiaomi.eagle.official.projection;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.client.result.UpdateResult;
import com.xiaomi.eagle.official.OfficialNlpDtos;
import com.xiaomi.eagle.official.OfficialNlpProperties;
import com.xiaomi.eagle.official.OfficialStoreUnavailable;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@link OfficialProjectionStore} 的 MongoDB 实现（集合 {@code official_nlp_docs}）。
 *
 * <p>为什么这里自己拿一个客户端：项目里 {@code MongoReportBodyStore} / {@code NlpPublishService}
 * 都是"惰性 + 私有 volatile"，本轮不允许改它们，也不允许引入 Spring Data Mongo；
 * 共用客户端需要改 5A 类，代价比多一个连接池大（已在上线清单里记为已知项）。
 *
 * <p>所有写操作都是<b>条件更新</b>（filter 里带 taskId + version + claimId），
 * 这是"抢占互斥"和"迟到消费者不打回状态"的唯一来源。
 */
@Slf4j
@Component
public class MongoOfficialProjectionStore implements OfficialProjectionStore {

    private final OfficialNlpProperties properties;
    private volatile MongoClient client;

    public MongoOfficialProjectionStore(OfficialNlpProperties properties) {
        this.properties = properties;
    }

    // ---------------------------------------------------------------- 读

    @Override
    public Optional<OfficialProjectionTask> find(String officialKey) {
        if (!StringUtils.hasText(officialKey)) {
            return Optional.empty();
        }
        return Optional.ofNullable(collection().find(Filters.eq("_id", officialKey)).first())
                .map(this::toTask);
    }

    @Override
    public List<OfficialProjectionTask> findByKeys(Collection<String> officialKeys) {
        if (officialKeys == null || officialKeys.isEmpty()) {
            return List.of();
        }
        Map<String, OfficialProjectionTask> found = new LinkedHashMap<>();
        for (Document doc : collection().find(Filters.in("_id", officialKeys)).limit(officialKeys.size())) {
            OfficialProjectionTask task = toTask(doc);
            found.put(task.officialKey(), task);
        }
        // 保持入参顺序：批处理的下游（载体/ES 文档）顺序稳定，排障日志才可读
        List<OfficialProjectionTask> out = new ArrayList<>(found.size());
        for (String key : officialKeys) {
            OfficialProjectionTask task = found.get(key);
            if (task != null) {
                out.add(task);
            }
        }
        return out;
    }

    @Override
    public Optional<OfficialProjectionTask> findByTaskId(String taskId) {
        if (!StringUtils.hasText(taskId)) {
            return Optional.empty();
        }
        return Optional.ofNullable(collection().find(Filters.eq("syncTask.taskId", taskId)).first())
                .map(this::toTask);
    }

    @Override
    public List<OfficialProjectionTask> findDue(long nowMs, int limit) {
        Bson due = Filters.or(Filters.eq("syncTask.nextAttemptAt", null),
                Filters.lte("syncTask.nextAttemptAt", nowMs));
        Bson filter = Filters.or(
                Filters.and(Filters.eq("syncTask.state", OfficialProjectionStates.PENDING), due),
                Filters.and(Filters.eq("syncTask.state", OfficialProjectionStates.FAILED),
                        Filters.ne("syncTask.retryable", false), due),
                Filters.and(Filters.eq("syncTask.state", OfficialProjectionStates.CLAIMED),
                        Filters.lte("syncTask.leaseUntil", nowMs)));
        List<OfficialProjectionTask> out = new ArrayList<>();
        for (Document doc : collection().find(filter)
                .sort(Sorts.ascending("syncTask.nextAttemptAt", "updatedAt"))
                .limit(Math.max(1, limit))) {
            out.add(toTask(doc));
        }
        return out;
    }

    // ---------------------------------------------------------------- CAS 写

    @Override
    public Claim claim(String officialKey, String taskId, long expectedVersion, String claimId,
                       long leaseUntilMs, int maxAttempts, long nowMs) {
        if (!StringUtils.hasText(officialKey) || !StringUtils.hasText(taskId) || !StringUtils.hasText(claimId)) {
            return Claim.NOT_FOUND;
        }
        Bson due = Filters.or(Filters.eq("syncTask.nextAttemptAt", null),
                Filters.lte("syncTask.nextAttemptAt", nowMs));
        Bson claimable = Filters.or(
                Filters.and(Filters.eq("syncTask.state", OfficialProjectionStates.PENDING), due),
                Filters.and(Filters.eq("syncTask.state", OfficialProjectionStates.FAILED),
                        Filters.ne("syncTask.retryable", false),
                        Filters.lt("syncTask.attempts", Math.max(1, maxAttempts)), due),
                Filters.and(Filters.eq("syncTask.state", OfficialProjectionStates.CLAIMED),
                        Filters.or(Filters.lte("syncTask.leaseUntil", nowMs),
                                Filters.eq("syncTask.claimId", claimId),
                                // 【仅兼容历史数据】旧版本的通知器会先把文档置成 CLAIMED 并挂
                                // off-notifier-* 租约（真机踩过：两条任务卡在 PROJ_CLAIMED、ES 404）。
                                // 新流程的发送资格在 sendClaimId 上，不会再产生这类状态；
                                // 这里保留只是为了让存量的 off-notifier-* 文档（含 leaseUntil 为空的老数据）
                                // 仍能被投影器接管，不被永久锁死。
                                Filters.regex("syncTask.claimId", "^off-notifier-"))));
        Bson filter = Filters.and(
                Filters.eq("_id", officialKey),
                Filters.eq("syncTask.taskId", taskId),
                Filters.gte("syncTask.version", expectedVersion),
                claimable);
        Bson update = Updates.combine(
                Updates.set("syncTask.state", OfficialProjectionStates.CLAIMED),
                Updates.set("syncTask.claimId", claimId),
                Updates.set("syncTask.leaseOwner", claimId),
                Updates.set("syncTask.leaseUntil", leaseUntilMs),
                Updates.set("syncTask.updatedAt", nowMs),
                Updates.set("updatedAt", nowMs));
        UpdateResult result = collection().updateOne(filter, update, new UpdateOptions().upsert(false));
        if (result.getModifiedCount() > 0) {
            return Claim.CLAIMED;
        }
        return diagnose(officialKey, taskId, expectedVersion, nowMs);
    }

    /** 抢不到时给出"为什么"，避免把永久失败当成并发竞争。 */
    private Claim diagnose(String officialKey, String taskId, long expectedVersion, long nowMs) {
        Document raw = collection().find(Filters.eq("_id", officialKey)).first();
        if (raw == null) {
            return Claim.NOT_FOUND;
        }
        OfficialProjectionTask task = toTask(raw);
        String state = task.state();
        if (OfficialProjectionStates.PROJECTED.equals(state)) {
            return Claim.DONE;
        }
        if (!java.util.Objects.equals(task.taskId(), taskId)
                || task.version() < expectedVersion) {
            return Claim.VERSION_MOVED;
        }
        if (OfficialProjectionStates.CLAIMED.equals(state)) {
            Long lease = task.task() == null ? null : task.task().leaseUntil();
            return lease == null || lease > nowMs ? Claim.HELD_BY_OTHER : Claim.NOT_CLAIMABLE;
        }
        return Claim.NOT_CLAIMABLE;
    }

    // ------------------------------------------------- 发送资格（与投影租约隔离）

    /**
     * 只占发送资格：条件更新里<b>没有 state=CLAIMED</b>，也不写 claimId/leaseUntil。
     *
     * <p>可占条件 = 无同步义务已排除（PROJECTED / PROJ_QUARANTINED）且
     * 「PENDING 或 从未发过 或 上一手发送租约已过期 或 就是自己」。
     */
    @Override
    public boolean claimDispatch(String officialKey, String taskId, long version, String sendToken,
                                 long leaseUntilMs, long nowMs) {
        if (!StringUtils.hasText(officialKey) || !StringUtils.hasText(taskId) || !StringUtils.hasText(sendToken)) {
            return false;
        }
        // 只占发送槽：state=PENDING 只能说明"还有活干"，并不代表没有别人正在发；
        // 两者混成一件就是上轮事故（通知器把文档写成 PROJ_CLAIMED，投影器无事可做而消息丢失）。
        // 因此"发送槽空着（或已过期 / 就是自己）"是独立的必要条件。
        Bson sendSlotFree = Filters.or(
                Filters.eq("syncTask.sendClaimId", null),       // 空着（含历史文档缺该字段）
                Filters.lte("syncTask.sendLeaseUntil", nowMs),  // 上一个发送者已超时
                Filters.eq("syncTask.sendClaimId", sendToken)); // 自己重入续租
        Bson filter = Filters.and(
                Filters.eq("_id", officialKey),
                Filters.eq("syncTask.taskId", taskId),
                Filters.eq("syncTask.version", version),
                Filters.nin("syncTask.state", OfficialProjectionStates.PROJECTED,
                        OfficialProjectionStates.QUARANTINED),
                sendSlotFree);
        Bson update = Updates.combine(
                Updates.set("syncTask.sendClaimId", sendToken),
                Updates.set("syncTask.sendLeaseUntil", leaseUntilMs),
                Updates.set("syncTask.sendVersion", version),
                Updates.set("syncTask.sendToken", sendToken),
                Updates.set("syncTask.updatedAt", nowMs),
                Updates.set("updatedAt", nowMs));
        return collection().updateOne(filter, update, new UpdateOptions().upsert(false))
                .getModifiedCount() > 0;
    }

    @Override
    public boolean markDispatched(String officialKey, String taskId, long version, String sendToken,
                                  String mqMsgId, long nowMs) {
        // 版本必须严格相等：旧回执代表旧版本已发，写进新版本会掩盖"新版没发"
        Bson filter = Filters.and(
                Filters.eq("_id", officialKey),
                Filters.eq("syncTask.taskId", taskId),
                Filters.eq("syncTask.version", version),
                Filters.eq("syncTask.sendVersion", version),
                Filters.eq("syncTask.sendClaimId", sendToken));
        Bson update = Updates.combine(
                Updates.set("syncTask.mqMsgId", mqMsgId),
                Updates.set("syncTask.dispatchedAt", nowMs),
                Updates.max("syncTask.notifiedVersion", version),
                Updates.set("syncTask.sendClaimId", null),
                Updates.set("syncTask.sendLeaseUntil", null),
                Updates.set("syncTask.sendVersion", null),
                Updates.set("syncTask.sendToken", null),
                Updates.set("syncTask.updatedAt", nowMs),
                Updates.set("updatedAt", nowMs));
        return collection().updateOne(filter, update, new UpdateOptions().upsert(false))
                .getModifiedCount() > 0;
    }

    @Override
    public boolean releaseDispatch(String officialKey, String taskId, long version, String sendToken, long nowMs) {
        Bson filter = Filters.and(
                Filters.eq("_id", officialKey),
                Filters.eq("syncTask.taskId", taskId),
                Filters.eq("syncTask.version", version),
                Filters.eq("syncTask.sendClaimId", sendToken));
        Bson update = Updates.combine(
                Updates.set("syncTask.sendClaimId", null),
                Updates.set("syncTask.sendLeaseUntil", null),
                Updates.set("syncTask.sendVersion", null),
                Updates.set("syncTask.sendToken", null),
                Updates.set("syncTask.updatedAt", nowMs),
                Updates.set("updatedAt", nowMs));
        return collection().updateOne(filter, update, new UpdateOptions().upsert(false))
                .getModifiedCount() > 0;
    }

    @Override
    public boolean markProjected(String officialKey, String taskId, String claimId, long version,
                                 Long commentId, Long esVersion, boolean stale, long nowMs) {
        Bson filter = Filters.and(
                Filters.eq("_id", officialKey),
                Filters.eq("syncTask.taskId", taskId),
                Filters.eq("syncTask.claimId", claimId),
                Filters.eq("syncTask.version", version),
                Filters.eq("syncTask.state", OfficialProjectionStates.CLAIMED));
        List<Bson> sets = new ArrayList<>(List.of(
                Updates.set("syncTask.state", OfficialProjectionStates.PROJECTED),
                Updates.set("syncTask.projectedAt", nowMs),
                Updates.set("syncTask.esVersion", esVersion),
                Updates.set("syncTask.stale", stale),
                Updates.set("syncTask.lastError", null),
                Updates.set("syncTask.nextAttemptAt", null),
                Updates.set("syncTask.leaseOwner", null),
                Updates.set("syncTask.leaseUntil", null),
                Updates.set("syncTask.claimId", null),
                Updates.set("syncTask.retryable", true),
                Updates.set("syncTask.updatedAt", nowMs),
                Updates.set("updatedAt", nowMs)));
        if (commentId != null) {
            sets.add(Updates.set("syncTask.commentId", commentId));
            sets.add(Updates.set("syncTask.esDocId", String.valueOf(commentId)));
        }
        return collection().updateOne(filter, Updates.combine(sets)).getModifiedCount() > 0;
    }

    @Override
    public boolean markFailedAttempt(String officialKey, String taskId, String claimId, long version,
                                     int newAttempts, String error, boolean permanent,
                                     long nextAttemptAtMs, long nowMs) {
        boolean terminal = permanent || nextAttemptAtMs <= 0;
        Bson filter = Filters.and(
                Filters.eq("_id", officialKey),
                Filters.eq("syncTask.taskId", taskId),
                Filters.eq("syncTask.claimId", claimId),
                Filters.eq("syncTask.version", version),
                Filters.eq("syncTask.state", OfficialProjectionStates.CLAIMED));
        Bson update = Updates.combine(
                Updates.set("syncTask.state", terminal ? OfficialProjectionStates.FAILED
                        : OfficialProjectionStates.PENDING),
                Updates.set("syncTask.attempts", newAttempts),
                Updates.set("syncTask.lastError", error),
                Updates.set("syncTask.nextAttemptAt", terminal ? null : nextAttemptAtMs),
                Updates.set("syncTask.retryable", !permanent),
                Updates.set("syncTask.leaseOwner", null),
                Updates.set("syncTask.leaseUntil", null),
                Updates.set("syncTask.claimId", null),
                Updates.set("syncTask.updatedAt", nowMs),
                Updates.set("updatedAt", nowMs));
        return collection().updateOne(filter, update).getModifiedCount() > 0;
    }

    @Override
    public boolean quarantine(String officialKey, String taskId, String claimId, long version,
                              String reason, long nowMs) {
        Bson filter = Filters.and(
                Filters.eq("_id", officialKey),
                Filters.eq("syncTask.taskId", taskId),
                Filters.eq("syncTask.claimId", claimId),
                Filters.eq("syncTask.version", version),
                Filters.eq("syncTask.state", OfficialProjectionStates.CLAIMED));
        Bson update = Updates.combine(
                Updates.set("syncTask.state", OfficialProjectionStates.QUARANTINED),
                Updates.set("syncTask.lastError", reason),
                Updates.set("syncTask.retryable", false),
                Updates.set("syncTask.nextAttemptAt", null),
                Updates.set("syncTask.leaseOwner", null),
                Updates.set("syncTask.leaseUntil", null),
                Updates.set("syncTask.claimId", null),
                Updates.set("syncTask.updatedAt", nowMs),
                Updates.set("updatedAt", nowMs));
        return collection().updateOne(filter, update).getModifiedCount() > 0;
    }

    @Override
    public boolean recordDispatch(String officialKey, String taskId, long version, String mqMsgId, long nowMs) {
        // 只写回执字段：state / version 一律不碰（消费可能已经先完成）
        Bson filter = Filters.and(
                Filters.eq("_id", officialKey),
                Filters.eq("syncTask.taskId", taskId),
                Filters.lte("syncTask.version", version),
                Filters.in("syncTask.state", OfficialProjectionStates.PENDING,
                        OfficialProjectionStates.CLAIMED));
        Bson update = Updates.combine(
                Updates.set("syncTask.mqMsgId", mqMsgId),
                Updates.set("syncTask.dispatchedAt", nowMs),
                Updates.max("syncTask.notifiedVersion", version),
                Updates.set("syncTask.updatedAt", nowMs),
                Updates.set("updatedAt", nowMs));
        return collection().updateOne(filter, update).getModifiedCount() > 0;
    }

    @Override
    public boolean requeue(String officialKey, String expectedTaskId, long expectedVersion,
                           String operator, String reason, long nowMs) {
        Bson filter = Filters.and(
                Filters.eq("_id", officialKey),
                Filters.eq("syncTask.taskId", expectedTaskId),
                Filters.eq("syncTask.version", expectedVersion));
        Bson update = Updates.combine(
                Updates.set("syncTask.state", OfficialProjectionStates.PENDING),
                Updates.set("syncTask.attempts", 0),
                Updates.set("syncTask.retryable", true),
                Updates.set("syncTask.nextAttemptAt", nowMs),
                Updates.set("syncTask.lastError", "requeue by " + operator + ": " + reason),
                Updates.set("syncTask.leaseOwner", null),
                Updates.set("syncTask.leaseUntil", null),
                Updates.set("syncTask.claimId", null),
                Updates.set("syncTask.updatedAt", nowMs),
                Updates.set("updatedAt", nowMs));
        return collection().updateOne(filter, update).getModifiedCount() > 0;
    }

    // ---------------------------------------------------------------- 视图

    @Override
    public List<OfficialProjectionTask> browse(String datasetKey, String state, int limit) {
        List<Bson> filters = new ArrayList<>();
        if (StringUtils.hasText(datasetKey)) {
            filters.add(Filters.eq("datasetKey", datasetKey));
        }
        if (StringUtils.hasText(state)) {
            filters.add(Filters.eq("syncTask.state", state));
        }
        Bson filter = filters.isEmpty() ? new Document() : Filters.and(filters);
        List<OfficialProjectionTask> out = new ArrayList<>();
        for (Document doc : collection().find(filter)
                .sort(Sorts.descending("updatedAt"))
                .limit(Math.max(1, limit))) {
            out.add(toTask(doc));
        }
        return out;
    }

    @Override
    public Map<String, Long> countByState(String datasetKey) {
        return countByState(datasetKey, null, null, null);
    }

    /**
     * 范围计数：数据集 + SKU + publish 窗口。
     *
     * <p>{@code publishEpochMs} 是入库时按业务时区换算好的毫秒值，所以窗口比较不需要再算时区。
     * 用 {@code $gte from / $lt to}（左闭右开）与查询内核完全一致，避免「23:59:59.999 那条算谁的」。
     */
    @Override
    public Map<String, Long> countByState(String datasetKey, String sku, Long fromEpochMs, Long toEpochMs) {
        List<Bson> filters = new ArrayList<>();
        if (StringUtils.hasText(datasetKey)) {
            filters.add(Filters.eq("datasetKey", datasetKey));
        }
        if (StringUtils.hasText(sku)) {
            filters.add(Filters.eq("sku", sku.trim()));
        }
        if (fromEpochMs != null || toEpochMs != null) {
            Bson range = fromEpochMs != null && toEpochMs != null
                    ? Filters.and(Filters.gte("publishEpochMs", fromEpochMs), Filters.lt("publishEpochMs", toEpochMs))
                    : fromEpochMs != null ? Filters.gte("publishEpochMs", fromEpochMs)
                    : Filters.lt("publishEpochMs", toEpochMs);
            filters.add(range);
        }
        Bson filter = filters.isEmpty() ? new Document() : Filters.and(filters);
        Map<String, Long> out = new LinkedHashMap<>();
        for (String state : List.of(OfficialProjectionStates.PENDING, OfficialProjectionStates.CLAIMED,
                OfficialProjectionStates.PROJECTED, OfficialProjectionStates.FAILED,
                OfficialProjectionStates.QUARANTINED, "RECEIVED")) {
            out.put(state, collection().countDocuments(Filters.and(filter,
                    Filters.eq("syncTask.state", state))));
        }
        return out;
    }

    // ---------------------------------------------------------------- 映射

    private OfficialProjectionTask toTask(Document d) {
        Document nlp = get(d, "nlp", Document.class);
        Document sync = get(d, "syncTask", Document.class);
        List<OfficialNlpDtos.TagItem> tags = new ArrayList<>();
        for (Document tag : d.getList("tags", Document.class, List.of())) {
            tags.add(new OfficialNlpDtos.TagItem(str(tag, "name"), integer(tag, "level"),
                    str(tag, "polarity"), str(tag, "path")));
        }
        OfficialProjectionTask.SyncTask task = sync == null ? null : OfficialProjectionTask.SyncTask.builder()
                .taskId(str(sync, "taskId"))
                .state(str(sync, "state"))
                .version(number(sync, "version") == null ? 0L : number(sync, "version").longValue())
                .commentId(longOrNull(sync, "commentId"))
                .attempts(integer(sync, "attempts") == null ? 0 : integer(sync, "attempts"))
                .lastError(str(sync, "lastError"))
                .nextAttemptAt(longOrNull(sync, "nextAttemptAt"))
                .leaseOwner(str(sync, "leaseOwner"))
                .leaseUntil(longOrNull(sync, "leaseUntil"))
                .claimId(str(sync, "claimId"))
                .projectedAt(longOrNull(sync, "projectedAt"))
                .esVersion(longOrNull(sync, "esVersion"))
                .stale(sync.getBoolean("stale", Boolean.FALSE))
                .mqMsgId(str(sync, "mqMsgId"))
                .dispatchedAt(longOrNull(sync, "dispatchedAt"))
                .retryable(!Boolean.FALSE.equals(sync.get("retryable")))
                .sendClaimId(str(sync, "sendClaimId"))
                .sendLeaseUntil(longOrNull(sync, "sendLeaseUntil"))
                .sendVersion(longOrNull(sync, "sendVersion"))
                .sendToken(str(sync, "sendToken"))
                .build();
        return new OfficialProjectionTask(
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
                number(d, "publishEpochMs") == null ? 0L : number(d, "publishEpochMs").longValue(),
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
                str(d, "updatedAt"),
                task);
    }

    private static <T> T get(Document d, String key, Class<T> type) {
        Object v = d.get(key);
        return type.isInstance(v) ? type.cast(v) : null;
    }

    private static String str(Document d, String key) {
        Object v = d == null ? null : d.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private static Integer integer(Document d, String key) {
        Number n = number(d, key);
        return n == null ? null : n.intValue();
    }

    private static Long longOrNull(Document d, String key) {
        Number n = number(d, key);
        return n == null ? null : n.longValue();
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
                    log.info("official projection mongo client created db={} collection={}",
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
            throw new OfficialStoreUnavailable("MongoDB 未配置，投影无法读取正式结果");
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
                log.warn("关闭 official projection mongo client 失败: {}", e.getMessage());
            }
        }
    }
}
