package com.xiaomi.eagle.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.xiaomi.eagle.ai.AiDemoModels;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatGateway;
import com.xiaomi.eagle.ai.AiDemoService;
import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import com.xiaomi.eagle.ai.conversation.AiActiveRunRegistry;
import com.xiaomi.eagle.ai.conversation.AiConversationModels;
import com.xiaomi.eagle.ai.conversation.AiConversationService;
import com.xiaomi.eagle.ai.conversation.AiRunCoordinator;
import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.config.AiVisitorFilter;
import com.xiaomi.eagle.entity.AiAgentRun;
import com.xiaomi.eagle.entity.AiConversation;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.regex.Pattern;

/**
 * 服务端会话与 SSE 过程流。
 *
 * <p>一个请求只创建一个 {@link AiRunContext}：它同时持有预算、事件序号、工具轨迹与取消回调。
 * 进度事件由工具桥直接推进来（started → tool_started → tool_finished → completed），
 * controller 不再自己维护第二套序号。
 *
 * <p>终态写库先于 completed 事件：断线时前端查运行接口能看到已提交结果；
 * 若取消先提交，成功事务拿不到行，不会再发 completed，也不会写成功消息。
 */
@Slf4j
@Tag(name = "07-AI 会话", description = "服务端多轮会话、可取消的工具过程 SSE 与运行记录")
@RestController
@RequestMapping("/api/ai/sessions")
public class AiConversationController {

    private static final Pattern REQUEST_ID = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");

    private final AiConversationService conversationService;
    private final AiActiveRunRegistry registry;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    private final com.xiaomi.eagle.ai.v2.AiRequestService aiRequestService;
    private final com.xiaomi.eagle.ai.v2.spring.AiRequestSseSupport sseSupport;

    public AiConversationController(AiConversationService conversationService, AiActiveRunRegistry registry,
                                    com.fasterxml.jackson.databind.ObjectMapper objectMapper,
                                    com.xiaomi.eagle.ai.v2.AiRequestService aiRequestService,
                                    com.xiaomi.eagle.ai.v2.spring.AiRequestSseSupport sseSupport) {
        this.conversationService = conversationService;
        this.registry = registry;
        this.objectMapper = objectMapper;
        this.aiRequestService = aiRequestService;
        this.sseSupport = sseSupport;
    }

    public record CreateSession(String firstQuestion, java.time.LocalDate businessDate, JsonNode context) {
    }

    @Operation(summary = "新建会话")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<AiConversationModels.SessionView> create(@RequestBody(required = false) CreateSession body,
                                                                HttpServletRequest request) {
        String owner = owner(request);
        return ApiResponse.ok(conversationService.create(owner,
                body == null ? null : body.businessDate(),
                body == null ? null : body.context(),
                body == null ? null : body.firstQuestion()));
    }

    @Operation(summary = "会话列表（按归属过滤）")
    @GetMapping
    public ApiResponse<AiConversationModels.PageView<AiConversationModels.SessionView>> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            HttpServletRequest request) {
        return ApiResponse.ok(conversationService.list(owner(request), page, size));
    }

    @Operation(summary = "会话详情（最近 50 条消息）")
    @GetMapping("/{id}")
    public ApiResponse<AiConversationModels.SessionDetail> detail(@PathVariable String id,
                                                                  HttpServletRequest request) {
        return ApiResponse.ok(conversationService.detail(owner(request), id));
    }

    @Operation(summary = "更早消息（before 游标）")
    @GetMapping("/{id}/messages")
    public ApiResponse<java.util.List<AiConversationModels.ChatMessage>> messages(
            @PathVariable String id,
            @RequestParam(required = false) String before,
            @RequestParam(defaultValue = "50") int size,
            HttpServletRequest request) {
        return ApiResponse.ok(conversationService.messages(owner(request), id, before, size));
    }

    @Operation(summary = "删除会话（软删除，活动运行先取消）")
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String id, HttpServletRequest request) {
        String owner = owner(request);
        // 先取消活动模型/工具，再落软删除；否则后台结果可能在删除后继续写成功消息。
        registry.cancelSession(owner, id, "SESSION_DELETED");
        conversationService.delete(owner, id);
    }

    @Operation(summary = "查询单次运行终态（断线恢复用）")
    @GetMapping("/{id}/runs/{requestId}")
    public ApiResponse<AiConversationModels.RunDetail> run(@PathVariable String id,
                                                           @PathVariable String requestId,
                                                           HttpServletRequest request) {
        String owner = owner(request);
        conversationService.requireReadable(owner, id);
        AiAgentRun run = conversationService.findRun(owner, id, requestId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "运行不存在"));
        return ApiResponse.ok(conversationService.detail(run));
    }

    @Operation(summary = "取消一次运行（幂等）")
    @PostMapping("/{id}/runs/{requestId}/cancel")
    public ApiResponse<AiConversationModels.RunSummary> cancel(@PathVariable String id,
                                                               @PathVariable String requestId,
                                                               HttpServletRequest request) {
        String owner = owner(request);
        conversationService.requireReadable(owner, id);
        AiAgentRun run = conversationService.findRun(owner, id, requestId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "运行不存在"));
        if (!"RUNNING".equals(run.getState())) {
            // 幂等：已终态直接返回现状，不覆盖成功结果。
            return ApiResponse.ok(conversationService.summary(run));
        }
        // 先拿快照再取消：取消后模型/工具计数仍要如实落库（已发生的调用不能抹成 0）。
        AiRunContext ctx = registry.get(owner, requestId);
        Map<String, Object> extra = cancelExtra(ctx, "USER_CANCELLED");
        registry.cancel(owner, requestId, "USER_CANCELLED");
        if (ctx != null) {
            ctx.emitTerminal("cancelled", Map.of("code", "CANCELLED", "message", "已停止生成"));
        }
        conversationService.finishRun(owner, requestId, "CANCELLED", null, extra, "用户取消");
        AiAgentRun latest = conversationService.findRun(owner, requestId).orElse(run);
        return ApiResponse.ok(conversationService.summary(latest));
    }

    @Operation(summary = "发消息并流式返回工具过程（SSE，兼容入口）")
    @PostMapping(value = "/{id}/messages/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable String id,
                             @RequestBody AiConversationModels.SendMessage body,
                             HttpServletRequest request) {
        String owner = owner(request);
        conversationService.require(owner, id);
        if (body == null || body.requestId() == null || body.requestId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "requestId 不能为空");
        }
        String requestId = body.requestId().trim();
        if (!REQUEST_ID.matcher(requestId).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "requestId 必须为 8~64 位字母数字或 -_");
        }
        String text = body.text() == null ? "" : body.text().trim();
        if (text.isEmpty() || text.length() > 2000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "text 长度必须为 1~2000");
        }
        // 旧入口只保留 SSE 形态：执行、持久化、取消全部转调 V2 执行器，避免维护两套内核。
        com.xiaomi.eagle.ai.v2.AiV2Models.SubmitCommand command =
                new com.xiaomi.eagle.ai.v2.AiV2Models.SubmitCommand(id, requestId, text, "zh-CN",
                        body.date(), null, null,
                        body.context() == null ? "" : body.context().toString(), null, null);
        com.xiaomi.eagle.ai.v2.AiV2Models.Submission submission = aiRequestService.submit(owner, command);
        return sseSupport.open(aiRequestService.view(submission.record()), 0L);
    }


    /**
     * 供应商没回 usage 时写 null（未知），不写 0：0 会被读成「没消耗 token」。
     */
    private Integer tokensOrNull(AiRunContext.Snapshot snapshot, int value) {
        return snapshot.usageMissing() > 0 && value == 0 ? null : value;
    }

    /** 取消终态的落库字段：保留已发生的模型/工具次数与 token，不伪造 0。 */
    private Map<String, Object> cancelExtra(AiRunContext ctx, String code) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("errorCode", code);
        if (ctx != null) {
            AiRunContext.Snapshot snapshot = ctx.snapshot();
            extra.put("provider", snapshot.modelCalls() > 0 ? "agentscope" : "rule");
            extra.put("modelCalls", snapshot.modelCalls());
            extra.put("toolCalls", snapshot.toolCalls());
            extra.put("toolTrace", snapshot.toolTrace());
            extra.put("inputTokens", tokensOrNull(snapshot, snapshot.inputTokens()));
            extra.put("outputTokens", tokensOrNull(snapshot, snapshot.outputTokens()));
            extra.put("elapsedMs", snapshot.elapsedMs());
        }
        return extra;
    }


    private AiDemoModels.AskContext toContext(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            return objectMapper.treeToValue(node, AiDemoModels.AskContext.class);
        } catch (Exception e) {
            return null;
        }
    }

    private String owner(HttpServletRequest request) {
        Object owner = request.getAttribute(AiVisitorFilter.ATTR);
        if (owner == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "缺少访问者标识");
        }
        return String.valueOf(owner);
    }
}
