package com.xiaomi.eagle.ai.v2.harness;

import com.xiaomi.eagle.contract.api.ReportContractDtos;

import java.util.Optional;

/**
 * ActionAgent 保存按需日报/专项报告的端口（单体内直连服务，拆分后为 HTTP/Feign 远程适配）。
 */
public interface OnDemandReportPort {

    ReportContractDtos.OnDemandReportResponse save(ReportContractDtos.OnDemandReportRequest request);

    default Optional<ReportContractDtos.OnDemandReportResponse> findByIdempotencyKey(String idempotencyKey) {
        return Optional.empty();
    }
}
