package com.xiaomi.eagle.nlp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.security.AdminGuard;
import com.xiaomi.eagle.report.ReportAccessGuard;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** NLP 复核记录的读写入口；写操作沿用管理员口令。 */
@RestController
@RequestMapping("/api/nlp")
public class NlpController {

    private final NlpTaskRepository taskRepository;
    private final NlpReviewDocRepository docRepository;
    private final NlpDispatchService dispatchService;
    private final NlpGateService gate;
    private final NlpPublishService publishService;
    private final NlpProperties properties;
    private final ObjectProvider<BaiduNlpPort> baiduProvider;
    private final AdminGuard adminGuard;
    private final NlpReviewSummaryService summaryService;
    private final ReportAccessGuard accessGuard;
    private final ObjectMapper mapper = new ObjectMapper();

    public NlpController(NlpTaskRepository taskRepository, NlpReviewDocRepository docRepository,
                         NlpDispatchService dispatchService, NlpGateService gate,
                         NlpPublishService publishService, NlpProperties properties,
                         ObjectProvider<BaiduNlpPort> baiduProvider, AdminGuard adminGuard,
                         NlpReviewSummaryService summaryService, ReportAccessGuard accessGuard) {
        this.taskRepository = taskRepository;
        this.docRepository = docRepository;
        this.dispatchService = dispatchService;
        this.gate = gate;
        this.publishService = publishService;
        this.properties = properties;
        this.baiduProvider = baiduProvider;
        this.adminGuard = adminGuard;
        this.summaryService = summaryService;
        this.accessGuard = accessGuard;
    }

    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status() {
        Map<String, Object> map = new LinkedHashMap<>();
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String status : List.of(NlpTask.PENDING, NlpTask.WAITING_BAIDU, NlpTask.WAITING_MODEL,
                NlpTask.REVIEWING, NlpTask.PASSED, NlpTask.NEED_HUMAN, NlpTask.PUBLISHED,
                NlpTask.PUBLISH_PENDING, NlpTask.FAILED, NlpTask.SUPERSEDED)) {
            counts.put(status, taskRepository.countByStatus(status));
        }
        map.put("counts", counts);
        map.put("taxonomyTags", gate.taxonomyTags());
        // 只报「开关是否真的生效」，不回显任何凭证
        BaiduNlpPort baidu = baiduProvider.getIfAvailable();
        map.put("baiduConfigured", baidu != null && baidu.configured());
        map.put("minConfidence", properties.getMinConfidence());
        return ApiResponse.ok(map);
    }

    @GetMapping("/tasks")
    public ApiResponse<Map<String, Object>> tasks(@RequestParam(required = false) String status,
                                     @RequestParam(required = false) String kind,
                                     @RequestParam(required = false) String q,
                                     @RequestParam(defaultValue = "0") int page,
                                     @RequestParam(defaultValue = "20") int size) {
        Page<NlpTask> result = taskRepository.search(blankToNull(status), blankToNull(kind), blankToNull(q),
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100)));
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("total", result.getTotalElements());
        map.put("page", result.getNumber());
        map.put("size", result.getSize());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (NlpTask task : result.getContent()) {
            rows.add(view(task));
        }
        map.put("items", rows);
        return ApiResponse.ok(map);
    }

    /**
     * 首页「NLP 大模型复核」摘要：只有摘要字段（taskId / 版本 / 时间 / SKU / 平台 / 触发原因 / 状态 / 来源）。
     *
     * <p>三条硬约束，改之前先看这里：
     * <ol>
     *   <li><b>不返回评论原文</b>——摘要查询连 {@code content} 列都不读；</li>
     *   <li><b>只列真实走过复核的记录</b>——百度已明确判定的任务没有复核文档，天然不进；</li>
     *   <li><b>先收口再出数</b>——身份走报告读取守卫，数据集 + SKU 走对象级授权，
     *       越权记录既不进 items 也不进 total。</li>
     * </ol>
     *
     * @param datasetKey 数据集键（服务端会校验，非法则回落默认数据集）
     * @param sku        可选 SKU
     * @param from       复核时间起点（含），ISO 日期
     * @param to         复核时间终点（<b>不含</b>），与看板/日报同一语义
     * @param limit      默认 5、上限 20
     */
    @GetMapping("/review-docs/summary")
    public ApiResponse<Map<String, Object>> reviewDocSummary(
            @RequestHeader HttpHeaders headers,
            @RequestParam(required = false) String datasetKey,
            @RequestParam(required = false) String sku,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) Integer limit) {
        ReportAccessGuard.Caller caller = accessGuard.requireRead(headers, "查看 NLP 复核摘要");
        return ApiResponse.ok(summaryService.summary(caller, datasetKey, sku, from, to, limit));
    }

    /**
     * 详情：任务 + 全部复核文档版本（旧结论保留，便于审计）。
     *
     * <p><b>只读</b>：这里只查两张表并把已落库的结论拼出来，不调用百度 / DeepSeek，
     * 不创建任务、不推进状态。首页卡片的「查看文档」与审核页共用这一个接口。
     *
     * <p>权限每次请求都重新校验（身份 → 数据集归属 → 数据集 + SKU），
     * 不复用任何前端传来的「已授权」标记：越权一律 403。
     */
    @GetMapping("/tasks/{id}")
    public ApiResponse<Map<String, Object>> detail(
            @PathVariable long id,
            @RequestHeader HttpHeaders headers,
            @RequestParam(required = false) String datasetKey,
            @RequestParam(required = false) String sku) {
        ReportAccessGuard.Caller caller = accessGuard.requireRead(headers, "查看 NLP 复核文档");
        NlpTask task = taskRepository.findById(id).orElseThrow(
                () -> new com.xiaomi.eagle.common.BusinessException(404, "任务不存在"));
        summaryService.requireReadable(caller, task, datasetKey, sku);
        Map<String, Object> map = view(task);
        List<Map<String, Object>> docs = new ArrayList<>();
        for (NlpReviewDoc doc : docRepository.findByTaskKeyOrderByDocVersionAsc(task.getTaskKey())) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", doc.getId());
            row.put("version", doc.getDocVersion());
            row.put("status", doc.getStatus());
            row.put("sourceKind", doc.getSourceKind());
            row.put("model", doc.getModel());
            row.put("createdAt", doc.getCreatedAt());
            try {
                row.put("doc", mapper.readTree(doc.getDocJson()));
            } catch (Exception e) {
                row.put("doc", doc.getDocJson());
            }
            docs.add(row);
        }
        map.put("docs", docs);
        return ApiResponse.ok(map);
    }

    /** 人工结论：只新增一版文档并推进任务，不改历史文档。 */
    @PostMapping("/tasks/{id}/decision")
    public ApiResponse<Map<String, Object>> decide(@PathVariable long id,
                                      @RequestHeader(value = "X-Admin-Token", required = false) String token,
                                      @RequestHeader(value = "X-Operator", required = false) String operator,
                                      @RequestBody Map<String, Object> body) {
        String who = adminGuard.require(token, operator, "NLP 人工结论");
        NlpTask task = taskRepository.findById(id).orElseThrow(
                () -> new com.xiaomi.eagle.common.BusinessException(404, "任务不存在"));
        String action = String.valueOf(body.getOrDefault("action", "NEED_HUMAN"));
        if (!"PASS".equals(action) && !"NEED_HUMAN".equals(action)) {
            throw new com.xiaomi.eagle.common.BusinessException(400, "action 只能是 PASS 或 NEED_HUMAN");
        }
        List<String> tags = new ArrayList<>();
        Object rawTags = body.get("tags");
        if (rawTags instanceof List<?> list) {
            for (Object t : list) {
                String tag = String.valueOf(t);
                if (!gate.taxonomyTags().contains(tag)) {
                    throw new com.xiaomi.eagle.common.BusinessException(400, "标签不在标签树：" + tag);
                }
                tags.add(tag);
            }
        }
        ObjectNode payload = mapper.createObjectNode();
        payload.put("decision", action);
        payload.put("operator", who);
        payload.put("note", String.valueOf(body.getOrDefault("note", "")));
        payload.put("checkedAt", LocalDateTime.now().toString());
        ArrayNode tagsNode = payload.putArray("tags");
        tags.forEach(tagsNode::add);
        if (body.get("sku") != null) {
            task.setSku(String.valueOf(body.get("sku")));
        }
        if (body.get("sentiment") != null) {
            task.setBaiduSentiment(String.valueOf(body.get("sentiment")));
        }
        int version = docRepository.findByTaskKeyOrderByDocVersionAsc(task.getTaskKey()).size() + 1;
        NlpReviewDoc doc = new NlpReviewDoc();
        doc.setTaskKey(task.getTaskKey());
        doc.setDocVersion(version);
        doc.setStatus("PASS".equals(action) ? "PASSED" : "NEED_HUMAN");
        doc.setSourceKind("HUMAN");
        doc.setDocJson(payload.toString());
        doc.setModel("human");
        doc.setPromptVersion("human-v1");
        doc.setCreatedAt(LocalDateTime.now());
        doc.setUpdatedAt(LocalDateTime.now());
        doc = docRepository.save(doc);

        task.setTags(tags.isEmpty() ? task.getTags() : String.join(",", tags));
        task.setReviewDocId(doc.getId());
        task.setReviewStatus(doc.getStatus());
        task.setReviewAt(LocalDateTime.now());
        task.setStatus("PASS".equals(action) ? NlpTask.PASSED : NlpTask.NEED_HUMAN);
        task.setUpdatedAt(LocalDateTime.now());
        taskRepository.save(task);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("taskId", task.getId());
        result.put("docVersion", doc.getDocVersion());
        result.put("status", task.getStatus());
        if ("PASS".equals(action)) {
            try {
                result.put("mongoDocId", publishService.publish(task));
                task.setStatus(NlpTask.PUBLISHED);
                taskRepository.save(task);
                result.put("status", task.getStatus());
            } catch (NlpPublishService.PublishUnavailable e) {
                task.setStatus(NlpTask.PUBLISH_PENDING);
                task.setPublishStatus("PENDING");
                task.setLastError(e.getMessage());
                taskRepository.save(task);
                result.put("status", task.getStatus());
                result.put("publishError", e.getMessage());
            }
        }
        return ApiResponse.ok(result);
    }

    @PostMapping("/run")
    public ApiResponse<Map<String, Object>> run(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                   @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "手动触发 NLP 调度");
        return ApiResponse.ok(dispatchService.runOnce());
    }

    /**
     * 历史 WAITING_BAIDU 恢复：百度开关与凭证就绪后，把当前治理版本的等待任务放回 PENDING。
     *
     * <p>只重排队，不改历史结论（复核文档、已发布文档都不动）；{@code advance=true} 时立即推一轮，
     * 不传则由 60s 定时调度接手。
     */
    @PostMapping("/waiting-baidu/resume")
    public ApiResponse<Map<String, Object>> resumeWaitingBaidu(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator,
            @RequestParam(defaultValue = "false") boolean advance) {
        adminGuard.require(token, operator, "恢复 WAITING_BAIDU 任务");
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("requeued", dispatchService.resumeWaitingBaidu());
        map.put("waiting", taskRepository.countByStatus(NlpTask.WAITING_BAIDU));
        if (advance) {
            map.put("run", dispatchService.runOnce());
        }
        return ApiResponse.ok(map);
    }

    /** 联调用的脱敏测试任务：走同一套门禁与保存逻辑，标记 TEST，不等同于百度初判。 */
    @PostMapping("/test-task")
    public ApiResponse<Map<String, Object>> testTask(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                        @RequestHeader(value = "X-Operator", required = false) String operator,
                                        @RequestBody Map<String, Object> body) {
        adminGuard.require(token, operator, "创建测试复核任务");
        String content = String.valueOf(body.getOrDefault("content", ""));
        if (content.isBlank()) {
            throw new com.xiaomi.eagle.common.BusinessException(400, "content 不能为空");
        }
        NlpTask task = dispatchService.createTestTask(content, body.get("sku") == null ? null
                : String.valueOf(body.get("sku")));
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("taskId", task.getId());
        map.put("taskKey", task.getTaskKey());
        map.put("sourceKind", task.getSourceKind());
        return ApiResponse.ok(map);
    }

    private Map<String, Object> view(NlpTask task) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", task.getId());
        row.put("govVersion", task.getGovVersion());
        row.put("source", task.getSource());
        row.put("sourceCommentId", task.getSourceCommentId());
        row.put("sku", task.getSku());
        row.put("content", task.getContent());
        row.put("publishTime", task.getPublishTime());
        row.put("status", task.getStatus());
        row.put("sourceKind", task.getSourceKind());
        row.put("gateReason", task.getGateReason());
        row.put("gateSentiment", task.getGateSentiment());
        row.put("gateTag", task.getGateTag());
        row.put("gateThreshold", task.getGateThreshold());
        row.put("baiduSentiment", task.getBaiduSentiment());
        row.put("baiduConfidence", task.getBaiduConfidence());
        row.put("baiduSkipReason", task.getBaiduSkipReason());
        row.put("tags", task.getTags());
        row.put("reviewStatus", task.getReviewStatus());
        row.put("publishStatus", task.getPublishStatus());
        row.put("mongoDocId", task.getMongoDocId());
        row.put("esDocId", task.getEsDocId());
        row.put("lastError", task.getLastError());
        row.put("createdAt", task.getCreatedAt());
        row.put("updatedAt", task.getUpdatedAt());
        return row;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
