package com.xiaomi.eagle.ai.v2.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.xiaomi.eagle.ai.conversation.AiConversationService;
import com.xiaomi.eagle.ai.v2.AiRequestService;
import com.xiaomi.eagle.ai.v2.AiV2Models;
import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.config.AiVisitorFilter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 问答 V2 协议入口：POST 只收单，GET 只订阅，cancel 只改状态。
 *
 * <p>三个端点职责严格分离：
 * <ul>
 *   <li>{@code POST /api/ai/requests} 建请求记录后立刻返回 requestId（202），不等模型；</li>
 *   <li>{@code GET /api/ai/requests/{id}/events} 只读事件日志，断线重连不影响执行；</li>
 *   <li>{@code POST /api/ai/requests/{id}/cancel} 显式取消，幂等。</li>
 * </ul>
 */
@Tag(name = "08-AI 问答 V2", description = "运行协议：收单 / 订阅 / 状态 / 取消")
@RestController
@RequestMapping("/api/ai/requests")
public class AiRequestController {

    private final AiRequestService service;
    private final AiRequestSseSupport sseSupport;
    private final AiConversationService conversations;

    /**
     * 是否信任入口注入的身份头（X-Authenticated-User / X-User）。
     * 默认 false：访客模式只认 Cookie 归属，避免任意客户端自称已认证用户。
     * 生产由可信网关注入身份时显式开启，并确保网关剥离浏览器同名头。
     */
    @Value("${eagle.ai.trust-identity-headers:false}")
    private boolean trustIdentityHeaders;

    @Autowired
    public AiRequestController(AiRequestService service,
                               AiRequestSseSupport sseSupport,
                               AiConversationService conversations) {
        this.service = service;
        this.sseSupport = sseSupport;
        this.conversations = conversations;
    }

    /**
     * 提交体。{@code date} 是旧字段（单日，兼容历史调用方）；{@code from/to} 是结构化日期段（含首尾自然日），
     * 由前端筛选栏直接给。两者都在时以 from/to 为页面锁定范围，问句里的明确日期优先并在冲突时要求确认。
     */
    public record AskRequest(String sessionId, String requestId, String question, String locale,
                             LocalDate date, String sku, String datasetKey, JsonNode context,
                             String draftId, Long draftVersion,
                             LocalDate from, LocalDate to, java.util.List<String> platforms) {
    }

    public record CancelRequest(String reason) {
    }

    @Operation(summary = "提交问题（立即返回 requestId，后台执行）")
    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ApiResponse<Map<String, Object>> submit(@RequestBody(required = false) AskRequest body,
                                                   HttpServletRequest request) {
        String owner = owner(request);
        if (body == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空");
        }
        // 会话必须已存在且属于当前访问者：消息仍写原会话表，不能凭空造一个孤儿会话。
        conversations.requireReadable(owner, body.sessionId());
        String callerUser = null;
        if (trustIdentityHeaders) {
            callerUser = request.getHeader("X-Authenticated-User");
            if (callerUser == null || callerUser.isBlank()) {
                callerUser = request.getHeader("X-User");
            }
        }
        AiV2Models.SubmitCommand command = new AiV2Models.SubmitCommand(body.sessionId(), body.requestId(),
                body.question(), body.locale(), body.date(), body.sku(), body.datasetKey(),
                body.context() == null ? "" : body.context().toString(), body.draftId(), body.draftVersion(),
                body.from(), body.to(), body.platforms(), callerUser);
        AiV2Models.Submission submission = service.submit(owner, command);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("requestId", submission.record().getRequestId());
        data.put("sessionId", submission.record().getSessionId());
        data.put("state", submission.record().getStatus());
        data.put("created", submission.created());
        data.put("locale", submission.record().getLocale());
        data.put("configVersion", submission.record().getSnapshotVersion());
        data.put("eventsUrl", "/api/ai/requests/" + submission.record().getRequestId() + "/events");
        data.put("statusUrl", "/api/ai/requests/" + submission.record().getRequestId());
        return ApiResponse.ok(data);
    }

    @Operation(summary = "查询持久状态与消息（断线恢复用）")
    @GetMapping("/{requestId}")
    public ApiResponse<AiV2Models.RequestView> status(@PathVariable String requestId,
                                                      HttpServletRequest request) {
        return ApiResponse.ok(service.status(owner(request), requestId));
    }

    @Operation(summary = "订阅事件流（SSE，只读；支持 after/Last-Event-ID 续传）")
    @GetMapping(value = "/{requestId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String requestId,
                             @RequestParam(name = "after", defaultValue = "0") long after,
                             @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId,
                             HttpServletRequest request) {
        String owner = owner(request);
        // ⑥ 对外请求号用于归属校验，内部主键用于读取同一条 Redis 事件流。
        var record = service.require(owner, requestId);
        long cursor = Math.max(after, parseSeq(lastEventId));
        return sseSupport.open(record.getId(), service.view(record), cursor);
    }

    @Operation(summary = "显式取消（幂等）")
    @PostMapping("/{requestId}/cancel")
    public ApiResponse<AiV2Models.RequestView> cancel(@PathVariable String requestId,
                                                      @RequestBody(required = false) CancelRequest body,
                                                      HttpServletRequest request) {
        return ApiResponse.ok(service.cancel(owner(request), requestId, body == null ? null : body.reason()));
    }

    private long parseSeq(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return 0L;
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
