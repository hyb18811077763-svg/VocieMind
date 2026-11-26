package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.dto.MetricQuery;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.service.CommentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestHeader;

/** 口碑搜索 —— 关键词检索评论 + 同步算出 PSI 趋势 / 占比。 */
@Tag(name = "03-口碑搜索", description = "按机型 / 模块关键词检索相关评论与统计")
@RestController
@RequestMapping("/api/search")
@RequiredArgsConstructor
public class SearchController {

    private final CommentService commentService;
    private final com.xiaomi.eagle.service.CommentDeletionService deletionService;
    private final com.xiaomi.eagle.security.AdminGuard adminGuard;

    @Operation(summary = "关键词搜索评论")
    @GetMapping("/comments")
    public ApiResponse<ViewModels.SearchResult> search(
            @RequestParam(required = false) String keyword,
            @ModelAttribute MetricQuery query,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(commentService.search(keyword, query, page, size));
    }

    @Operation(summary = "删除评论（同事务写索引删除事件）")
    @DeleteMapping("/comments/{id}")
    public ApiResponse<java.util.Map<String, Object>> deleteComment(
            @PathVariable long id,
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        String who = adminGuard.require(token, operator, "删除评论");
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>(deletionService.deleteOne(id));
        out.put("operator", who);
        out.put("operatedAt", java.time.LocalDateTime.now().toString());
        return ApiResponse.ok(out);
    }
}
