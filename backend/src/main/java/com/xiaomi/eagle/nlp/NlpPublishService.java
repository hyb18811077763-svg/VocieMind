package com.xiaomi.eagle.nlp;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.ReplaceOptions;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.entity.Comment;
import com.xiaomi.eagle.official.OfficialNlpDtos;
import com.xiaomi.eagle.official.OfficialNlpIngestService;
import com.xiaomi.eagle.repository.CommentRepository;
import com.xiaomi.eagle.search.sync.ReviewSyncService;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 发布：先可靠落 MongoDB，再交给既有同步能力写 ES。
 *
 * <p>顺序不能反。Mongo 是「结果确实存下来了」的证据，ES 是检索副本；
 * 先写 ES 再写 Mongo 会出现「搜得到但库里没有」的不可恢复状态。
 * ES 侧沿用既有 Outbox（{@link ReviewSyncService#record}），
 * 按评论 ID + external_gte 版本写，旧结果回不来。
 */
@Slf4j
@Service
public class NlpPublishService {

    private final NlpProperties properties;
    private final CommentRepository commentRepository;
    private final ObjectProvider<ReviewSyncService> syncProvider;
    /** 正式评论的唯一写入通道；没有它就拒绝发布正式数据，绝不退回旧导入写入。 */
    private final ObjectProvider<OfficialNlpIngestService> officialProvider;
    private static final ObjectMapper JSON = new ObjectMapper();

    private volatile MongoClient client;

    public NlpPublishService(NlpProperties properties, CommentRepository commentRepository,
                             ObjectProvider<ReviewSyncService> syncProvider,
                             ObjectProvider<OfficialNlpIngestService> officialProvider) {
        this.properties = properties;
        this.commentRepository = commentRepository;
        this.syncProvider = syncProvider;
        this.officialProvider = officialProvider;
    }

    public static class PublishUnavailable extends RuntimeException {
        public PublishUnavailable(String message) {
            super(message);
        }
    }

    /** 发布一条已通过的任务；失败抛异常，由调度器记 PUBLISH_PENDING 下轮重试。 */
    public String publish(NlpTask task) {
        boolean test = "TEST".equalsIgnoreCase(safe(task.getSourceKind()));
        if (!test) {
            OfficialNlpIngestService ingest = officialProvider.getIfAvailable();
            if (ingest == null) {
                // 正式评论只能由正式通道写：退回旧导入会和官方通道抢同一个 ES 文档，
                // 两边都报成功、内容互相覆盖，事后无法判定谁是对的。
                throw new PublishUnavailable("正式通道未启用（eagle.nlp.official.enabled=false），拒绝以旧导入路径写正式评论");
            }
            return publishOfficial(task, ingest);
        }
        return publishLegacy(task);
    }

    /**
     * 正式发布：走与 open-api 完全相同的接收逻辑（幂等键、payloadHash、版本 CAS、syncTask）。
     * <p>每任务一个单条批次，批次号由 taskKey+结果版本稳定派生；重试不会产生第二份文档。
     */
    private String publishOfficial(NlpTask task, OfficialNlpIngestService ingest) {
        String commentKey = "nlp:" + safe(task.getSource()) + ":" + safe(task.getSourceCommentId());
        List<OfficialNlpDtos.TagItem> tags = tagsOf(task);
        OfficialNlpDtos.Item item = new OfficialNlpDtos.Item(
                safe(task.getSourceCommentId()), commentKey, task.getContent(), task.getSku(),
                task.getPublishTime(), task.getScore(), labelOf(task), sentimentOf(task), tags);
        String batchId = "nlp-" + sha16(task.getTaskKey() + "|" + task.getResultVersion());
        OfficialNlpDtos.IngestResult result = ingest.ingest(new OfficialNlpDtos.BatchRequest(
                batchId, safe(task.getSource()), task.getGovVersion(), task.getResultVersion(), List.of(item)));

        OfficialNlpDtos.ItemResult first = result.items().isEmpty() ? null : result.items().get(0);
        if (first == null) {
            throw new PublishUnavailable("正式通道未返回逐条结论: " + result.errors());
        }
        switch (first.outcome()) {
            case OfficialNlpIngestService.OUTCOME_OK, OfficialNlpIngestService.OUTCOME_IDEMPOTENT,
                 OfficialNlpIngestService.OUTCOME_STALE -> {
                // STALE = 库里已有更高版本，本次不再覆盖：按已存版本记账，别把旧版本写成当前版本
                task.setPublishStatus("QUEUED");
                task.setMongoDocId(first.officialKey());
                task.setEsDocId(first.taskId());
                task.setPublishedVersion(Math.max(first.resultVersion(), task.getResultVersion()));
                log.info("NLP 正式发布 task={} key={} outcome={} v={} batch={}",
                        task.getTaskKey(), first.officialKey(), first.outcome(), first.resultVersion(), batchId);
                return first.officialKey();
            }
            case OfficialNlpIngestService.OUTCOME_CONFLICT ->
                    throw new PublishUnavailable("正式通道判定同版异内容冲突（需以更高 resultVersion 重投）: " + first.reason());
            default -> throw new PublishUnavailable("正式通道拒收: " + first.outcome() + " " + first.reason());
        }
    }

    /** 兼容调度/人工保存的逗号标签，以及已有 JSON 标签，禁止解析失败后静默丢标签。 */
    private List<OfficialNlpDtos.TagItem> tagsOf(NlpTask task) {
        String raw = task.getTags();
        if (!StringUtils.hasText(raw)) return List.of();
        try {
            List<OfficialNlpDtos.TagItem> out = new ArrayList<>();
            // ① 保留既有结构化标签的极性与层级，不覆盖已明确的逐标签结论。
            if (raw.trim().startsWith("[")) {
                for (var node : JSON.readTree(raw)) {
                    if (node.isTextual()) out.add(namedTag(node.asText(), task));
                    else out.add(new OfficialNlpDtos.TagItem(node.path("name").asText(null),
                            node.hasNonNull("level") ? node.get("level").asInt() : null,
                            node.path("polarity").asText(null), node.path("path").asText(null)));
                }
            } else {
                // ② 真实门禁和人工结论按逗号保存，使用同一标签树补齐三级路径。
                for (String name : raw.split("[,，]")) {
                    if (!name.isBlank()) out.add(namedTag(name.trim(), task));
                }
            }
            return out;
        } catch (Exception e) {
            // ③ 保留可重试任务，不能发布成无标签后永久丢失已识别的结论。
            throw new PublishUnavailable("标签格式无法解析，保留待发布任务：" + task.getTaskKey());
        }
    }

    /** 普通标签来自已通过门禁的任务，沿用已确认情感，不重新猜测评论语义。 */
    private OfficialNlpDtos.TagItem namedTag(String name, NlpTask task) {
        TagTaxonomy.L3Def def = TagTaxonomy.DEFS.stream().filter(t -> t.l3().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未找到标签定义：" + name));
        Integer sentiment = sentimentOf(task);
        String polarity = sentiment == null ? "UNKNOWN" : sentiment < 0 ? "NEGATIVE"
                : sentiment > 0 ? "POSITIVE" : "NEUTRAL";
        return new OfficialNlpDtos.TagItem(name, 3, polarity, def.l1() + "/" + def.l2() + "/" + def.l3());
    }

    /** 情感标签与数值必须自洽；解析不了就按 UNKNOWN 交上去，绝不写成中评。 */
    private String labelOf(NlpTask task) {
        String label = task.getBaiduSentiment();
        return StringUtils.hasText(label) ? label : "UNKNOWN";
    }

    private Integer sentimentOf(NlpTask task) {
        String label = task.getBaiduSentiment();
        if (label == null) {
            return null;
        }
        return switch (label) {
            case "好评" -> 1;
            case "差评" -> -1;
            case "中评" -> 0;
            default -> null;
        };
    }

    private static String sha16(String text) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 旧路径：仅用于 TEST 来源（隔离数据集），正式评论不再经过这里。 */
    private String publishLegacy(NlpTask task) {
        String uri = StringUtils.hasText(properties.getPublish().getMongodbUri())
                ? properties.getPublish().getMongodbUri()
                : System.getenv().getOrDefault("EAGLE_REPORT_MONGODB_URI", "");
        if (!StringUtils.hasText(uri)) {
            throw new PublishUnavailable("MongoDB 未配置（eagle.nlp.publish.mongodb-uri / EAGLE_REPORT_MONGODB_URI）");
        }
        String datasetKey = properties.getPublish().getDatasetKey();
        String commentKey = "nlp:" + safe(task.getSource()) + ":" + safe(task.getSourceCommentId());

        Comment comment = commentRepository.findByPlatformCommentIdIn(List.of(commentKey)).stream()
                .findFirst().orElseGet(Comment::new);
        comment.setPlatformCommentId(commentKey);
        comment.setContent(task.getContent());
        comment.setSku(task.getSku());
        comment.setSentiment(sentimentOf(task.getBaiduSentiment()));
        comment.setSentimentLabel(task.getBaiduSentiment() == null ? "中评" : task.getBaiduSentiment());
        comment.setScore(task.getScore());
        comment.setPublishTime(parseTime(task.getPublishTime()));
        comment.setSource(safe(task.getSource()));
        comment.setEngine("nlp-baidu-deepseek");
        comment.setBatchNo(properties.getPublish().getBatchNoPrefix() + "-" + task.getGovVersion());
        comment.setCreatedAt(comment.getCreatedAt() == null ? LocalDateTime.now() : comment.getCreatedAt());
        comment = commentRepository.save(comment);

        // 先 Mongo：同一 taskKey+版本 upsert，重跑不产生重复文档
        String docId = task.getTaskKey() + ":v" + task.getResultVersion();
        Document doc = new Document("_id", docId)
                .append("taskKey", task.getTaskKey())
                .append("govVersion", task.getGovVersion())
                .append("resultVersion", task.getResultVersion())
                .append("source", task.getSource())
                .append("sourceCommentId", task.getSourceCommentId())
                .append("sku", task.getSku())
                .append("content", task.getContent())
                .append("publishTime", task.getPublishTime())
                .append("sentiment", comment.getSentiment())
                .append("sentimentLabel", comment.getSentimentLabel())
                .append("tags", task.getTags())
                .append("commentId", comment.getId())
                .append("datasetKey", datasetKey)
                .append("baiduConfidence", task.getBaiduConfidence())
                .append("reviewStatus", task.getReviewStatus())
                .append("sourceKind", task.getSourceKind())
                .append("publishedAt", LocalDateTime.now().toString());
        collection().replaceOne(new Document("_id", docId), doc, new ReplaceOptions().upsert(true));

        ReviewSyncService sync = syncProvider.getIfAvailable();
        if (sync == null) {
            throw new PublishUnavailable("ES 同步能力未启用（eagle.search.es.enabled=false）");
        }
        sync.record(List.of(comment), datasetKey);

        task.setPublishStatus("QUEUED");
        task.setMongoDocId(docId);
        task.setEsDocId(String.valueOf(comment.getId()));
        task.setPublishedVersion(task.getResultVersion());
        log.info("NLP 结果已发布 task={} commentId={} dataset={}", task.getTaskKey(), comment.getId(), datasetKey);
        return docId;
    }

    private MongoCollection<Document> collection() {
        if (client == null) {
            synchronized (this) {
                if (client == null) {
                    String uri = StringUtils.hasText(properties.getPublish().getMongodbUri())
                            ? properties.getPublish().getMongodbUri()
                            : System.getenv().getOrDefault("EAGLE_REPORT_MONGODB_URI", "");
                    client = MongoClients.create(uri);
                }
            }
        }
        return client.getDatabase(properties.getPublish().getMongodbDatabase())
                .getCollection(properties.getPublish().getMongodbCollection());
    }

    private static int sentimentOf(String label) {
        if (label == null) {
            return 0;
        }
        return switch (label) {
            case "好评" -> 1;
            case "差评" -> -1;
            default -> 0;
        };
    }

    private static LocalDateTime parseTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(raw.trim().replace(' ', 'T'));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
