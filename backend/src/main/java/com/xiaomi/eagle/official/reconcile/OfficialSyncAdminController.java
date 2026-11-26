package com.xiaomi.eagle.official.reconcile;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.official.projection.OfficialProjectionProperties;
import com.xiaomi.eagle.security.AdminGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 官方数据同步的管理端接口（{@code X-Admin-Token} + {@code X-Operator} 留痕）。
 *
 * <p>与 open-api（{@code /api/open/v1/nlp}）刻意分开：那是对上游的写入口，
 * 这里是运维面——查状态、看异常、点补偿。两者鉴权模型完全不同，混在一起迟早错配。
 *
 * <p>读接口也要令牌：同步异常会暴露"哪些客户数据没进搜索"，属于运营敏感信息。
 */
@Slf4j
@RestController
@RequestMapping("/api/admin/official/sync")
public class OfficialSyncAdminController {

    private final AdminGuard guard;
    private final OfficialSyncAdminService service;
    private final OfficialProjectionProperties properties;

    public OfficialSyncAdminController(AdminGuard guard, OfficialSyncAdminService service,
                                       OfficialProjectionProperties properties) {
        this.guard = guard;
        this.service = service;
        this.properties = properties;
    }

    @GetMapping("/status")
    public ApiResponse<OfficialSyncAdminService.StatusView> status(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator,
            @RequestParam(value = "datasetKey", required = false) String datasetKey,
            @RequestParam(value = "limit", required = false, defaultValue = "20") int limit) {
        guard.require(token, operator, "查看官方同步状态");
        return ApiResponse.ok(service.status(datasetKey, Math.max(1, Math.min(limit, 200))));
    }

    @GetMapping("/anomalies")
    public ApiResponse<List<OfficialReconcileAuditStore.Entry>> anomalies(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator,
            @RequestParam(value = "datasetKey", required = false) String datasetKey,
            @RequestParam(value = "limit", required = false, defaultValue = "50") int limit) {
        guard.require(token, operator, "查看官方同步异常");
        return ApiResponse.ok(service.anomalies(datasetKey, Math.max(1, Math.min(limit, 500))));
    }

    /** 人工补偿：只重登最新版本任务，不直接写 ES。 */
    @PostMapping("/compensate")
    public ApiResponse<OfficialSyncAdminService.CompensationView> compensate(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator,
            @RequestBody(required = false) CompensateRequest body) {
        if (body == null || body.officialKey() == null || body.officialKey().isBlank()) {
            throw new com.xiaomi.eagle.common.BusinessException(400, "officialKey 不能为空");
        }
        // 补偿会改状态：操作者与原因必须有据可查，否则审计等于没写
        if (body.reason() == null || body.reason().isBlank()) {
            throw new com.xiaomi.eagle.common.BusinessException(400, "补偿原因 reason 必填");
        }
        String who = guard.require(token, operator, "人工补偿官方同步");
        return ApiResponse.ok(service.compensate(body.officialKey().trim(), body.reason().trim(), who));
    }

    @PostMapping("/reconcile")
    public ApiResponse<OfficialSyncAdminService.ReconcileView> reconcile(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator,
            @RequestBody(required = false) ReconcileRequest body) {
        String who = guard.require(token, operator, "手动触发官方对账");
        return ApiResponse.ok(service.runReconcile(body == null ? null : body.datasetKey(), who));
    }

    /** 配置视图：让运维确认"当前到底写在哪个索引、开关是否打开"。 */
    @GetMapping("/config")
    public ApiResponse<Map<String, Object>> config(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        guard.require(token, operator, "查看官方投影配置");
        Map<String, Object> view = new java.util.LinkedHashMap<>();
        view.put("indexPrefix", properties.effectiveIndexPrefix());
        view.put("readAlias", properties.effectiveReadAlias());
        view.put("sandbox", properties.isSandbox());
        view.put("topic", properties.getTopic());
        view.put("consumerGroup", properties.getConsumerGroup());
        view.put("consumersEnabled", properties.isConsumersEnabled());
        view.put("batchSize", properties.getProjectionBatchSize());
        view.put("maxAttempts", properties.getMaxAttempts());
        view.put("leaseSeconds", properties.getLeaseSeconds());
        view.put("reconcileAutoCompensate", properties.isReconcileAutoCompensate());
        return ApiResponse.ok(view);
    }

    public record CompensateRequest(String officialKey, String reason) {
    }

    public record ReconcileRequest(String datasetKey) {
    }
}
