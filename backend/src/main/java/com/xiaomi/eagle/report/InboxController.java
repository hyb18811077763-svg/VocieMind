package com.xiaomi.eagle.report;

import com.xiaomi.eagle.common.ApiResponse;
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

@Tag(name = "13-站内信通知中心", description = "报告发布站内信查询与已读状态管理")
@RestController
@RequestMapping("/api/notifications/inbox")
@RequiredArgsConstructor
public class InboxController {

    private final ReportInboxService inboxService;
    private final ReportAccessGuard accessGuard;

    @Operation(summary = "当前用户站内信列表")
    @GetMapping
    public ApiResponse<List<ReportContractDtos.InboxMessageView>> list(
            @RequestHeader HttpHeaders headers,
            @RequestParam(defaultValue = "20") int limit) {
        ReportAccessGuard.Caller caller = accessGuard.requireRead(headers, "查看站内信");
        return ApiResponse.ok(inboxService.listForUser(caller.name(), limit));
    }

    @Operation(summary = "未读站内信数量")
    @GetMapping("/unread-count")
    public ApiResponse<Map<String, Object>> unreadCount(@RequestHeader HttpHeaders headers) {
        ReportAccessGuard.Caller caller = accessGuard.requireRead(headers, "查看未读站内信数");
        return ApiResponse.ok(Map.of("unreadCount", inboxService.unreadCount(caller.name())));
    }

    @Operation(summary = "标记单条站内信已读")
    @PostMapping("/{id}/read")
    public ApiResponse<Map<String, Object>> markRead(
            @PathVariable Long id,
            @RequestHeader HttpHeaders headers) {
        ReportAccessGuard.Caller caller = accessGuard.requireRead(headers, "标记站内信已读");
        return ApiResponse.ok(Map.of("updated", inboxService.markRead(caller.name(), id)));
    }

    @Operation(summary = "全部标记已读")
    @PostMapping("/read-all")
    public ApiResponse<Map<String, Object>> markAllRead(@RequestHeader HttpHeaders headers) {
        ReportAccessGuard.Caller caller = accessGuard.requireRead(headers, "全部标记站内信已读");
        return ApiResponse.ok(Map.of("updated", inboxService.markAllRead(caller.name())));
    }
}
