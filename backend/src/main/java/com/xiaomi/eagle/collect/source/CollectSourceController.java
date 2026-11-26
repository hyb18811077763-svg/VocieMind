package com.xiaomi.eagle.collect.source;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.security.AdminGuard;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 采集来源维护入口。
 *
 * <p>写操作沿用现有管理端口令闸门（{@code AdminGuard}）：来源决定「抓谁的地址」，
 * 不该由没有维护权限的调用方改。读接口同样要求口令——来源列表含内网地址，不适合公开。
 *
 * <p>试抓不建批次、不写 Hive、不发 NLP：它只是「按同一套下载与解析看一眼第一页」。
 */
@Tag(name = "05-采集任务", description = "采集来源维护与试抓（受控目标）")
@RestController
@RequestMapping("/api/collect/sources")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class CollectSourceController {

    private final CollectSourceService sourceService;
    private final CollectSourceResolver resolver;
    private final AdminGuard adminGuard;

    @Operation(summary = "采集来源列表（数据库来源 + 只读的配置来源）")
    @GetMapping
    public ApiResponse<List<CollectSourceDtos.SourceView>> list(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "查看采集来源");
        return ApiResponse.ok(sourceService.list());
    }

    @Operation(summary = "采集来源详情")
    @GetMapping("/{id}")
    public ApiResponse<CollectSourceDtos.SourceView> detail(
            @PathVariable Long id,
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "查看采集来源");
        return ApiResponse.ok(sourceService.get(id));
    }

    @Operation(summary = "新增采集来源")
    @PostMapping
    public ApiResponse<CollectSourceDtos.SourceView> create(
            @RequestBody CollectSourceDtos.SaveRequest request,
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "新增采集来源");
        return ApiResponse.ok(sourceService.save(null, request, operator));
    }

    @Operation(summary = "修改采集来源（来源标识不可改）")
    @PutMapping("/{id}")
    public ApiResponse<CollectSourceDtos.SourceView> update(
            @PathVariable Long id,
            @RequestBody CollectSourceDtos.SaveRequest request,
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "修改采集来源");
        return ApiResponse.ok(sourceService.save(id, request, operator));
    }

    @Operation(summary = "启用 / 停用采集来源")
    @PostMapping("/{id}/toggle")
    public ApiResponse<CollectSourceDtos.SourceView> toggle(
            @PathVariable Long id,
            @RequestParam(value = "enabled", required = false) Boolean enabled,
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "启停采集来源");
        return ApiResponse.ok(sourceService.toggle(id, enabled, operator));
    }

    @Operation(summary = "试抓一页（只读第一页，不建批次）")
    @PostMapping("/test")
    public ApiResponse<CollectSourceDtos.ProbeResult> test(
            @RequestBody CollectSourceDtos.ProbeRequest request,
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "试抓采集来源");
        return ApiResponse.ok(sourceService.probe(request));
    }

    /** 平台当前解析到哪个来源：手动采集和定时计划页用它显示「实际会抓哪里」。 */
    @Operation(summary = "平台解析出的采集来源")
    @GetMapping("/resolve")
    public ApiResponse<Map<String, Object>> resolve(
            @RequestParam("platform") String platform,
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "解析采集来源");
        CollectSourceResolver.ResolvedSource resolved = resolver.resolveForPlatform(platform);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("platform", platform);
        body.put("source", resolved == null ? null : resolved.code());
        body.put("sourceType", resolved == null ? null : resolved.type());
        body.put("configVersion", resolved == null ? null : resolved.version());
        body.put("builtin", resolved == null ? null : resolved.builtin());
        body.put("needsDate", resolved == null ? null : resolved.needsDate());
        body.put("issue", resolver.issueForPlatform(platform));
        return ApiResponse.ok(body);
    }
}
