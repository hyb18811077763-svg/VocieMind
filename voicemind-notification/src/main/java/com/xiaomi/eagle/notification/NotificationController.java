package com.xiaomi.eagle.notification;

import com.xiaomi.eagle.contract.api.ReportContractDtos;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@Tag(name = "13-独立站内信通知中心", description = "报告发布站内信查询、未读统计与已读状态管理")
@RestController
@RequestMapping("/api/notifications")
@RequiredArgsConstructor
public class NotificationController {

    private final NotificationInboxService inboxService;
    private final NotificationAccessGuard accessGuard;

    @Operation(summary = "站内信通知服务健康检查")
    @GetMapping("/health")
    public ApiResult<Map<String, Object>> health() {
        return ApiResult.ok(Map.of("service", "voicemind-notification", "status", "UP"));
    }

    @Operation(summary = "当前用户站内信列表")
    @GetMapping("/inbox")
    public ApiResult<List<ReportContractDtos.InboxMessageView>> list(
            @RequestHeader HttpHeaders headers,
            @RequestParam(defaultValue = "20") int limit) {
        String user = accessGuard.requireUser(headers, "查看站内信");
        return ApiResult.ok(inboxService.listForUser(user, limit));
    }

    @Operation(summary = "未读站内信数量")
    @GetMapping("/inbox/unread-count")
    public ApiResult<Map<String, Object>> unreadCount(@RequestHeader HttpHeaders headers) {
        String user = accessGuard.requireUser(headers, "查看未读站内信数");
        return ApiResult.ok(Map.of("unreadCount", inboxService.unreadCount(user)));
    }

    @Operation(summary = "标记单条站内信已读")
    @PostMapping("/inbox/{id}/read")
    public ApiResult<Map<String, Object>> markRead(
            @PathVariable Long id,
            @RequestHeader HttpHeaders headers) {
        String user = accessGuard.requireUser(headers, "标记站内信已读");
        return ApiResult.ok(Map.of("updated", inboxService.markRead(user, id)));
    }

    @Operation(summary = "全部标记已读")
    @PostMapping("/inbox/read-all")
    public ApiResult<Map<String, Object>> markAllRead(@RequestHeader HttpHeaders headers) {
        String user = accessGuard.requireUser(headers, "全部标记站内信已读");
        return ApiResult.ok(Map.of("updated", inboxService.markAllRead(user)));
    }
}
