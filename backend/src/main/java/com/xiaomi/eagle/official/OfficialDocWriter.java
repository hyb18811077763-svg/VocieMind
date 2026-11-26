package com.xiaomi.eagle.official;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * CAS 写入策略：决定"这条结论能不能写、写下去是什么结论"。
 *
 * <p>四种结论（对应 open-api 逐条返回）：
 * <ul>
 *   <li>新版本 &gt; 已存版本 → {@link Outcome#CREATED} / {@link Outcome#UPDATED}（= OK）；</li>
 *   <li>版本相等且 payloadHash 相同 → {@link Outcome#IDEMPOTENT}（重投，不写）；</li>
 *   <li>版本相等但内容不同 → {@link Outcome#CONFLICT}（同一版本被改内容，必须让上游发新版本，不能静默覆盖）；</li>
 *   <li>版本小于已存版本 → {@link Outcome#STALE}（乱序投递，不覆盖新结论）。</li>
 * </ul>
 *
 * <p>版本号分配：{@code max(now*1000, 已存 syncVersion + 1)}。与旧通道 {@code now*1000+seq}
 * 同一个数量级，所以不会"数字变小"导致新文档被 ES 的 {@code external_gte} 永久 409（规格 C4）。
 * 真正的跨实例分配器（MySQL 序列）属于投影层，本轮不引入新表。
 */
@Slf4j
@Component
public class OfficialDocWriter {

    public enum Outcome { CREATED, UPDATED, IDEMPOTENT, STALE, CONFLICT }

    public record WriteResult(Outcome outcome, OfficialNlpDoc doc, Integer previousResultVersion,
                              OfficialNlpDoc previous) {

        /** 只有真正写进 Mongo 的两种结论算 accepted。 */
        public boolean accepted() {
            return outcome == Outcome.CREATED || outcome == Outcome.UPDATED;
        }
    }

    private static final int CAS_RETRIES = 2;

    private final OfficialDocStore store;
    private final LongSupplier clock;

    @Autowired
    public OfficialDocWriter(OfficialDocStore store) {
        this(store, System::currentTimeMillis);
    }

    /** 供单测注入可控时钟（版本单调性依赖"现在"，不能靠 sleep 验证）。 */
    public OfficialDocWriter(OfficialDocStore store, LongSupplier clock) {
        this.store = store;
        this.clock = clock;
    }

    /** 幂等建索引：接收侧首次写入前调用（Mongo 集合的索引必须显式建，否则对账是全表扫描）。 */
    public void ensureIndexes() {
        store.ensureIndexes();
    }

    public WriteResult write(OfficialNlpDoc candidate) {
        String key = candidate.officialKey();
        for (int attempt = 0; attempt < CAS_RETRIES; attempt++) {
            Optional<OfficialNlpDoc> existing = store.load(key);
            if (existing.isEmpty()) {
                OfficialNlpDoc fresh = prepare(candidate, null);
                if (store.insert(fresh)) {
                    return new WriteResult(Outcome.CREATED, fresh, null, null);
                }
                // _id 已被并发写入：重读后按版本判定，不盲目重插
                continue;
            }
            OfficialNlpDoc stored = existing.get();
            WriteResult decided = decide(candidate, stored);
            if (decided != null) {
                return decided;
            }
            OfficialNlpDoc updated = prepare(candidate, stored);
            if (store.replaceIfOlderThan(updated, candidate.resultVersion())) {
                return new WriteResult(Outcome.UPDATED, updated, stored.resultVersion(), stored);
            }
            log.debug("official CAS 未命中（并发写入更高版本），重读 key={} v={}", key, candidate.resultVersion());
        }
        return latest(key, candidate);
    }

    /** 版本相等/更大时不需要写；返回 null 表示"应当写"。 */
    private WriteResult decide(OfficialNlpDoc candidate, OfficialNlpDoc stored) {
        int cmp = Integer.compare(stored.resultVersion(), candidate.resultVersion());
        if (cmp > 0) {
            return new WriteResult(Outcome.STALE, stored, stored.resultVersion(), stored);
        }
        if (cmp == 0) {
            boolean samePayload = Objects.equals(stored.payloadHash(), candidate.payloadHash());
            return new WriteResult(samePayload ? Outcome.IDEMPOTENT : Outcome.CONFLICT, stored,
                    stored.resultVersion(), stored);
        }
        return null;
    }

    private WriteResult latest(String key, OfficialNlpDoc candidate) {
        OfficialNlpDoc stored = store.load(key).orElseThrow(() -> new OfficialStoreUnavailable(
                "official 文档既读不到也插不进（_id=" + key + "），请重试同一 ingestBatchId"));
        int cmp = Integer.compare(stored.resultVersion(), candidate.resultVersion());
        if (cmp > 0) {
            return new WriteResult(Outcome.STALE, stored, stored.resultVersion(), stored);
        }
        if (cmp == 0) {
            boolean samePayload = Objects.equals(stored.payloadHash(), candidate.payloadHash());
            return new WriteResult(samePayload ? Outcome.IDEMPOTENT : Outcome.CONFLICT, stored,
                    stored.resultVersion(), stored);
        }
        throw new OfficialStoreUnavailable("official CAS 连续竞争失败（_id=" + key + "），请重试同一 ingestBatchId");
    }

    private OfficialNlpDoc prepare(OfficialNlpDoc candidate, OfficialNlpDoc existing) {
        long nowVersion = clock.getAsLong() * 1000L;
        long version = existing == null ? nowVersion : Math.max(existing.syncVersion() + 1, nowVersion);
        if (version <= 0) {
            version = 1L;
        }
        String now = OfficialTimes.format(OfficialTimes.now());
        Long commentId = existing == null ? candidate.commentId() : existing.commentId();
        String taskId = OfficialDatasetKeys.taskIdOf(candidate.officialKey(), candidate.resultVersion());
        String receivedAt = candidate.receivedAt() == null ? now : candidate.receivedAt();
        return new OfficialNlpDoc(candidate.officialKey(), candidate.datasetKey(), candidate.industry(),
                candidate.source(), candidate.sourceCommentId(), candidate.platformCommentId(),
                candidate.batchNo(), candidate.sku(), candidate.content(), candidate.publishTime(),
                candidate.publishEpochMs(), candidate.bizDate(), candidate.sentiment(),
                candidate.sentimentLabel(), candidate.quality(), candidate.score(), candidate.tags(),
                candidate.govVersion(), candidate.resultVersion(), candidate.payloadHash(),
                candidate.ingestBatchId(), version, taskId, OfficialSyncStates.PENDING, commentId,
                receivedAt, now);
    }
}
