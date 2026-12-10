package com.xiaomi.eagle.ai.conversation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.entity.AiAgentRun;
import com.xiaomi.eagle.entity.AiConversation;
import com.xiaomi.eagle.entity.AiConversationMessage;
import com.xiaomi.eagle.repository.AiAgentRunRepository;
import com.xiaomi.eagle.repository.AiConversationMessageRepository;
import com.xiaomi.eagle.repository.AiConversationRepository;
import com.xiaomi.eagle.service.BeautyDemoDatasetService;
import com.xiaomi.eagle.dto.ViewModels;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 会话与运行记录服务：归属、历史、幂等、软删除都在这里。
 *
 * <p>归属只认匿名 cookie 的 SHA-256，不认 body/query 里的 owner；
 * 所有查询都带 ownerHash 条件，越权和不存在同样返回 404，避免探测他人会话。
 *
 * <p>历史与翻页按 (createdAt,id) 双游标从「最近」向前取，避免长会话只读到最早几条；
 * 数据集版本变化只拦「继续对话」，历史查看和删除仍然可用。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiConversationService {

    private static final int MAX_TITLE = 80;
    private static final int MAX_TURNS = 10;
    private static final int MAX_HISTORY_CHARS = 20000;
    private static final int DETAIL_MESSAGES = 50;

    private final AiConversationRepository conversationRepository;
    private final AiConversationMessageRepository messageRepository;
    private final AiAgentRunRepository runRepository;
    private final BeautyDemoDatasetService datasetService;
    private final com.xiaomi.eagle.repository.CommentRepository commentRepository;
    private final AiProperties properties;
    private final ObjectMapper objectMapper;
    /** 只用于读当前路由提示词版本：版本变化后旧待澄清计划要求重新确认。 */
    private final com.xiaomi.eagle.ai.routing.RouterPromptProvider routerPromptProvider;

    /** 启动时把本应用残留的 RUNNING 标成 PROCESS_INTERRUPTED，不重放模型请求。 */
    @PostConstruct
    public void markInterrupted() {
        try {
            List<AiAgentRun> stuck = runRepository.findByStateAndStartedAtAfter("RUNNING",
                    Instant.now().minus(30, ChronoUnit.DAYS));
            for (AiAgentRun run : stuck) {
                run.setState("FAILED");
                run.setErrorCode("PROCESS_INTERRUPTED");
                run.setFinishedAt(Instant.now());
                runRepository.save(run);
            }
            if (!stuck.isEmpty()) {
                log.info("ai.runs interrupted={}", stuck.size());
            }
        } catch (RuntimeException e) {
            log.warn("ai.runs recover skipped: {}", e.getMessage());
        }
    }

    public String ownerHash(String cookieValue) {
        if (!StringUtils.hasText(cookieValue)) {
            return null;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(cookieValue.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 真实数据集版本：优先用已完成数据集/导入批次的 list_version；
     * 正式环境没有演示数据集（或空库）时退化为评论水位，绝不因为查不到演示包而让建会话失败。
     */
    public String datasetVersion() {
        try {
            ViewModels.DatasetView dataset = datasetService.current();
            String version = dataset == null ? null : dataset.getDatasetVersion();
            if (StringUtils.hasText(version)) {
                return version;
            }
            if (dataset != null && dataset.getStartDate() != null && dataset.getEndDate() != null) {
                return "range:" + dataset.getStartDate() + "~" + dataset.getEndDate();
            }
        } catch (RuntimeException e) {
            log.info("ai.session dataset version fallback: {}", e.getMessage());
        }
        long count;
        String latest;
        try {
            count = commentRepository.count();
            latest = commentRepository.findFirstByPublishTimeNotNullOrderByPublishTimeDesc()
                    .map(c -> String.valueOf(c.getPublishTime())).orElse("none");
        } catch (RuntimeException e) {
            return "db:unknown";
        }
        return "db:" + count + ":last=" + latest;
    }

    @Transactional
    public AiConversationModels.SessionView create(String owner, LocalDate businessDate, JsonNode context,
                                                   String firstQuestion) {
        AiConversation c = new AiConversation();
        c.setId(UUID.randomUUID().toString());
        c.setOwnerHash(owner);
        c.setTitle(title(firstQuestion));
        c.setBusinessDate(businessDate);
        c.setDatasetVersion(datasetVersion());
        c.setContextJson(context == null ? null : context.toString());
        c.setCreatedAt(Instant.now());
        c.setUpdatedAt(c.getCreatedAt());
        conversationRepository.save(c);
        return view(c);
    }

    @Transactional(readOnly = true)
    public AiConversationModels.PageView<AiConversationModels.SessionView> list(String owner, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), 50);
        Page<AiConversation> rows = conversationRepository
                .findByOwnerHashAndDeletedAtIsNullOrderByUpdatedAtDescIdDesc(owner,
                        PageRequest.of(Math.max(page, 0), safeSize));
        List<AiConversationModels.SessionView> items = rows.map(this::view).getContent();
        return new AiConversationModels.PageView<>(items, Math.max(page, 0), safeSize, rows.getTotalElements());
    }

    /** 详情只取最近 50 条：长会话刷新时不需要把全部历史一次拉到浏览器。 */
    @Transactional(readOnly = true)
    public AiConversationModels.SessionDetail detail(String owner, String id) {
        AiConversation c = requireReadable(owner, id);
        List<AiConversationMessage> rows = messageRepository
                .findByConversationIdOrderByCreatedAtDescIdDesc(id, PageRequest.of(0, DETAIL_MESSAGES));
        List<AiConversationMessage> ordered = new ArrayList<>(rows);
        Collections.reverse(ordered);
        List<AiConversationModels.ChatMessage> messages = ordered.stream().map(this::message).toList();
        return new AiConversationModels.SessionDetail(view(c), messages);
    }

    /**
     * 更早消息：before 为当前最旧一条消息 id，按 (createdAt,id) 双游标向前取一页，
     * 返回正序（便于前端 prepend），不会永远返回最早一页。
     */
    @Transactional(readOnly = true)
    public List<AiConversationModels.ChatMessage> messages(String owner, String id, String before, int size) {
        AiConversation c = requireReadable(owner, id);
        int safeSize = Math.min(Math.max(size, 1), 50);
        List<AiConversationMessage> rows;
        if (StringUtils.hasText(before)) {
            AiConversationMessage cursor = messageRepository.findById(before)
                    .filter(m -> m.getConversationId().equals(c.getId()))
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "消息不存在"));
            rows = messageRepository.findBeforeCursor(id, cursor.getCreatedAt(), cursor.getId(),
                    PageRequest.of(0, safeSize));
        } else {
            rows = messageRepository.findByConversationIdOrderByCreatedAtDescIdDesc(id,
                    PageRequest.of(0, safeSize));
        }
        List<AiConversationMessage> ordered = new ArrayList<>(rows);
        Collections.reverse(ordered);
        return ordered.stream().map(this::message).toList();
    }

    @Transactional
    public void delete(String owner, String id) {
        AiConversation c = requireReadable(owner, id);
        for (AiAgentRun run : runRepository.findByConversationIdAndState(id, "RUNNING")) {
            finishRun(owner, run.getRequestId(), "CANCELLED", null,
                    Map.of("errorCode", "SESSION_DELETED"), "会话被删除");
        }
        c.setDeletedAt(Instant.now());
        c.setUpdatedAt(c.getDeletedAt());
        conversationRepository.save(c);
    }

    /** 只校验归属与未删除：历史查看、删除、运行查询都用它。 */
    @Transactional(readOnly = true)
    public AiConversation requireReadable(String owner, String id) {
        return conversationRepository.findByIdAndOwnerHashAndDeletedAtIsNull(id, owner)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在"));
    }

    /** 继续对话才校验数据集版本；版本变化后旧会话仍可读可删。 */
    @Transactional(readOnly = true)
    public AiConversation require(String owner, String id) {
        AiConversation c = requireReadable(owner, id);
        if (StringUtils.hasText(c.getDatasetVersion()) && !c.getDatasetVersion().equals(datasetVersion())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "DATASET_CHANGED: 数据集已更新，请新建会话");
        }
        return c;
    }

    @Transactional
    public void appendMessage(String conversationId, String requestId, String role, Object payload) {
        messageRepository.findFirstByConversationIdAndRequestIdAndRole(conversationId, requestId, role)
                .ifPresent(existing -> {
                    throw new IllegalStateException("消息已存在");
                });
        AiConversationMessage m = new AiConversationMessage();
        m.setId(UUID.randomUUID().toString());
        m.setConversationId(conversationId);
        m.setRequestId(requestId);
        m.setRole(role);
        m.setContentJson(write(payload));
        m.setCreatedAt(Instant.now());
        messageRepository.save(m);
        conversationRepository.findById(conversationId).ifPresent(c -> {
            c.setUpdatedAt(m.getCreatedAt());
            conversationRepository.save(c);
        });
    }

    /**
     * 最近 N 轮成功问答：只认 SUCCEEDED 的 requestId 的 USER/ASSISTANT 对，
     * 失败轮不会和下一次 assistant 拼成一对；超过字符上限从最旧整轮丢弃，不截半轮。
     */
    /**
     * 读取该会话最近一次仍未解决的待澄清计划（TTL 15 分钟）。
     *
     * <p>数据来自既有 ASSISTANT 消息的 answer.pendingRoute，不新建存储；调用方已经过
     * owner 归属校验。过期、跨数据集、路由版本变化一律返回 null——旧范围不能直接复用。
     */
    @Transactional(readOnly = true)
    public com.xiaomi.eagle.ai.routing.RouteModels.PendingRoute pendingRoute(String conversationId) {
        List<AiConversationMessage> rows = messageRepository
                .findByConversationIdOrderByCreatedAtDescIdDesc(conversationId, PageRequest.of(0, 4));
        for (AiConversationMessage row : rows) {
            if (!"ASSISTANT".equalsIgnoreCase(row.getRole())) {
                continue;
            }
            JsonNode root = read(row.getContentJson());
            if (root == null) {
                return null;
            }
            JsonNode node = root.path("answer").path("pendingRoute");
            com.xiaomi.eagle.ai.routing.RouteModels.PendingRoute pending =
                    com.xiaomi.eagle.ai.routing.PendingRouteCodec.fromNode(
                            node.isMissingNode() || node.isNull() ? null : node);
            if (pending == null) {
                return null;
            }
            boolean valid = com.xiaomi.eagle.ai.routing.PendingRouteCodec.stillValid(pending,
                    routerPromptProvider.version(), datasetVersion(), java.time.Duration.ofMinutes(15));
            return valid ? pending : null;
        }
        return null;
    }

    /**
     * 读取迁移问答链路的待补参草案（最近一条 ASSISTANT 消息里的 answer.pendingRoute）。
     *
     * <p>与路由链路共用同一个字段，靠 {@code kind} 区分；这里只负责把 JSON 取出来，
     * 有效性（TTL / 数据集 / 提示词版本 / 轮数）由迁移链路自己校验——会话服务不该知道
     * 另一条链路的版本规则。
     */
    @Transactional(readOnly = true)
    public Map<String, Object> pendingChatDraft(String conversationId) {
        List<AiConversationMessage> rows = messageRepository
                .findByConversationIdOrderByCreatedAtDescIdDesc(conversationId, PageRequest.of(0, 4));
        for (AiConversationMessage row : rows) {
            if (!"ASSISTANT".equalsIgnoreCase(row.getRole())) {
                continue;
            }
            JsonNode root = read(row.getContentJson());
            if (root == null) {
                return null;
            }
            JsonNode node = root.path("answer").path("pendingRoute");
            if (node.isMissingNode() || node.isNull() || !node.isObject()) {
                return null;
            }
            return objectMapper.convertValue(node, new com.fasterxml.jackson.core.type.TypeReference<>() {
            });
        }
        return null;
    }

    @Transactional(readOnly = true)
    public String history(String conversationId) {
        return history(conversationId, null);
    }
    /** 历史长度取请求快照：同一请求里「预算/次数/历史」必须同一版本，不能各读一次全局值。 */
    @Transactional(readOnly = true)
    public String history(String conversationId, com.xiaomi.eagle.ai.prompt.AiRuntimeSettings settings) {
        int turns = settings == null ? properties.getHistoryTurns() : settings.historyTurns();
        int chars = settings == null ? properties.getHistoryChars() : settings.historyChars();
        int limit = Math.max(1, Math.min(turns, MAX_TURNS));
        int charLimit = Math.min(MAX_HISTORY_CHARS, Math.max(1000, chars));
        List<AiAgentRun> runs = runRepository
                .findByConversationIdAndStateOrderByStartedAtDescIdDesc(conversationId, "SUCCEEDED",
                        PageRequest.of(0, limit * 2));
        List<String> pairs = new ArrayList<>();
        for (AiAgentRun run : runs) {
            if (pairs.size() >= limit) {
                break;
            }
            List<AiConversationMessage> rows = messageRepository
                    .findByConversationIdAndRequestIdOrderByCreatedAtAsc(conversationId, run.getRequestId());
            String user = null;
            String assistant = null;
            for (AiConversationMessage m : rows) {
                JsonNode node = read(m.getContentJson());
                String text = node == null ? "" : node.path("text").asText(
                        node.path("answer").path("answer").asText(""));
                if ("USER".equals(m.getRole())) {
                    user = text;
                } else if ("ASSISTANT".equals(m.getRole())) {
                    assistant = text;
                }
            }
            if (StringUtils.hasText(user) && StringUtils.hasText(assistant)) {
                pairs.add("用户：" + user + "\n回答：" + clip(assistant, 800));
            }
        }
        Collections.reverse(pairs);
        while (!pairs.isEmpty() && String.join("\n", pairs).length() > charLimit) {
            pairs.remove(0);
        }
        return String.join("\n", pairs);
    }

    public Optional<AiAgentRun> findRun(String owner, String requestId) {
        return runRepository.findByOwnerHashAndRequestId(owner, requestId);
    }

    /** 运行查询：必须同时属于该会话，跨会话一律 404，不泄漏别的会话。 */
    public Optional<AiAgentRun> findRun(String owner, String conversationId, String requestId) {
        return runRepository.findByOwnerHashAndRequestId(owner, requestId)
                .filter(run -> conversationId.equals(run.getConversationId()));
    }

    @Transactional
    public AiAgentRun startRun(String owner, String conversationId, String requestId, String requestHash) {
        return startRun(owner, conversationId, requestId, requestHash, null);
    }

    /**
     * 运行记录必须写本请求实际配置：promptVersion 用 effectiveConfigVersion，
     * 另外存两份声明版本、两份内容哈希和来源，便于证明「A 请求旧版本、B 请求新版本」。
     */
    @Transactional
    public AiAgentRun startRun(String owner, String conversationId, String requestId, String requestHash,
                               com.xiaomi.eagle.ai.prompt.AiConfigSnapshot snapshot) {
        AiAgentRun run = new AiAgentRun();
        run.setId(UUID.randomUUID().toString());
        run.setOwnerHash(owner);
        run.setConversationId(conversationId);
        run.setRequestId(requestId);
        run.setRequestHash(requestHash);
        run.setState("RUNNING");
        com.xiaomi.eagle.ai.prompt.AiRuntimeSettings runtime =
                snapshot == null ? null : snapshot.runtimeSettings();
        run.setProvider(runtime == null ? properties.getProvider() : runtime.provider());
        run.setModel(runtime == null ? properties.getModel() : runtime.model());
        run.setPromptVersion(snapshot == null ? properties.getPromptVersion()
                : snapshot.effectiveConfigVersion());
        if (snapshot != null) {
            run.setPromptDeclaredVersion(snapshot.promptDeclaredVersion());
            run.setRuntimeDeclaredVersion(snapshot.runtimeDeclaredVersion());
            run.setPromptContentHash(snapshot.promptContentHash());
            run.setRuntimeContentHash(snapshot.runtimeContentHash());
            run.setConfigSource(snapshot.promptsSource() + "/" + snapshot.runtimeSource());
        }
        run.setDatasetVersion(datasetVersion());
        run.setStartedAt(Instant.now());
        run.setModelCalls(0);
        run.setToolCalls(0);
        return runRepository.save(run);
    }

    /**
     * 终态条件写入：只有 RUNNING 能转终态，返回是否真的写入。
     * 取消/成功/删除竞态下先提交者胜出；后到者返回 false，调用方不得再写成功消息。
     */
    @Transactional
    public boolean finishRun(String owner, String requestId, String state, Object answer,
                             Map<String, Object> extra, String reason) {
        Map<String, Object> e = extra == null ? Map.of() : extra;
        Long elapsed = e.get("elapsedMs") instanceof Number n ? n.longValue() : null;
        if (elapsed == null) {
            // 调用方没给耗时：按真实 startedAt 计算，保证每个终态都有 elapsedMs。
            elapsed = runRepository.findByOwnerHashAndRequestId(owner, requestId)
                    .map(r -> r.getStartedAt() == null ? null
                            : Math.max(0L, Duration.between(r.getStartedAt(), Instant.now()).toMillis()))
                    .orElse(null);
        }
        int updated = runRepository.finishIfRunning(owner, requestId, state, Instant.now(), elapsed,
                answer == null ? null : write(answer),
                e.get("provider") == null ? null : String.valueOf(e.get("provider")),
                e.get("modelCalls") instanceof Number m1 ? m1.intValue() : null,
                e.get("toolCalls") instanceof Number m2 ? m2.intValue() : null,
                e.get("toolTrace") == null ? null : write(e.get("toolTrace")),
                clipNullable(reason, 240),
                e.get("errorCode") == null ? null : String.valueOf(e.get("errorCode")),
                e.get("inputTokens") instanceof Number m3 ? m3.intValue() : null,
                e.get("outputTokens") instanceof Number m4 ? m4.intValue() : null);
        return updated > 0;
    }

    /**
     * 成功收尾：同一短事务里写最终答案、ASSISTANT 消息和 SUCCEEDED。
     * 若运行已被取消/删除（条件更新 0 行），整个事务不提交，也就不存在"取消后又写成功消息"。
     */
    @Transactional
    public boolean completeSuccess(String owner, String conversationId, String requestId,
                                   Object answerPayload, String text, Map<String, Object> extra,
                                   String reason) {
        boolean updated = finishRun(owner, requestId, "SUCCEEDED", answerPayload, extra, reason);
        if (!updated) {
            // 条件更新 0 行：说明已被取消/删除抢占，直接返回，不写消息，调用方不得发 completed。
            return false;
        }
        try {
            appendMessage(conversationId, requestId, "ASSISTANT", Map.of(
                    "text", text == null ? "" : text,
                    "answer", answerPayload == null ? Map.of() : answerPayload,
                    "provider", extra == null ? "rule" : String.valueOf(extra.getOrDefault("provider", "rule"))));
        } catch (IllegalStateException e) {
            log.info("ai.stream duplicate assistant message requestId={}", requestId);
        }
        return true;
    }

    public AiConversationModels.RunSummary summary(AiAgentRun run) {
        return new AiConversationModels.RunSummary(run.getId(), run.getRequestId(), run.getState(),
                run.getProvider(), run.getModel(), run.getStartedAt(), run.getFinishedAt(), run.getElapsedMs(),
                run.getModelCalls(), run.getToolCalls(), run.getFallbackReason(), run.getErrorCode(),
                tools(run), dataSources(run));
    }

    /** 运行详情：断线恢复只需要这一个接口，不重新触发模型。 */
    public AiConversationModels.RunDetail detail(AiAgentRun run) {
        return new AiConversationModels.RunDetail(run.getId(), run.getRequestId(), run.getConversationId(),
                run.getState(), run.getProvider(), run.getModel(), run.getFallbackReason(), run.getErrorCode(),
                read(run.getAnswerJson()), run.getModelCalls(), run.getToolCalls(), tools(run),
                dataSources(run), run.getInputTokens(), run.getOutputTokens(), run.getStartedAt(), run.getFinishedAt(),
                run.getElapsedMs());
    }

    public AiConversationModels.SessionView view(AiConversation c) {
        return new AiConversationModels.SessionView(c.getId(), c.getTitle(), c.getBusinessDate(),
                c.getDatasetVersion(), read(c.getContextJson()), c.getCreatedAt(), c.getUpdatedAt());
    }

    public JsonNode read(String json) {
        if (!StringUtils.hasText(json)) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    public String write(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return null;
        }
    }

    public String requestHash(String text, String date) {
        return ownerHash(text + "|" + date);
    }

    /** 幂等比较用：覆盖规范化 text/date/context 与 sessionId，避免跨会话回放。 */
    public String requestHash(String conversationId, String text, String date, String contextJson) {
        String normalized = (text == null ? "" : text.trim().replaceAll("\\s+", " "))
                + "|" + (date == null ? "" : date)
                + "|" + (contextJson == null ? "" : contextJson)
                + "|" + (conversationId == null ? "" : conversationId);
        return ownerHash(normalized);
    }

    /** 本次运行实际用到的数据源（ES / RDB），回答页与运行记录页都用它自证。 */
    private List<String> dataSources(AiAgentRun run) {
        java.util.LinkedHashSet<String> sources = new java.util.LinkedHashSet<>();
        JsonNode answer = read(run.getAnswerJson());
        if (answer != null && answer.path("tools").isArray()) {
            answer.path("tools").forEach(n -> {
                String source = n.path("dataSource").asText("");
                if (!source.isBlank()) {
                    sources.add(source);
                }
            });
        }
        JsonNode trace = read(run.getToolTraceJson());
        if (trace != null && trace.isArray()) {
            trace.forEach(n -> {
                String source = n.path("dataSource").asText("");
                if (!source.isBlank()) {
                    sources.add(source);
                }
            });
        }
        return new ArrayList<>(sources);
    }

    private List<String> tools(AiAgentRun run) {
        List<String> tools = new ArrayList<>();
        JsonNode trace = read(run.getToolTraceJson());
        if (trace != null && trace.isArray()) {
            trace.forEach(n -> tools.add(n.path("name").asText("")));
        }
        return tools;
    }

    private AiConversationModels.ChatMessage message(AiConversationMessage m) {
        return new AiConversationModels.ChatMessage(m.getId(), m.getRole(), m.getRequestId(),
                read(m.getContentJson()), m.getCreatedAt());
    }

    private String title(String question) {
        String t = StringUtils.hasText(question) ? question.trim() : "新会话";
        return t.length() > MAX_TITLE ? t.substring(0, MAX_TITLE) : t;
    }

    private String clip(String text, int max) {
        return text.length() > max ? text.substring(0, max) : text;
    }

    private String clipNullable(String text, int max) {
        if (!StringUtils.hasText(text)) {
            return null;
        }
        return text.length() > max ? text.substring(0, max) : text;
    }

    /** 运行记录聚合：按 owner+时间范围在数据库过滤，不先截 1000 条再算窗口。 */
    @Transactional(readOnly = true)
    public AiConversationModels.RunStats stats(String owner, int days) {
        int range = Math.min(Math.max(days, 1), 30);
        Instant from = Instant.now().minus(range, ChronoUnit.DAYS);
        List<AiAgentRun> window = runRepository
                .findByOwnerHashAndStartedAtAfterOrderByStartedAtDescIdDesc(owner, from);
        long succeeded = window.stream().filter(r -> "SUCCEEDED".equals(r.getState())).count();
        long failed = window.stream().filter(r -> "FAILED".equals(r.getState())).count();
        long cancelled = window.stream().filter(r -> "CANCELLED".equals(r.getState())).count();
        long fallback = window.stream().filter(r -> "SUCCEEDED".equals(r.getState())
                && "rule".equalsIgnoreCase(r.getProvider())).count();
        List<Long> elapsed = window.stream()
                .filter(r -> "SUCCEEDED".equals(r.getState()))
                .filter(r -> r.getElapsedMs() != null)
                .map(AiAgentRun::getElapsedMs).sorted().toList();
        double avg = elapsed.isEmpty() ? 0 : elapsed.stream().mapToLong(Long::longValue).average().orElse(0);
        long p95 = elapsed.isEmpty() ? 0 : elapsed.get(Math.min(elapsed.size() - 1,
                (int) Math.ceil(elapsed.size() * 0.95) - 1));
        int in = window.stream().filter(r -> r.getInputTokens() != null)
                .mapToInt(AiAgentRun::getInputTokens).sum();
        int out = window.stream().filter(r -> r.getOutputTokens() != null)
                .mapToInt(AiAgentRun::getOutputTokens).sum();
        int missing = (int) window.stream().filter(r -> r.getInputTokens() == null).count();
        return new AiConversationModels.RunStats(window.size(), succeeded, fallback, failed, cancelled,
                Math.round(avg * 10) / 10d, p95, in, out, missing);
    }

    @Transactional(readOnly = true)
    public List<AiAgentRun> recentRuns(String owner, int size) {
        return runRepository.findByOwnerHashOrderByStartedAtDescIdDesc(owner,
                PageRequest.of(0, Math.min(Math.max(size, 1), 50))).getContent();
    }

    @Transactional(readOnly = true)
    public AiConversationModels.PageView<AiConversationModels.RunSummary> runs(String owner, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), 50);
        Page<AiAgentRun> rows = runRepository.findByOwnerHashOrderByStartedAtDescIdDesc(owner,
                PageRequest.of(Math.max(page, 0), safeSize));
        // items 是真实该页，total 来自 count，不再用 items.size 冒充总数。
        return new AiConversationModels.PageView<>(rows.map(this::summary).getContent(),
                Math.max(page, 0), safeSize, rows.getTotalElements());
    }

    public Map<String, Object> answerPayload(Object answer, String provider, String fallbackReason) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("answer", answer);
        map.put("provider", provider);
        map.put("fallbackReason", fallbackReason);
        return map;
    }
}
