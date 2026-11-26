package com.xiaomi.eagle.nlp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.report.ReportAccessGuard;
import com.xiaomi.eagle.search.es.DatasetScope;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 首页「NLP 大模型复核」卡片的只读数据源。
 *
 * <p>这个类只做三件事，每一件都对应一条线上事故/口径风险：
 * <ol>
 *   <li><b>只列真实走过复核的记录</b>：百度已明确判定（PASS）的任务直接发布，没有复核文档；
 *       这里按「最新一版文档 + 文档来源 ∈ DEEPSEEK/HUMAN」取数，TEST 占位文档与 TEST 任务一律不进，
 *       否则「百度判完了」的记录会混进「大模型复核」列表，等于把两套结论混算。</li>
 *   <li><b>摘要就是摘要</b>：返回字段里没有 {@code content} / {@code docJson} / {@code baiduOpinions}。
 *       卡片在首页、访问面最广，评论原文不该在这里出现；要看原文请走详情接口（那里有授权和审计）。</li>
 *   <li><b>范围先收口再出数</b>：数据集归属（评论 → 导入批次）与对象级授权（数据集 + SKU）
 *       都<b>先于</b>截断生效，越权记录既不会出现在列表里，也不会出现在 total 里。</li>
 * </ol>
 *
 * <p>时间口径固定为 <b>复核文档版本创建时间</b>（{@code reviewedAt}），窗口左闭右开、与看板/日报的
 * {@code from}/{@code to} 语义一致：取最新版是在窗口过滤<b>之前</b>做的，最新版落在窗口外时宁可不出，
 * 也不退回去展示旧结论。
 */
@Slf4j
@Service
public class NlpReviewSummaryService {

    /** 卡片默认展示条数。 */
    public static final int DEFAULT_LIMIT = 5;
    /** 单次请求上限：首页卡片不是审核工作台，给再多也读不完，只会拖慢首页。 */
    public static final int MAX_LIMIT = 20;
    /** 「最新一版」必须整表按任务取，再做窗口过滤；给个上限防止一次把百万行文档读进内存。 */
    static final int SCAN_LIMIT = 500;

    /** 真实走过复核的文档来源。TEST = 「DeepSeek 凭证缺失，待联调」的占位，不是结论。 */
    static final List<String> REVIEW_DOC_SOURCES = List.of("DEEPSEEK", "HUMAN");

    /** 触发原因 → 人话。机器码原样保留在 {@code triggerReason}，文案只用于展示。 */
    private static final Map<String, String> TRIGGER_LABELS = new LinkedHashMap<>();

    static {
        TRIGGER_LABELS.put("LOW_CONFIDENCE", "百度置信度低于阈值");
        TRIGGER_LABELS.put("TAG_UNCERTAIN", "标签待核验（观点缺失/抽不全）");
        TRIGGER_LABELS.put("OPINION_NO_EVIDENCE", "观点缺原文证据");
        TRIGGER_LABELS.put("OPINION_PARTIAL", "只抽到部分观点");
        TRIGGER_LABELS.put("TAG_UNMAPPED", "标签不在标签树");
        TRIGGER_LABELS.put("TAG_SENTIMENT_CONFLICT", "情感与标签极性冲突");
        TRIGGER_LABELS.put("SENTIMENT_INVALID", "百度情感越界");
        TRIGGER_LABELS.put("NO_JUDGEMENT", "百度未给出判断");
        TRIGGER_LABELS.put("BAIDU_TECHNICAL_TIMEOUT", "百度技术超时");
        TRIGGER_LABELS.put("BAIDU_TECHNICAL_HTTP_5XX", "百度接口 5xx");
        TRIGGER_LABELS.put("BAIDU_TECHNICAL_AUTH", "百度认证失败");
        TRIGGER_LABELS.put("BAIDU_TECHNICAL_NETWORK", "百度网络异常");
        TRIGGER_LABELS.put("BAIDU_TECHNICAL_UNKNOWN", "百度技术故障");
    }

    private final NlpTaskRepository taskRepository;
    private final NlpReviewDocRepository docRepository;
    private final NlpReviewDatasetPort datasetPort;
    private final ReportAccessGuard accessGuard;
    private final ObjectMapper mapper = new ObjectMapper();

    public NlpReviewSummaryService(NlpTaskRepository taskRepository, NlpReviewDocRepository docRepository,
                                   NlpReviewDatasetPort datasetPort, ReportAccessGuard accessGuard) {
        this.taskRepository = taskRepository;
        this.docRepository = docRepository;
        this.datasetPort = datasetPort;
        this.accessGuard = accessGuard;
    }

    /**
     * 首页摘要：只返回摘要字段。
     *
     * @param caller     已通过身份校验的调用者（{@link ReportAccessGuard#requireRead}）
     * @param datasetKey 请求的数据集键；空则回落到服务端配置的数据集（不信任前端拼的值）
     * @param sku        可选 SKU 过滤
     * @param from       复核时间窗口起点（含），空表示不限
     * @param to         复核时间窗口终点（<b>不含</b>），空表示不限
     * @param limit      条数，默认 5、上限 20
     */
    public Map<String, Object> summary(ReportAccessGuard.Caller caller, String datasetKey, String sku,
                                       LocalDate from, LocalDate to, Integer limit) {
        String dataset = strictDataset(datasetKey);
        int size = normalizeLimit(limit);
        String skuFilter = blankToNull(sku);
        LocalDateTime fromTs = from == null ? null : from.atStartOfDay();
        LocalDateTime toTs = to == null ? null : to.atStartOfDay();

        // ① 每个任务的最新一版文档（按任务取 max 版本，不按文档排序后再取最大）
        List<NlpReviewDoc> docs = docRepository.latestDocs(REVIEW_DOC_SOURCES, PageRequest.of(0, SCAN_LIMIT));
        if (docs == null || docs.isEmpty()) {
            return view(dataset, skuFilter, from, to, size, List.of(), 0);
        }
        // 再按任务归并一次：库里的排序/去重不能是唯一防线，Test 占位文档也从这里挡掉
        Map<String, NlpReviewDoc> latest = new LinkedHashMap<>();
        for (NlpReviewDoc doc : docs) {
            if (!REVIEW_DOC_SOURCES.contains(String.valueOf(doc.getSourceKind()).toUpperCase())) {
                continue;
            }
            NlpReviewDoc prev = latest.get(doc.getTaskKey());
            if (prev == null || versionOf(doc) > versionOf(prev)) {
                latest.put(doc.getTaskKey(), doc);
            }
        }
        if (latest.isEmpty()) {
            return view(dataset, skuFilter, from, to, size, List.of(), 0);
        }
        List<String> taskKeys = new ArrayList<>(latest.keySet());
        Map<String, NlpTask> tasks = new HashMap<>();
        for (NlpTask task : taskRepository.findByTaskKeyIn(taskKeys)) {
            tasks.put(task.getTaskKey(), task);
        }

        // ② 数据集归属一次查完（评论 → 导入批次 → 数据集），再逐条过授权
        Map<String, String> inDataset = datasetPort.inDataset(dataset,
                tasks.values().stream().map(NlpTask::getSourceCommentId).toList());

        List<Map<String, Object>> rows = new ArrayList<>();
        int total = 0;
        for (NlpReviewDoc doc : latest.values()) {
            NlpTask task = tasks.get(doc.getTaskKey());
            if (task == null) {
                continue;   // 文档在、任务被删：不凭半条链出数
            }
            if ("TEST".equalsIgnoreCase(task.getSourceKind())) {
                continue;   // 联调样本不进首页（它们在隔离数据集，也不是真实结论）
            }
            if (task.getSourceCommentId() == null || !inDataset.containsKey(task.getSourceCommentId())) {
                continue;   // 不在本次请求的数据集里
            }
            if (skuFilter != null && (task.getSku() == null || !skuFilter.equalsIgnoreCase(task.getSku().trim()))) {
                continue;
            }
            if (!accessGuard.canReadScope(caller, scopeKey(dataset, task.getSku()))) {
                continue;   // 数据集在范围内、但这个 SKU 不在授权里
            }
            LocalDateTime reviewedAt = doc.getCreatedAt() != null ? doc.getCreatedAt() : task.getReviewAt();
            if (!inWindow(reviewedAt, fromTs, toTs)) {
                continue;
            }
            total++;
            rows.add(row(task, doc, inDataset.get(task.getSourceCommentId()), reviewedAt));
        }
        // 稳定排序：复核时间倒序，同一时间按文档 ID 倒序（分页边界不会跳条）；
        // 先排序再截断，否则库里的顺序一变，卡片上「最新 5 条」就不是最新的 5 条
        rows.sort(Comparator
                .comparing((Map<String, Object> r) -> (LocalDateTime) r.get("reviewedAt"),
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(r -> (Long) r.get("docId"), Comparator.nullsLast(Comparator.reverseOrder())));
        List<Map<String, Object>> page = rows.size() > size ? new ArrayList<>(rows.subList(0, size)) : rows;
        return view(dataset, skuFilter, from, to, size, page, total);
    }

    /**
     * 首页摘要的数据集必须是调用方点名的那一个。
     *
     * <p>不能沿用 {@link DatasetScope#resolve} 的「不认识就回落默认数据集」：
     * 页面标着官方数据集却拿演示数据回填，等于把另一个范围的数据当成这个范围的结论。
     * 未点名才用服务端配置的默认值；点名了但格式不认识直接 403。
     */
    private String strictDataset(String datasetKey) {
        if (datasetKey == null || datasetKey.isBlank()) {
            return DatasetScope.configured();
        }
        String strict = DatasetScope.rejectUnknown(datasetKey);
        if (strict != null && !strict.isBlank()) {
            return strict;
        }
        throw new BusinessException(403, "不支持的数据集标识：" + datasetKey.trim()
                + "（应形如 ds:<名称>:demo|user|official），拒绝改用其他数据集展示");
    }

    /**
     * 详情接口的「再校一次权限」：数据集归属 + 对象级（数据集 + SKU）双重校验。
     *
     * <p>与报告读取同一套语义：<b>越权与不存在一律 403</b>，不用 404 泄露「这个 id 有没有」。
     * 管理员口令 / 开放态在 {@link ReportAccessGuard#canReadScope} 里已经放行。
     */
    public void requireReadable(ReportAccessGuard.Caller caller, NlpTask task, String datasetKey, String sku) {
        if (task == null) {
            throw new BusinessException(404, "任务不存在");
        }
        String dataset = strictDataset(datasetKey);
        String taskSku = task.getSku();
        if (sku != null && !sku.isBlank() && (taskSku == null || !sku.trim().equalsIgnoreCase(taskSku.trim()))) {
            throw new BusinessException(403, "越权访问：该复核文档不属于 SKU " + sku.trim());
        }
        String commentId = task.getSourceCommentId();
        if (commentId != null && !commentId.isBlank()) {
            Map<String, String> hit = datasetPort.inDataset(dataset, List.of(commentId));
            if (!hit.containsKey(commentId)) {
                log.warn("nlp doc denied caller={} task={} dataset={} reason=dataset",
                        caller == null ? "anonymous" : caller.logName(), task.getId(), dataset);
                throw new BusinessException(403, "越权访问：该复核文档不在 " + dataset + " 的数据集范围内");
            }
        }
        if (!accessGuard.canReadScope(caller, scopeKey(dataset, taskSku))) {
            log.warn("nlp doc denied caller={} task={} dataset={} sku={} reason=scope",
                    caller == null ? "anonymous" : caller.logName(), task.getId(), dataset, taskSku);
            throw new BusinessException(403, "越权访问：用户 "
                    + (caller == null ? "unknown" : caller.logName()) + " 无权查看 " + dataset
                    + (taskSku == null || taskSku.isBlank() ? "（全盘）" : "（SKU:" + taskSku + "）")
                    + " 的复核文档");
        }
    }

    /** 摘要行：只有摘要字段，没有评论原文、没有文档 JSON。 */
    private Map<String, Object> row(NlpTask task, NlpReviewDoc doc, String platform, LocalDateTime reviewedAt) {
        String trigger = triggerOf(task, doc);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("taskId", task.getId());
        row.put("docId", doc.getId());
        row.put("docVersion", doc.getDocVersion());
        row.put("reviewedAt", reviewedAt);
        row.put("sku", task.getSku());
        // 平台取评论本身的来源平台；评论表没写时退回任务上的采集来源，并且不让空值变成 "null"
        row.put("platform", platform != null && !platform.isBlank() ? platform : blankToNull(task.getSource()));
        row.put("triggerReason", trigger);
        row.put("triggerLabel", triggerLabel(trigger));
        row.put("status", doc.getStatus());
        row.put("source", sourceOf(doc.getSourceKind()));
        row.put("model", doc.getModel());
        row.put("taskStatus", task.getStatus());
        return row;
    }

    private Map<String, Object> view(String dataset, String sku, LocalDate from, LocalDate to, int limit,
                                     List<Map<String, Object>> rows, int total) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", rows);
        out.put("total", total);           // 授权过滤后、截断前的条数
        out.put("returned", rows.size());
        out.put("limit", limit);
        out.put("truncated", total > rows.size());
        out.put("datasetKey", dataset);
        out.put("sku", sku);
        out.put("from", from == null ? null : from.toString());
        out.put("to", to == null ? null : to.toString());
        out.put("timeField", "reviewedAt");
        out.put("timeBasis", "按复核文档版本创建时间（reviewedAt）统计，左闭右开 [from, to)；"
                + "最新一版先取再按窗口过滤，最新版在窗口外不会退回展示旧结论");
        out.put("sources", REVIEW_DOC_SOURCES);
        out.put("generatedAt", LocalDateTime.now().toString());
        return out;
    }

    /** 为什么送 DeepSeek：以复核当时的文档记录为准，任务上的 gateReason 只作为旧数据的兜底。 */
    private String triggerOf(NlpTask task, NlpReviewDoc doc) {
        if (doc != null && doc.getDocJson() != null && !doc.getDocJson().isBlank()) {
            try {
                JsonNode node = mapper.readTree(doc.getDocJson());
                String fromDoc = node.path("triggerReason").asText("");
                if (!fromDoc.isBlank()) {
                    return fromDoc;
                }
            } catch (Exception ignored) {
                // 文档 JSON 坏了不影响摘要：退回任务字段
            }
        }
        return blankToNull(task.getGateReason()) == null ? "UNKNOWN" : task.getGateReason().trim();
    }

    /** 触发原因人话；未收录的机器码原样回显，不硬编成「其他」。 */
    static String triggerLabel(String reason) {
        if (reason == null || reason.isBlank()) {
            return "未知原因";
        }
        String known = TRIGGER_LABELS.get(reason);
        if (known != null) {
            return known;
        }
        if (reason.startsWith("BAIDU_TECHNICAL_")) {
            return "百度技术故障";
        }
        return reason;
    }

    /**
     * 结论来源。BAIDU_FIRST 只会出现在「百度直接判定、没有复核文档」的任务上——
     * 这类记录按设计不进本列表，枚举保留是为了让前端/日报用同一套词表，不用各自猜。
     */
    static String sourceOf(String docSourceKind) {
        if ("HUMAN".equalsIgnoreCase(docSourceKind)) {
            return "HUMAN";
        }
        if ("DEEPSEEK".equalsIgnoreCase(docSourceKind)) {
            return "DEEPSEEK_REVIEW";
        }
        return "BAIDU_FIRST";
    }

    /** 对象级授权的范围键：数据集 + SKU（全盘为 {@code null}，只有整个数据集的授权能覆盖）。 */
    static String scopeKey(String dataset, String sku) {
        if (sku == null || sku.isBlank()) {
            return dataset;
        }
        return dataset + "|sku:" + sku.trim();
    }

    static int normalizeLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_LIMIT;
        }
        return Math.min(Math.max(limit, 1), MAX_LIMIT);
    }

    private static boolean inWindow(LocalDateTime at, LocalDateTime from, LocalDateTime to) {
        if (from == null && to == null) {
            return true;
        }
        if (at == null) {
            return false;   // 时间未知的文档不进有窗口的列表：宁可少一条，不冒充落在窗口内
        }
        if (from != null && at.isBefore(from)) {
            return false;
        }
        return to == null || at.isBefore(to);
    }

    /** 任务自身的数据集：请求指定优先，其次评论批次回推，最后回落到服务端配置。 */
    private String resolveTaskDataset(NlpTask task, String datasetKey) {
        if (datasetKey != null && !datasetKey.isBlank()) {
            return DatasetScope.resolve(datasetKey, DatasetScope.configured());
        }
        String batchDataset = datasetPort.batchDatasetOf(task.getSourceCommentId());
        String normalized = JpaNlpReviewDatasetPort.normalizeDataset(batchDataset, DatasetScope.configured());
        if (normalized != null) {
            return normalized;
        }
        return DatasetScope.configured();
    }

    private static int versionOf(NlpReviewDoc doc) {
        return doc.getDocVersion() == null ? 0 : doc.getDocVersion();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
