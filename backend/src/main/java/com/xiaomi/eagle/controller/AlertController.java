package com.xiaomi.eagle.controller;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.common.PageResult;
import com.xiaomi.eagle.dto.ViewModels;
import com.xiaomi.eagle.service.AlertService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/** 预警闭环 —— 指定日期扫描、预警记录与处理。 */
@Tag(name = "06-预警闭环", description = "差评率预警、记录查询与处理")
@RestController
@RequestMapping("/api/alerts")
@RequiredArgsConstructor
public class AlertController {

    private final AlertService alertService;

    @Operation(summary = "预警记录列表")
    @GetMapping("/records")
    public ApiResponse<PageResult<ViewModels.AlertRecordView>> records(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(alertService.records(status, page, size));
    }

    @Operation(summary = "待处理数量")
    @GetMapping("/pending-count")
    public ApiResponse<Long> pendingCount() {
        return ApiResponse.ok(alertService.pendingCount());
    }

    public record ScanRequest(LocalDate scanDate) {
    }

    @Operation(summary = "按指定完整日扫描规则；无请求体则使用 defaultScanDate")
    @PostMapping("/scan")
    public ApiResponse<ViewModels.ScanResult> scan(@RequestBody(required = false) ScanRequest body) {
        return ApiResponse.ok(alertService.scan(body == null ? null : body.scanDate()));
    }

    @Operation(summary = "处理预警（必须传 expectedVersion）")
    @PostMapping("/records/{id}/handle")
    public ApiResponse<ViewModels.AlertRecordView> handle(
            @PathVariable Long id,
            @RequestParam(required = false, defaultValue = "ACK") String status,
            @RequestParam(required = false) String user,
            @RequestParam(required = false) String note,
            @RequestParam Long expectedVersion,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        // 工单留痕：处置人 + 处置内容 + 时间缺一不可，匿名处置事后无法追溯
        String who = user != null && !user.isBlank() ? user.trim()
                : (operator == null || operator.isBlank() ? null
                : java.net.URLDecoder.decode(operator.trim(), java.nio.charset.StandardCharsets.UTF_8));
        if (who == null) {
            throw new com.xiaomi.eagle.common.BusinessException("处置预警必须填写处置人（user 或 X-Operator）");
        }
        return ApiResponse.ok(alertService.handle(id, status, who, note, expectedVersion));
    }
}
