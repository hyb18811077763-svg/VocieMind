package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.service.WarningTrialService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 预警试算与命中证据。
 *
 * <p>试算接口刻意不写任何记录：页面上按一百次试算也不该多出一条预警。
 * 因此这里只暴露两个只读动作，正式扫描仍然走 {@code /api/alerts/scan}。
 */
@Tag(name = "10-预警试算", description = "规则试算（只读）与预警命中证据")
@RestController
@RequestMapping("/api/warnings")
@RequiredArgsConstructor
public class WarningTrialController {

    private final WarningTrialService trialService;

    @Operation(summary = "规则试算：样本量、指标值、命中原因（无写入副作用）")
    @PostMapping("/trial")
    public ApiResponse<Map<String, Object>> trial(@RequestBody WarningTrialService.TrialRequest request) {
        return ApiResponse.ok(trialService.trial(request));
    }

    @Operation(summary = "预警命中证据：触发指标、阈值与评论")
    @GetMapping("/alerts/{id}/evidence")
    public ApiResponse<Map<String, Object>> evidence(@PathVariable Long id) {
        return ApiResponse.ok(trialService.evidence(id));
    }
}
