package com.xiaomi.eagle.report;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.contract.api.ReportContractDtos;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/reports")
@RequiredArgsConstructor
public class ReportInternalController {

    private final ReportOnDemandService onDemandService;

    @Operation(summary = "内部接口：AI ActionAgent 按需保存正式日报/专项报告")
    @PostMapping("/on-demand")
    public ApiResponse<ReportContractDtos.OnDemandReportResponse> saveOnDemand(
            @RequestBody ReportContractDtos.OnDemandReportRequest request) {
        return ApiResponse.ok(onDemandService.save(request));
    }
}
