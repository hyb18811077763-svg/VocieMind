package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.ai.AiProperties;
import com.xiaomi.eagle.ai.conversation.AiConversationModels;
import com.xiaomi.eagle.ai.conversation.AiConversationService;
import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.config.AiVisitorFilter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * 运行记录只读接口：默认关闭（404），开启后也只能看自己的记录。
 * 没有 cookie 的同步请求不会进入个人统计，避免用 null owner 查全量。
 */
@Tag(name = "07-AI 运行记录", description = "调用记录与聚合指标（演示开关控制）")
@RestController
@RequestMapping("/api/ai/runs")
@RequiredArgsConstructor
public class AiRunController {

    private final AiProperties properties;
    private final AiConversationService conversationService;

    @Operation(summary = "我的运行记录")
    @GetMapping
    public ApiResponse<Map<String, Object>> list(@RequestParam(defaultValue = "0") int page,
                                                 @RequestParam(defaultValue = "20") int size,
                                                 HttpServletRequest request) {
        requireEnabled();
        String owner = owner(request);
        // items 是该页真实记录，total 来自数据库 count，不再是 items.size()。
        AiConversationModels.PageView<AiConversationModels.RunSummary> view =
                conversationService.runs(owner, page, size);
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("items", view.items());
        data.put("page", view.page());
        data.put("size", view.size());
        data.put("total", view.total());
        return ApiResponse.ok(data);
    }

    @Operation(summary = "聚合指标：成功率、兜底率、P95、token")
    @GetMapping("/stats")
    public ApiResponse<AiConversationModels.RunStats> stats(
            @RequestParam(defaultValue = "7") int days, HttpServletRequest request) {
        requireEnabled();
        return ApiResponse.ok(conversationService.stats(owner(request), days));
    }

    private void requireEnabled() {
        if (!properties.isDemoMonitorEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "运行记录未开启");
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
