package com.xiaomi.eagle.report;

import com.xiaomi.eagle.ai.v2.harness.OnDemandReportPort;
import com.xiaomi.eagle.contract.api.ReportContractDtos;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 单体模式下的本地按需报告保存适配（微服务拆分后 voicemind-ai 使用远程 HTTP 适配）。
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "eagle.report", name = "mode", havingValue = "local", matchIfMissing = true)
public class LocalOnDemandReportPort implements OnDemandReportPort {

    private final ReportOnDemandService service;

    @Override
    public ReportContractDtos.OnDemandReportResponse save(ReportContractDtos.OnDemandReportRequest request) {
        return service.save(request);
    }

    @Override
    public Optional<ReportContractDtos.OnDemandReportResponse> findByIdempotencyKey(String idempotencyKey) {
        return service.findByIdempotencyKey(idempotencyKey);
    }
}
