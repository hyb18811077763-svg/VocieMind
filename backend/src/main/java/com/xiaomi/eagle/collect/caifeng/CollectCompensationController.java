package com.xiaomi.eagle.collect.caifeng;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.security.AdminGuard;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 失败任务人工补偿入口。
 *
 * <p>查询对所有人开放（后台列表要用），提交必须过管理员闸门；后端独立校验，
 * 不依赖前端隐藏按钮。
 */
@Tag(name = "05-采集任务", description = "失败任务查询与人工补偿")
@RestController
@RequestMapping("/api/collect/compensations")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.collect.v3", name = "enabled", havingValue = "true")
public class CollectCompensationController {

    private final CollectCompensationService compensationService;
    private final AdminGuard adminGuard;

    @Operation(summary = "待补偿任务列表")
    @GetMapping
    public ApiResponse<List<CollectBatchDtos.CompensationView>> pending(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "50") int size) {
        return ApiResponse.ok(compensationService.pending(status, size));
    }

    @Operation(summary = "提交人工补偿（版本必须匹配，否则 409）")
    @PostMapping("/{taskId}")
    public ApiResponse<CollectBatchDtos.CompensateResponse> compensate(
            @PathVariable Long taskId,
            @RequestBody CollectBatchDtos.CompensateRequest request,
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        adminGuard.require(token, operator, "人工补偿任务");
        return ApiResponse.ok(compensationService.compensate(taskId,
                request == null ? null : request.expectedExecutionVersion(),
                request == null ? null : request.reason(), operator));
    }
}
