package com.xiaomi.eagle.official.readiness;

import com.xiaomi.eagle.common.ApiResponse;
import com.xiaomi.eagle.security.AdminGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.LocalDate;
import org.springframework.web.bind.annotation.RestController;

/**
 * 范围就绪查询（{@code GET /api/admin/official/sync/readiness}）。
 *
 * <p>与 {@code OfficialSyncAdminController} 同前缀但单独一个类：那个控制器是"看状态 + 点补偿"的
 * 运维面板，这里回答的是"能不能发布"，调用方是发布脚本/数据侧而不是人，演进节奏不同。
 *
 * <p>读接口同样要令牌：就绪结论会暴露"某个行业的数据缺口有多大"，属于运营敏感信息。
 * 不传 {@code datasetKey} 时用配置的官方数据集，避免 null 被拼进 ES 查询。
 */
@Slf4j
@RestController
@RequestMapping("/api/admin/official/sync")
public class OfficialReadinessController {

    private final AdminGuard guard;
    private final OfficialReadinessService service;

    public OfficialReadinessController(AdminGuard guard, OfficialReadinessService service) {
        this.guard = guard;
        this.service = service;
    }

    /**
     * 兼容入口：只按数据集判定（运维粗看 / 既有测试调用）。
     *
     * <p>刻意不加 {@code @GetMapping}——同一路径不能有两个映射；Spring 只认下面那个带范围参数的。
     */
    public ApiResponse<OfficialReadinessView> readiness(String token, String operator, String datasetKey) {
        return readiness(token, operator, datasetKey, null, null, null, null, null, null);
    }

    /**
     * 就绪查询。<b>带范围参数才是发布闸门用的那个判定</b>。
     *
     * <p>不带 sku/from/to 时退化为「整个数据集」，只能用于运维粗看；
     * 一整个数据集可见 3 条，不代表某天某个 SKU 可以发报告（真机上就是这么误判 True 的）。
     */
    @GetMapping("/readiness")
    public ApiResponse<OfficialReadinessView> readiness(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestHeader(value = "X-Operator", required = false) String operator,
            @RequestParam(value = "datasetKey", required = false) String datasetKey,
            @RequestParam(value = "sku", required = false) String sku,
            @RequestParam(value = "platform", required = false) String platform,
            @RequestParam(value = "from", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(value = "to", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(value = "bizDate", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate bizDate,
            @RequestParam(value = "governanceRevision", required = false) String governanceRevision) {
        guard.require(token, operator, "查看官方数据集范围就绪状态");
        LocalDate start = from != null ? from : bizDate;
        LocalDate end = to != null ? to : bizDate;
        try {
            if (start == null || end == null) {
                return ApiResponse.ok(service.check(datasetKey));
            }
            OfficialReadinessScope scope = new OfficialReadinessScope(
                    datasetKey, sku, platform, start, end, null, governanceRevision);
            return ApiResponse.ok(service.check(scope));
        } catch (Exception e) {
            // 就绪接口是发布闸门：存储/搜索不可达只能得出"结论未知"，
            // 冒 500 会让发布脚本把"环境没起来"误读成"服务坏了"，也让运维拿不到任何线索。
            log.error("official 就绪检查异常，降级为 UNKNOWN datasetKey={}", datasetKey, e);
            return ApiResponse.ok(service.unknown(datasetKey, OfficialReadinessCodes.INTERNAL_ERROR,
                    "就绪检查内部异常，无法给出确定结论: " + e.getClass().getSimpleName()
                            + (e.getMessage() == null ? "" : ": " + e.getMessage())));
        }
    }
}
