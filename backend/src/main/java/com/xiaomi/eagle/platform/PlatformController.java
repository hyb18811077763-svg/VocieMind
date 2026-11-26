package com.xiaomi.eagle.platform;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.platform.ai.AnalyzeRequest;
import com.xiaomi.eagle.platform.ai.AnalyzeResponse;
import com.xiaomi.eagle.platform.ai.PlatformAiFacade;
import com.xiaomi.eagle.platform.cleaned.CleanedDataPort;
import com.xiaomi.eagle.platform.cleaned.CleanedDbStatus;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 平台最小接入入口。不改现有看板 / AI 路径，只新增探测与预留合同。
 */
@Tag(name = "08-平台接入", description = "清洗库探测与 JVM 内 AI 分析端口")
@RestController
@RequestMapping("/api/platform")
@RequiredArgsConstructor
public class PlatformController {

    private final CleanedDataPort cleanedDataPort;
    private final PlatformAiFacade platformAiFacade;
    private final PlatformProperties platformProperties;

    @Operation(summary = "平台状态：清洗库连通性 + 当前 AI 端口")
    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("cleanedDb", cleanedDataPort.status());
        // 看板统计当前读哪套库：h2（默认演示库）/ mysql（只读清洗库）
        data.put("statsSource", platformProperties.getCleanedDb().getStatsSource());
        data.put("ai", platformAiFacade.status());
        return ApiResponse.ok(data);
    }

    @Operation(summary = "清洗库只读摘要（正式契约表数量，不切换 MVP 主库）")
    @GetMapping("/cleaned/summary")
    public ApiResponse<CleanedDbStatus> cleanedSummary() {
        return ApiResponse.ok(cleanedDataPort.status());
    }

    @Operation(summary = "AI 分析端口：JVM 内 AgentScope，未配模型时走规则兜底")
    @PostMapping("/ai/analyze")
    public ApiResponse<AnalyzeResponse> analyze(@RequestBody(required = false) AnalyzeRequest request) {
        return ApiResponse.ok(platformAiFacade.analyze(request == null ? new AnalyzeRequest() : request));
    }
}
