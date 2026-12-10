package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.service.BusinessReadinessService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 存活与业务就绪探针。
 *
 * <p>{@code /api/health} 只证明进程活着；{@code /api/readiness} 才代表数据可用于首页与问答。
 * 两者都返回 200，由字段区分，避免探针/前端把「未就绪」误判为「服务挂了」。
 */
@Tag(name = "01-系统健康与业务就绪")
@RestController
@RequiredArgsConstructor
public class ReadinessController {

    private final BusinessReadinessService readiness;

    @Operation(summary = "存活探针")
    @GetMapping("/api/health")
    public Map<String, Object> health() {
        return Map.of("status", "UP", "service", "voicemind-monolith");
    }

    @Operation(summary = "业务就绪探针：区分存活与数据可用")
    @GetMapping("/api/readiness")
    public Map<String, Object> readiness() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("alive", true);
        body.put("ready", readiness.isReady());
        body.put("state", readiness.getState().name());
        body.put("reason", readiness.getReason() == null ? "" : readiness.getReason());
        body.put("demoMode", readiness.isDemoMode());
        body.put("empty", readiness.isEmpty());
        body.put("datasetVersion", readiness.getDatasetVersion());
        body.put("commentCount", readiness.getCommentCount());
        body.put("updatedAt", readiness.getUpdatedAt() == null ? null : readiness.getUpdatedAt().toString());
        return body;
    }
}
