package com.xiaomi.eagle.official;

import com.xiaomi.eagle.common.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 官方 NLP 正式结果接收：校验 → Mongo CAS 落库 → MySQL 台账。
 *
 * <p>顺序与边界（规格 §3.4）：
 * <ol>
 *   <li>先校验契约：非法条目<b>不落库</b>，逐条返回原因，不让半条脏数据进真源；</li>
 *   <li>再登记批次：唯一键吸收上游重投；同批次号换内容 409；</li>
 *   <li>逐条写 Mongo：CAS 版本判定（OK / IDEMPOTENT / STALE / CONFLICT）；</li>
 *   <li>最后补登成员与审计：eventId 稳定，重投不产生重复成员。</li>
 * </ol>
 *
 * <p>为什么"接收必须在 MQ 之前成功"：Broker 不可用时上游重试整批会放大重复投递，
 * 而 Mongo 写入是幂等的，先收下来再补通知代价最小。
 */
@Slf4j
@Service
public class OfficialNlpIngestService {

    public static final String OUTCOME_OK = "OK";
    public static final String OUTCOME_IDEMPOTENT = "IDEMPOTENT";
    public static final String OUTCOME_STALE = "STALE";
    public static final String OUTCOME_CONFLICT = "CONFLICT";
    public static final String OUTCOME_INVALID = "INVALID";

    private static final String BATCH_DONE = "DONE";
    private static final String BATCH_PARTIAL = "PARTIAL";
    private static final int MAX_ERRORS = 50;
    private static final int MAX_TAGS = 50;
    private static final int MAX_CONTENT = 4000;
    private static final int MAX_SKU = 128;

    private final OfficialNlpProperties properties;
    private final OfficialDocWriter writer;
    private final OfficialIngestLedger ledger;
    private final AtomicBoolean indexesEnsured = new AtomicBoolean(false);

    public OfficialNlpIngestService(OfficialNlpProperties properties, OfficialDocWriter writer,
                                    OfficialIngestLedger ledger) {
        this.properties = properties;
        this.writer = writer;
        this.ledger = ledger;
    }

    /** 批量接收。逐条返回结论，请求级契约问题抛 4xx（422/409），不静默吞掉。 */
    public OfficialNlpDtos.IngestResult ingest(OfficialNlpDtos.BatchRequest request) {
        Ctx ctx = requestContext(request);
        try {
            ensureIndexes();
        } catch (OfficialStoreUnavailable e) {
            throw new BusinessException(503, e.getMessage());
        }

        List<Prepared> prepared = new ArrayList<>(request.results().size());
        List<String> itemHashes = new ArrayList<>(request.results().size());
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < request.results().size(); i++) {
            Prepared p = prepareItem(i, request.results().get(i), ctx);
            prepared.add(p);
            if (p.valid()) {
                itemHashes.add(p.payloadHash());
            } else {
                // 非法条目参与批次摘要（用"非法 + 位置 + 评论 id"占位），
                // 这样"同一批次号 + 同样的非法内容"仍判幂等，而不是每次都算新内容
                itemHashes.add("invalid:" + i + ":" + Objects.toString(p.sourceCommentId(), "-")
                        + ":" + p.invalidReason());
                if (errors.size() < MAX_ERRORS) {
                    errors.add("#" + i + " INVALID " + p.invalidReason());
                }
            }
        }
        String requestHash = OfficialPayloadHash.batchHash(ctx.datasetKey(), ctx.source(),
                ctx.govVersion(), ctx.resultVersion(), itemHashes);

        OfficialIngestLedger.Registration reg;
        try {
            reg = ledger.register(ctx.ingestBatchId(), requestHash, ctx.datasetKey(), ctx.source(),
                    ctx.govVersion(), ctx.resultVersion(), request.results().size());
        } catch (BusinessException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("official 批次登记失败 batch={}: {}", ctx.ingestBatchId(), e.getMessage());
            throw new BusinessException(503, "MySQL 批次登记失败（未写 Mongo）：" + e.getMessage());
        }

        if (reg.duplicate()) {
            return duplicated(ctx, request, reg);
        }
        if (reg.resumes() > properties.getIngestRetryWarn()) {
            log.warn("official 批次补偿重投 {} 次（阈值 {}），请检查上游或登记链路 batch={}",
                    reg.resumes(), properties.getIngestRetryWarn(), ctx.ingestBatchId());
        }

        int accepted = 0;
        int updated = 0;
        int duplicated = 0;
        int stale = 0;
        int conflicted = 0;
        int rejected = 0;
        List<OfficialNlpDtos.ItemResult> items = new ArrayList<>(prepared.size());

        try {
            for (Prepared p : prepared) {
                OfficialDocWriter.WriteResult written = null;
                OfficialNlpDtos.ItemResult r;
                if (!p.valid()) {
                    rejected++;
                    r = new OfficialNlpDtos.ItemResult(p.index(), p.sourceCommentId(), p.officialKey(), null,
                            ctx.resultVersion(), OUTCOME_INVALID, p.invalidReason());
                } else {
                    written = writer.write(p.doc());
                    switch (written.outcome()) {
                        case CREATED -> {
                            accepted++;
                            r = result(p, ctx, OUTCOME_OK, "新建 v" + ctx.resultVersion());
                            audit(ctx, p, written, OUTCOME_OK, null);
                        }
                        case UPDATED -> {
                            accepted++;
                            updated++;
                            r = result(p, ctx, OUTCOME_OK, "覆盖 v" + written.previousResultVersion()
                                    + " → v" + ctx.resultVersion());
                            audit(ctx, p, written, OUTCOME_OK,
                                    changedFields(written.previous(), written.doc()));
                        }
                        case IDEMPOTENT -> {
                            duplicated++;
                            r = result(p, ctx, OUTCOME_IDEMPOTENT,
                                    "同版本 v" + ctx.resultVersion() + " 摘要一致，未重复写入");
                        }
                        case STALE -> {
                            stale++;
                            r = result(p, ctx, OUTCOME_STALE, "已存 v" + written.previousResultVersion()
                                    + " 更新，忽略本次 v" + ctx.resultVersion());
                            audit(ctx, p, written, OUTCOME_STALE, null);
                        }
                        case CONFLICT -> {
                            conflicted++;
                            r = result(p, ctx, OUTCOME_CONFLICT, "同版本 v" + ctx.resultVersion()
                                    + " 但内容不同（payloadHash 不一致）：请提升 resultVersion 后重投");
                            audit(ctx, p, written, OUTCOME_CONFLICT, null);
                        }
                        default -> throw new IllegalStateException("未知写入结论: " + written.outcome());
                    }
                }
                items.add(r);
                // 成员补登：eventId 稳定，重投不会产生重复行
                ledger.addMember(new OfficialIngestLedger.Member(ctx.ingestBatchId(), p.index(), p.eventId(),
                        p.officialKey(), p.taskId(), ctx.source(), p.sourceCommentId(), ctx.resultVersion(),
                        p.payloadHash(), r.outcome(), r.reason(), written != null && written.accepted()));
            }

            String state = (rejected > 0 || conflicted > 0) ? BATCH_PARTIAL : BATCH_DONE;
            String message = errors.isEmpty() ? null : String.join("; ", errors);
            ledger.finish(ctx.ingestBatchId(),
                    new OfficialIngestLedger.Counters(accepted, updated, duplicated, stale, conflicted, rejected),
                    state, message);

            log.info("official 接收完成 batch={} total={} ok={} updated={} idem={} stale={} conflict={} invalid={} state={}",
                    ctx.ingestBatchId(), prepared.size(), accepted, updated, duplicated, stale, conflicted,
                    rejected, state);
            return new OfficialNlpDtos.IngestResult(ctx.ingestBatchId(), ctx.datasetKey(), state,
                    prepared.size(), accepted, updated, duplicated, stale, conflicted, rejected,
                    (int) ledger.memberCount(ctx.ingestBatchId()), errors, items);
        } catch (OfficialStoreUnavailable e) {
            markPartial(ctx, e.getMessage());
            throw new BusinessException(503, e.getMessage());
        } catch (BusinessException e) {
            throw e;
        } catch (RuntimeException e) {
            // Mongo 已写成功但台账中断：同一 ingestBatchId 重投会走"续做"，成员按 eventId 去重
            markPartial(ctx, "登记中断：" + e.getMessage());
            log.error("official 接收中断 batch={}: {}", ctx.ingestBatchId(), e.getMessage(), e);
            throw new BusinessException(503, "接收已写 Mongo 但 MySQL 登记中断：用同一 ingestBatchId 重投即可补登（"
                    + e.getMessage() + "）");
        }
    }

    /** 批次台账查询（运维/上游联调）。 */
    public Optional<OfficialNlpDtos.BatchView> view(String ingestBatchId) {
        return ledger.view(ingestBatchId);
    }

    // ------------------------------------------------------------ 请求级校验

    private Ctx requestContext(OfficialNlpDtos.BatchRequest request) {
        if (request == null) {
            throw new BusinessException(422, "请求体不能为空");
        }
        String batchId = trimToNull(request.ingestBatchId());
        if (batchId == null) {
            throw new BusinessException(422, "缺 ingestBatchId（幂等键，重投必须复用同一个值）");
        }
        if (batchId.length() > 96) {
            throw new BusinessException(422, "ingestBatchId 超长（>96）");
        }
        if (request.results() == null || request.results().isEmpty()) {
            throw new BusinessException(422, "results 不能为空");
        }
        if (request.results().size() > properties.getBatchMaxItems()) {
            throw new BusinessException(422, "单批条数 " + request.results().size()
                    + " 超过上限 " + properties.getBatchMaxItems() + "（eagle.nlp.official.batch-max-items）");
        }
        String source = request.source() == null ? "" : request.source().trim().toLowerCase(Locale.ROOT);
        if (!source.matches("[a-z0-9_-]{1,40}")) {
            throw new BusinessException(422, "source 不合法（只允许字母/数字/下划线/短横线）: " + request.source());
        }
        int resultVersion = request.resultVersion() == null ? 1 : request.resultVersion();
        if (resultVersion <= 0) {
            throw new BusinessException(422, "resultVersion 必须是正整数");
        }
        int govVersion = request.govVersion() == null ? 0 : request.govVersion();
        if (govVersion < 0) {
            throw new BusinessException(422, "govVersion 不能为负");
        }
        String datasetKey = trimToNull(properties.getDatasetKey());
        if (datasetKey == null || !OfficialDatasetKeys.isOfficial(datasetKey)) {
            // 配置错误不是上游的问题：500 + 明确提示，避免把官方数据写进普通数据集
            throw new BusinessException(500, "配置错误：eagle.nlp.official.dataset-key 必须是 ds:<industry>:official，当前="
                    + properties.getDatasetKey());
        }
        String industry = datasetKey.substring("ds:".length(), datasetKey.length() - ":official".length());
        String receivedAt = OfficialTimes.format(OfficialTimes.now());
        return new Ctx(batchId, datasetKey, industry, source, govVersion, resultVersion,
                OfficialDatasetKeys.batchNoOf(govVersion), receivedAt);
    }

    // ------------------------------------------------------------ 逐条规范化

    private Prepared prepareItem(int index, OfficialNlpDtos.Item item, Ctx ctx) {
        if (item == null) {
            return Prepared.invalid(index, null, null, null, ctx.resultVersion(), "条目为空");
        }
        String cid = trimToNull(item.sourceCommentId());
        if (cid == null) {
            return Prepared.invalid(index, null, null, null, ctx.resultVersion(), "缺 sourceCommentId（幂等键）");
        }
        if (cid.length() > 120) {
            return Prepared.invalid(index, cid, null, null, ctx.resultVersion(), "sourceCommentId 超长（>120）");
        }
        String officialKey;
        try {
            officialKey = OfficialDatasetKeys.officialKeyOf(ctx.datasetKey(), ctx.source(), cid);
        } catch (IllegalArgumentException e) {
            return Prepared.invalid(index, cid, null, null, ctx.resultVersion(), e.getMessage());
        }
        String content = trimToNull(item.content());
        if (content == null) {
            return Prepared.invalid(index, cid, officialKey, null, ctx.resultVersion(), "缺 content");
        }
        if (content.length() > MAX_CONTENT) {
            return Prepared.invalid(index, cid, officialKey, null, ctx.resultVersion(),
                    "content 超长（>" + MAX_CONTENT + "）");
        }
        LocalDateTime publishTime = OfficialTimes.parse(item.publishTime());
        if (publishTime == null) {
            return Prepared.invalid(index, cid, officialKey, null, ctx.resultVersion(),
                    "publishTime 无法解析（支持 yyyy-MM-dd HH:mm:ss / ISO / epoch）: " + item.publishTime());
        }
        Sentiment sentiment = resolveSentiment(item.sentiment(), item.sentimentLabel());
        if (sentiment == null) {
            return Prepared.invalid(index, cid, officialKey, null, ctx.resultVersion(),
                    "sentiment 与 sentimentLabel 不合法或自相矛盾（好评=1/中评=0/差评=-1，未判定用 UNKNOWN/PARTIAL）");
        }
        if (item.score() != null && (item.score() < 1 || item.score() > 5)) {
            return Prepared.invalid(index, cid, officialKey, null, ctx.resultVersion(), "score 必须是 1..5");
        }
        String sku = trimToNull(item.sku());
        if (sku != null && sku.length() > MAX_SKU) {
            return Prepared.invalid(index, cid, officialKey, null, ctx.resultVersion(), "sku 超长（>" + MAX_SKU + "）");
        }
        List<OfficialNlpDtos.TagItem> tags = normalizeTags(item.tags());
        if (tags == null) {
            return Prepared.invalid(index, cid, officialKey, null, ctx.resultVersion(),
                    "tags 非法（超过 " + MAX_TAGS + " 条或 level 不是 0..10）");
        }

        String publishText = OfficialTimes.format(publishTime);
        String payloadHash = OfficialPayloadHash.payloadHash(cid, content, sku, publishText, item.score(),
                sentiment.value(), sentiment.label(), tags);
        String taskId = OfficialDatasetKeys.taskIdOf(officialKey, ctx.resultVersion());
        OfficialNlpDoc doc = new OfficialNlpDoc(officialKey, ctx.datasetKey(), ctx.industry(), ctx.source(),
                cid, OfficialDatasetKeys.platformCommentIdOf(ctx.source(), cid), ctx.batchNo(), sku, content,
                publishText, OfficialTimes.epochMs(publishTime), OfficialTimes.bizDate(publishTime),
                sentiment.value(), sentiment.label(), sentiment.quality(), item.score(), tags,
                ctx.govVersion(), ctx.resultVersion(), payloadHash, ctx.ingestBatchId(), 0L, taskId,
                OfficialSyncStates.RECEIVED, null, ctx.receivedAt(), null);
        String eventId = OfficialDatasetKeys.eventIdOf(officialKey, ctx.resultVersion(), payloadHash);
        return new Prepared(index, cid, officialKey, taskId, ctx.resultVersion(), payloadHash, eventId, doc, null);
    }

    /**
     * sentiment / sentimentLabel 自洽校验。
     *
     * <p>UNKNOWN / PARTIAL 是上游"暂未判定"的合法取值：必须能接收（拒收会让整批卡住），
     * 但要落成 quality 标记 + sentiment=0，绝不能伪装成"中评"混进差评率。
     */
    private Sentiment resolveSentiment(Integer rawSentiment, String rawLabel) {
        String label = trimToNull(rawLabel);
        if (label == null && rawSentiment == null) {
            return null;
        }
        if (label != null) {
            int expected;
            String outLabel = label;
            String quality = OfficialNlpDoc.QUALITY_OK;
            switch (label) {
                case "好评" -> expected = 1;
                case "中评" -> expected = 0;
                case "差评" -> expected = -1;
                default -> {
                    String upper = label.toUpperCase(Locale.ROOT);
                    if ("UNKNOWN".equals(upper)) {
                        expected = 0;
                        outLabel = OfficialNlpDoc.QUALITY_UNKNOWN;
                        quality = OfficialNlpDoc.QUALITY_UNKNOWN;
                    } else if ("PARTIAL".equals(upper)) {
                        expected = 0;
                        outLabel = OfficialNlpDoc.QUALITY_PARTIAL;
                        quality = OfficialNlpDoc.QUALITY_PARTIAL;
                    } else {
                        return null;
                    }
                }
            }
            if (rawSentiment != null && rawSentiment != expected) {
                return null;
            }
            return new Sentiment(expected, outLabel, quality);
        }
        int sent = rawSentiment;
        return switch (sent) {
            case 1 -> new Sentiment(1, "好评", OfficialNlpDoc.QUALITY_OK);
            case 0 -> new Sentiment(0, "中评", OfficialNlpDoc.QUALITY_OK);
            case -1 -> new Sentiment(-1, "差评", OfficialNlpDoc.QUALITY_OK);
            default -> null;
        };
    }

    /** 标签规范化：空标签剔除、level 默认 0、polarity 默认 NEUTRAL、path 缺失回落 name。 */
    private List<OfficialNlpDtos.TagItem> normalizeTags(List<OfficialNlpDtos.TagItem> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        if (raw.size() > MAX_TAGS) {
            return null;
        }
        List<OfficialNlpDtos.TagItem> out = new ArrayList<>(raw.size());
        for (OfficialNlpDtos.TagItem tag : raw) {
            if (tag == null || trimToNull(tag.name()) == null) {
                continue;
            }
            Integer level = tag.level() == null ? 0 : tag.level();
            if (level < 0 || level > 10) {
                return null;
            }
            String polarity = trimToNull(tag.polarity());
            polarity = polarity == null ? "NEUTRAL" : polarity.toUpperCase(Locale.ROOT);
            String path = trimToNull(tag.path());
            out.add(new OfficialNlpDtos.TagItem(tag.name().trim(), level, polarity,
                    path == null ? tag.name().trim() : path));
        }
        return List.copyOf(out);
    }

    // ------------------------------------------------------------ 结果组装

    private OfficialNlpDtos.IngestResult duplicated(Ctx ctx, OfficialNlpDtos.BatchRequest request,
                                                    OfficialIngestLedger.Registration reg) {
        List<OfficialIngestLedger.Member> stored = ledger.members(ctx.ingestBatchId());
        List<OfficialNlpDtos.ItemResult> items = new ArrayList<>();
        if (stored.isEmpty()) {
            for (int i = 0; i < request.results().size(); i++) {
                OfficialNlpDtos.Item item = request.results().get(i);
                items.add(new OfficialNlpDtos.ItemResult(i, item == null ? null : item.sourceCommentId(),
                        null, null, ctx.resultVersion(), OUTCOME_IDEMPOTENT, "批次已完整应用（幂等返回）"));
            }
        } else {
            for (OfficialIngestLedger.Member m : stored) {
                items.add(new OfficialNlpDtos.ItemResult(m.index(), m.sourceCommentId(), m.officialKey(),
                        m.taskId(), m.resultVersion(), m.outcome(), m.reason()));
            }
        }
        int total = request.results().size();
        log.info("official 批次重复投递 batch={} total={} state={}", ctx.ingestBatchId(), total, reg.state());
        // 重复计数只在 duplicated：accepted/updated 必须为 0，否则看板会把重投当成新工作量
        return new OfficialNlpDtos.IngestResult(ctx.ingestBatchId(), ctx.datasetKey(), reg.state(), total,
                0, 0, total, 0, 0, 0, items.size(), List.of(), items);
    }

    private OfficialNlpDtos.ItemResult result(Prepared p, Ctx ctx, String outcome, String reason) {
        return new OfficialNlpDtos.ItemResult(p.index(), p.sourceCommentId(), p.officialKey(), p.taskId(),
                ctx.resultVersion(), outcome, reason);
    }

    private void audit(Ctx ctx, Prepared p, OfficialDocWriter.WriteResult written, String outcome,
                       String changedFields) {
        try {
            ledger.audit(new OfficialIngestLedger.Audit(p.officialKey(), p.taskId(), ctx.datasetKey(),
                    ctx.ingestBatchId(), p.eventId(), p.sourceCommentId(), written.previousResultVersion(),
                    ctx.resultVersion(), outcome, changedFields));
        } catch (RuntimeException e) {
            // 审计失败不能把已经写入真源的结果回滚（审计是旁路，不是真源）
            log.warn("official 审计写入失败 key={} outcome={}: {}", p.officialKey(), outcome, e.getMessage());
        }
    }

    private void markPartial(Ctx ctx, String message) {
        try {
            ledger.markPartial(ctx.ingestBatchId(), message);
        } catch (RuntimeException e) {
            log.warn("official 批次标记 PARTIAL 失败 batch={}: {}", ctx.ingestBatchId(), e.getMessage());
        }
    }

    static String changedFields(OfficialNlpDoc previous, OfficialNlpDoc next) {
        if (previous == null || next == null) {
            return null;
        }
        List<String> changed = new ArrayList<>();
        if (!Objects.equals(previous.content(), next.content())) {
            changed.add("content");
        }
        if (!Objects.equals(previous.sku(), next.sku())) {
            changed.add("sku");
        }
        if (previous.sentiment() != next.sentiment()) {
            changed.add("sentiment");
        }
        if (!Objects.equals(previous.sentimentLabel(), next.sentimentLabel())) {
            changed.add("sentimentLabel");
        }
        if (!Objects.equals(previous.score(), next.score())) {
            changed.add("score");
        }
        if (previous.resultVersion() != next.resultVersion()) {
            changed.add("resultVersion");
        }
        if (!Objects.equals(OfficialPayloadHash.tagsDigest(previous.tags()),
                OfficialPayloadHash.tagsDigest(next.tags()))) {
            changed.add("tags");
        }
        if (!Objects.equals(previous.publishTime(), next.publishTime())) {
            changed.add("publishTime");
        }
        if (!Objects.equals(previous.bizDate(), next.bizDate())) {
            changed.add("bizDate");
        }
        return changed.isEmpty() ? null : String.join(",", changed);
    }

    private void ensureIndexes() {
        if (indexesEnsured.get()) {
            return;
        }
        if (indexesEnsured.compareAndSet(false, true)) {
            try {
                writer.ensureIndexes();
            } catch (RuntimeException e) {
                indexesEnsured.set(false);
                throw e;
            }
        }
    }

    private static String trimToNull(String v) {
        if (v == null) {
            return null;
        }
        String t = v.trim();
        return t.isEmpty() ? null : t;
    }

    private record Sentiment(int value, String label, String quality) {
    }

    private record Ctx(String ingestBatchId, String datasetKey, String industry, String source, int govVersion,
                       int resultVersion, String batchNo, String receivedAt) {
    }

    /** 规范化后的条目；{@code invalidReason} 非空表示非法（不落库，只登记成员）。 */
    private record Prepared(int index, String sourceCommentId, String officialKey, String taskId,
                            int resultVersion, String payloadHash, String eventId, OfficialNlpDoc doc,
                            String invalidReason) {

        boolean valid() {
            return invalidReason == null;
        }

        static Prepared invalid(int index, String cid, String officialKey, String taskId, int resultVersion,
                                String reason) {
            String eventId = "evt:" + OfficialDatasetKeys.sha256Hex(
                    "invalid|" + index + "|" + Objects.toString(cid, "-") + "|" + reason).substring(0, 24);
            return new Prepared(index, cid, officialKey, taskId, resultVersion, null, eventId, null, reason);
        }
    }
}
