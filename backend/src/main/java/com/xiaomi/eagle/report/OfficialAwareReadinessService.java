package com.xiaomi.eagle.report;

import com.xiaomi.eagle.official.OfficialTimes;
import com.xiaomi.eagle.official.readiness.OfficialReadinessCodes;
import com.xiaomi.eagle.official.readiness.OfficialReadinessReason;
import com.xiaomi.eagle.official.readiness.OfficialReadinessScope;
import com.xiaomi.eagle.official.readiness.OfficialReadinessService;
import com.xiaomi.eagle.official.readiness.OfficialReadinessState;
import com.xiaomi.eagle.official.readiness.OfficialReadinessView;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 就绪路由：官方数据集（{@code ds:*:official}）走 {@link OfficialReadinessService} 的结论
 * （official_ingest_batch 未完成批次 + 投影计数 + ES 可见数 + 对账差异），
 * 其它数据集仍交给按 {@code eagle.report.readiness-mode} 选出的实现（demo/prod）。
 *
 * <p>为什么必须分开：官方数据集的"齐不齐"根本不在 review_import_batch 里，用本地批次表去判断
 * 只会得到「下没有已完成的导入批次」，于是官方日报永远卡在 IMPORT_BATCH——真机就是这样卡住的。
 *
 * <p>为什么用 {@link ObjectProvider} 拿委托：本类本身也是 {@link ReportReadinessPort}，
 * 直接注入 {@code List<ReportReadinessPort>} 会把自己也注进来（自引用）。这里显式排除自身，
 * 且按需解析，模块没启用时也不会拖垮启动。
 */
@Slf4j
@Primary
@Service
public class OfficialAwareReadinessService implements ReportReadinessPort {

    private final ObjectProvider<ReportReadinessPort> delegates;
    private final ObjectProvider<OfficialReadinessService> official;
    private final ReportProperties properties;

    public OfficialAwareReadinessService(ObjectProvider<ReportReadinessPort> delegates,
                                         ObjectProvider<OfficialReadinessService> official,
                                         ReportProperties properties) {
        this.delegates = delegates;
        this.official = official;
        this.properties = properties;
    }

    @Override
    public ReportModels.Readiness check(ReportModels.ReportScope scope) {
        if (properties.isOfficialReadinessEnabled() && ReportScopes.official(scope.datasetKey())) {
            ReportModels.Readiness officialReadiness = checkOfficial(scope);
            if (officialReadiness != null) {
                return officialReadiness;
            }
        }
        return delegate().check(scope);
    }

    /** 官方数据集结论 → 报告侧就绪模型；服务不可用时返回 null 交给默认实现（不冒充"已就绪"）。 */
    private ReportModels.Readiness checkOfficial(ReportModels.ReportScope scope) {
        OfficialReadinessService service = official.getIfAvailable();
        if (service == null) {
            log.info("official readiness service unavailable, fallback to report readiness for {}",
                    scope.datasetKey());
            return null;
        }
        LocalDate[] window = ReportScopes.window(scope.reportType(), scope.bizDate());
        /*
         * 关键：判定必须带上「本报告真正的范围」——dataset + sku + 窗口。
         * 以前只传 datasetKey，于是 SKU 7002 / 2026-11-25 的日报被判 READY，
         * 理由还是「整个官方数据集已投影 3 条」，而当天一条都没有（唯一命中在前一天）。
         * 全数据集可见 ≠ 本范围就绪：一个是「库里有东西」，一个是「这份报告要的那几天齐了」。
         */
        OfficialReadinessScope officialScope = new OfficialReadinessScope(scope.datasetKey(), scope.sku(),
                null, window[0], window[1], OfficialTimes.ZONE.getId(), null);
        ReportModels.Readiness.Scope reportScope = ReportScopeBlocks.of(scope.datasetKey(), scope.sku(), null,
                window[0], window[1], null);

        OfficialReadinessView view;
        try {
            view = service.check(officialScope);
        } catch (RuntimeException e) {
            // 探测本身失败只能判"未就绪"，绝不能让一次 Mongo/MySQL 抖动把日报判死或放行
            log.warn("official readiness check failed scope={}: {}", officialScope.key(), e.getMessage());
            return ReportModels.Readiness.waiting("OFFICIAL_READINESS_ERROR",
                    "官方数据集就绪检查失败（不当作已就绪）：" + e.getMessage(), reportScope);
        }
        // revision 由范围 + 数据共同决定：范围变了或数据变了，凭据必然不同
        ReportModels.Readiness.Scope scoped = ReportScopeBlocks.of(scope.datasetKey(), scope.sku(), null,
                window[0], window[1], view.revision());
        long projected = view.counts() == null ? 0L : view.counts().getOrDefault("PROJECTED", 0L);
        if (view.state() == OfficialReadinessState.UNKNOWN) {
            /*
             * 基建不可达：这不是「没数据」，是「不知道」。必须原样把 STORE_UNAVAILABLE /
             * SEARCH_UNAVAILABLE 交给上层，让任务停在 WAITING_DATA 并说明原因，
             * 而不是 500 更不是发一份 0 条的报告。
             */
            String code = view.firstCode() == null ? OfficialReadinessCodes.STORE_UNAVAILABLE : view.firstCode();
            return ReportModels.Readiness.waiting(code, describe(view), scoped);
        }
        if (view.ready()) {
            /*
             * 范围内 0 条是「真零」——但只有台账证明该采的都采了才允许这么写（view.zeroInScope）。
             * 不能再用 projected==0 兜底：投影 0 也可能只是没采，那正是要拦住的缺数据。
             */
            boolean zero = view.zeroInScope();
            String ledger = view.ledgerRevision() == null ? "-" : view.ledgerRevision();
            String note = zero
                    ? "官方范围内确认为零（" + scoped.describe() + "，台账完整 " + ledger + "，按 0 条出报告）"
                    : "官方范围内已就绪（" + scoped.describe() + "，投影 " + projected + " 条，"
                            + "ES 可见 " + text(view.esVisibleCount()) + " 条，台账 " + ledger + "）";
            String dataVersion = view.revision() + "|ledger=" + ledger;
            return ReportModels.Readiness.ready(
                    new ReportModels.Readiness.Credential(scope.datasetKey(), scope.bizDate(),
                            window[0], window[1].plusDays(1), dataVersion, null, true, projected,
                            null, note, window[0], window[1], Map.of("ledgerRevision", ledger)),
                    scoped);
        }
        List<OfficialReadinessReason> reasons = view.reasons();
        String blocking = reasons.isEmpty() ? "OFFICIAL_NOT_READY" : reasons.get(0).code();
        return ReportModels.Readiness.waiting(blocking, describe(view), scoped);
    }

    private String describe(OfficialReadinessView view) {
        StringBuilder note = new StringBuilder("官方数据集未就绪（")
                .append(view.state() == null ? "UNKNOWN" : view.state().name())
                .append("）：");
        List<OfficialReadinessReason> reasons = view.reasons();
        if (reasons.isEmpty()) {
            note.append("无具体原因");
        } else {
            for (int i = 0; i < reasons.size(); i++) {
                if (i > 0) {
                    note.append("；");
                }
                note.append(reasons.get(i).message());
            }
        }
        return note.toString();
    }

    private String text(Long value) {
        return value == null ? "未知" : value.toString();
    }

    private ReportReadinessPort delegate() {
        return delegates.orderedStream()
                .filter(candidate -> candidate != this)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("没有可用的报告就绪实现（demo/prod 都未启用）"));
    }

    /** 便于排障：当前委托实现类型。 */
    public String delegateType() {
        try {
            return delegate().getClass().getSimpleName();
        } catch (RuntimeException e) {
            return "none";
        }
    }

    /** 供测试断言：官方结论里的计数键。 */
    static Map<String, Long> countsOf(OfficialReadinessView view) {
        return view.counts() == null ? Map.of() : view.counts();
    }
}
