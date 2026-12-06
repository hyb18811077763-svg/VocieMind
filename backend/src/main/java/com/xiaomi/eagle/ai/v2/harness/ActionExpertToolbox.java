package com.xiaomi.eagle.ai.v2.harness;

import com.xiaomi.eagle.contract.api.ReportContractDtos;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ActionAgent（任务执行专家）专用工具集：所有写操作强制经过 G3 写授权校验与幂等键保护。
 */
public class ActionExpertToolbox {

    private final G3ToolSecurityMiddleware g3;
    private final OnDemandReportPort reportPort;

    public ActionExpertToolbox(G3ToolSecurityMiddleware g3, OnDemandReportPort reportPort) {
        this.g3 = g3;
        this.reportPort = reportPort;
    }

    @Tool(name = "save_on_demand_report", description = "保存已验收的按需日报/专项报告至 ReportService")
    public String saveOnDemandReport(
            @ToolParam(name = "idempotencyKey", required = true, description = "幂等键") String idempotencyKey,
            @ToolParam(name = "headline", required = true, description = "报告标题") String headline) {
        Map<String, Object> args = Map.of("idempotencyKey", idempotencyKey == null ? "" : idempotencyKey);
        return g3.invoke(ExpertRole.ACTION_AGENT, "save_on_demand_report", "report:write", args, () -> {
            if (reportPort == null) {
                return Map.of("error", "REPORT_PORT_UNAVAILABLE", "message", "报告保存服务未装配");
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("readyForSave", true);
            out.put("idempotencyKey", idempotencyKey);
            out.put("headline", headline);
            return out;
        });
    }

    public ReportContractDtos.OnDemandReportResponse executeSave(ReportContractDtos.OnDemandReportRequest request) {
        if (!g3.routePlan().allowsExpert(ExpertRole.ACTION_AGENT) || !g3.routePlan().writeAuthorized()) {
            throw new IllegalStateException("ActionAgent 写操作未获 G2/G3 授权");
        }
        return reportPort.save(request);
    }
}
