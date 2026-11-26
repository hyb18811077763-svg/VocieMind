package com.xiaomi.eagle.official.readiness;

import com.xiaomi.eagle.official.OfficialNlpProperties;
import com.xiaomi.eagle.official.OfficialTimes;
import com.xiaomi.eagle.official.projection.OfficialProjectionStates;
import com.xiaomi.eagle.official.projection.OfficialProjectionStore;
import com.xiaomi.eagle.official.reconcile.OfficialReconcileAuditStore;
import com.xiaomi.eagle.official.reconcile.OfficialReconcileFinding;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 范围就绪服务：回答"这份官方数据集现在能不能发布"。
 *
 * <p>设计上只做判定，不做修复——修复属于投影扫描器（重试）与对账补偿（重登），
 * 这里顺手去改状态就会让"就绪"这个接口变成又一个隐式写入口。
 *
 * <p>判定顺序与优先级：
 * <ol>
 *   <li>先算 Mongo 各状态计数（一次性读，后面所有判断都用同一份快照）；</li>
 *   <li>异常计数 -> PROJECTION_PENDING / PROJECTION_FAILED / PROJECTION_QUARANTINED 分开报，
 *       因为处置动作不同（等待 / 修 mapping 后补偿 / 人工确认后者）；</li>
 *   <li>打一次 ES 的 size:0 查询拿真实可见数：查不到 -> SEARCH_UNAVAILABLE + {@link OfficialReadinessState#UNKNOWN}，
 *       <b>绝不当作 0</b>；拿到但与 PROJECTED 不等 -> SEARCH_NOT_VISIBLE（两边数量都带上）；</li>
 *   <li>接收台账里未 DONE 的批次（含成员缺口）-> INGEST_PENDING；</li>
 *   <li>对账审计里"严重差异且未成功重登"的条目 -> RECONCILE_DRIFT。</li>
 * </ol>
 *
 * <p>多条 reason 会同时返回：运维一次就能看到全部阻塞点，而不是修一条刷一次。
 * 任何一处<b>基础设施不可达</b>都让整份结论降为 {@link OfficialReadinessState#UNKNOWN}：
 * Mongo 计数读不到、台账/审计读不到 → {@code STORE_UNAVAILABLE}（中文说明里点名组件），
 * ES 查不到 → {@code SEARCH_UNAVAILABLE}。连"到底有多少条、用户能不能搜到"都确认不了，
 * 任何 READY/NOT_READY 的说法都是在猜；此时也绝不把不可达写成 0。
 */
@Slf4j
@Service
public class OfficialReadinessService {

    /** 对账审计回看窗口：够覆盖最近数十轮巡检，又不会把历史噪音带进来。 */
    static final int AUDIT_WINDOW = 300;
    /** 未完成批次回看窗口。 */
    static final int BATCH_WINDOW = 200;
    /** 报告里最多点名的批次号个数（只给线索，数量另给）。 */
    private static final int NAMED_BATCHES = 3;

    /** 需要拦住发布的严重差异：缺失 / 落后 / 同版异内容（附着"能不能自动重登"无关，见下方说明）。 */
    private static final Set<String> SERIOUS_CATEGORIES = Set.of(
            OfficialReconcileFinding.Category.MISSING_DOC.name(),
            OfficialReconcileFinding.Category.VERSION_LAG.name(),
            OfficialReconcileFinding.Category.SAME_VERSION_DIFF_CONTENT.name());

    private final OfficialProjectionStore store;
    private final OfficialReadinessBatchPort batchPort;
    private final OfficialReadinessSearchPort searchPort;
    private final OfficialReconcileAuditStore audit;
    /** 预期台账；为 null 时（离线替身/未接入采集层）不做台账判定，只按投影+可见性判。 */
    private final OfficialScopeCoveragePort coverage;
    /** 当前治理修订；为 null 时无法核验调用方给出的预期治理版本（给出预期就判 UNKNOWN）。 */
    private final OfficialGovernanceRevisionPort governance;
    private final String defaultDatasetKey;

    /** 兼容构造：不带台账（历史调用方/离线测试）。范围判定会缺「真零 vs 缺数据」的证据，仅作退化路径。 */
    public OfficialReadinessService(OfficialProjectionStore store, OfficialReadinessBatchPort batchPort,
                                    OfficialReadinessSearchPort searchPort, OfficialReconcileAuditStore audit,
                                    OfficialNlpProperties properties) {
        this(store, batchPort, searchPort, audit, null, null, properties);
    }

    /** 兼容构造：带台账、不带治理修订端口。 */
    public OfficialReadinessService(OfficialProjectionStore store, OfficialReadinessBatchPort batchPort,
                                    OfficialReadinessSearchPort searchPort, OfficialReconcileAuditStore audit,
                                    OfficialScopeCoveragePort coverage, OfficialNlpProperties properties) {
        this(store, batchPort, searchPort, audit, coverage, null, properties);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public OfficialReadinessService(OfficialProjectionStore store, OfficialReadinessBatchPort batchPort,
                                    OfficialReadinessSearchPort searchPort, OfficialReconcileAuditStore audit,
                                    OfficialScopeCoveragePort coverage, OfficialGovernanceRevisionPort governance,
                                    OfficialNlpProperties properties) {
        this.store = store;
        this.batchPort = batchPort;
        this.searchPort = searchPort;
        this.audit = audit;
        this.coverage = coverage;
        this.governance = governance;
        this.defaultDatasetKey = properties.getDatasetKey();
    }

    /**
     * 数据集级判定（等价于「全盘、不限窗口」）。
     *
     * <p>保留它是因为控制台/巡检只需要知道「整个数据集齐不齐」；报告侧<b>不得</b>再走这一条——
     * 全盘读得到 3 条，不代表 SKU 7002 在 2026-11-25 有 3 条。
     */
    public OfficialReadinessView check(String datasetKey) {
        return check(OfficialReadinessScope.wholeDataset(resolveDataset(datasetKey), null, null));
    }

    /**
     * 范围级判定：只校验 {@code dataset + sku + platform + [from, to]} 这一片文档是否已投影/可见，
     * 以及这片范围的<b>预期台账</b>是否齐备。
     *
     * <p>三个结论的含义（下游按它决定「发」「等」还是「找人」）：
     * <ul>
     *   <li>{@link OfficialReadinessState#READY}：范围内文档已投影且搜索可见，<b>并且</b>台账证明窗口内
     *       每个跟踪平台的每一天都完整覆盖、预期治理修订已核验。此时若范围内确实 0 条，就是<b>真零</b>
     *       （{@link OfficialReadinessView#zero()}），下游必须用 {@code MetricPolicy} 的 ZERO 语义表达；</li>
     *   <li>{@link OfficialReadinessState#NOT_READY}：有具体缺口——未纳入跟踪/本窗口无台账/台账断档
     *       （{@code LEDGER_MISSING}、{@code COLLECT_GAP}，点名平台与日期）、治理修订不符
     *       （{@code GOVERNANCE_REVISION_MISMATCH}）、投影未完成/永久失败/隔离、搜索不可见；</li>
     *   <li>{@link OfficialReadinessState#UNKNOWN}：Mongo/MySQL/ES 任一不可达（{@code STORE_UNAVAILABLE} /
     *       {@code SEARCH_UNAVAILABLE}），证明不了完整性，绝不降级成 0 或 READY。</li>
     * </ul>
     *
     * <p>台账要求只在<b>带窗口</b>的范围上生效：数据集级巡检没有「窗口」，问「这几天采过没有」没有意义。
     */
    public OfficialReadinessView check(OfficialReadinessScope scope) {
        OfficialReadinessScope effective = scope == null
                ? OfficialReadinessScope.wholeDataset(resolveDataset(null), null, null)
                : new OfficialReadinessScope(resolveDataset(scope.datasetKey()), scope.sku(),
                scope.platform(), scope.from(), scope.to(), scope.timezone(), scope.governanceRevision());
        String dataset = effective.datasetKey();
        boolean scoped = effective.hasSku() || effective.from() != null;
        Long fromMs = effective.fromEpochMs();
        Long toMs = effective.toEpochMsExclusive();

        // 每一项外部依赖单独归类：任何一处"不可达"都只能得出 UNKNOWN，
        // 既不能冒 500（真机踩过：Docker 全停 → MongoTimeoutException 直接把请求打穿），
        // 也不能把不可达当成 0（那会把"查不到"读成"确认没有文档"）。
        List<OfficialReadinessReason> reasons = new ArrayList<>();
        boolean unknown = false;

        Map<String, Long> counts = null;
        try {
            counts = new LinkedHashMap<>(store.countByState(dataset, effective.sku(), fromMs, toMs));
        } catch (RuntimeException e) {
            unknown = true;
            log.warn("official 就绪检查读取投影计数失败（Mongo）{}: {}", effective.key(), message(e));
            reasons.add(OfficialReadinessReason.unknown(OfficialReadinessCodes.STORE_UNAVAILABLE,
                    "Mongo 不可达，无法读取投影状态计数（不把不可达当 0）: " + message(e)));
        }
        boolean countsKnown = counts != null;
        long projected = countsKnown ? count(counts, OfficialProjectionStates.PROJECTED) : -1L;
        long pending = countsKnown ? count(counts, OfficialProjectionStates.PENDING) : 0L;
        long claimed = countsKnown ? count(counts, OfficialProjectionStates.CLAIMED) : 0L;
        long failed = countsKnown ? count(counts, OfficialProjectionStates.FAILED) : 0L;
        long quarantined = countsKnown ? count(counts, OfficialProjectionStates.QUARANTINED) : 0L;

        /*
         * 未完成批次只在「全盘」判定里作为阻塞项：批次表只有数据集粒度，没有 sku/发布日期，
         * 把它挂到单品范围上会让「别的 SKU 的批次」阻塞本 SKU 的报告——这正是要消灭的粗粒度判定。
         */
        List<OfficialReadinessBatchPort.BatchLag> openBatches = List.of();
        int openBatchCount;
        if (scoped) {
            openBatchCount = 0;
        } else {
            try {
                openBatches = batchPort.openBatches(dataset, BATCH_WINDOW);
                openBatchCount = openBatches.size();
            } catch (RuntimeException e) {
                openBatchCount = -1;   // 未知，不是 0
                unknown = true;
                log.warn("official 就绪检查读取未完成批次失败（MySQL）dataset={}: {}", dataset, message(e));
                reasons.add(OfficialReadinessReason.unknown(OfficialReadinessCodes.STORE_UNAVAILABLE,
                        "接收台账（MySQL）不可达，无法确认未完成批次（不把不可达当 0 个）: " + message(e)));
            }
        }
        if (!openBatches.isEmpty()) {
            int missing = 0;
            for (OfficialReadinessBatchPort.BatchLag lag : openBatches) {
                if (lag.membersMissing()) {
                    missing++;
                }
            }
            reasons.add(new OfficialReadinessReason(OfficialReadinessCodes.INGEST_PENDING,
                    "存在 " + openBatches.size() + " 个未完成接收批次（成员未登记 " + missing + " 个），如 "
                            + named(openBatches) + "；需上游按同批次号重投续做",
                    openBatches.size()));
        }

        if (countsKnown) {
            long inFlight = pending + claimed;
            if (inFlight > 0) {
                reasons.add(new OfficialReadinessReason(OfficialReadinessCodes.PROJECTION_PENDING,
                        "范围内仍有 " + inFlight + " 条文档待投影（PENDING " + pending + " / PROJ_CLAIMED "
                                + claimed + "），等扫描器跑完再判定（" + effective.describe() + "）", inFlight));
            }
            if (failed > 0) {
                reasons.add(new OfficialReadinessReason(OfficialReadinessCodes.PROJECTION_FAILED,
                        failed + " 条文档投影永久失败（FAILED），需修复映射后走人工补偿；不会自动重试", failed));
            }
            if (quarantined > 0) {
                reasons.add(new OfficialReadinessReason(OfficialReadinessCodes.PROJECTION_QUARANTINED,
                        quarantined + " 条文档因 409 同版异内容被隔离（PROJ_QUARANTINED），需人工确认后再重登",
                        quarantined));
            }
        }

        Long visible = null;
        /*
         * 只有投影数可信时才去问 ES：单独一个「可见 0 条」会被读成「范围内确实没有」，
         * 而在投影库不可达的前提下它什么都不能证明。宁可留 null（未知）。
         */
        if (countsKnown) {
            try {
                visible = searchPort.visibleCount(dataset, effective.sku(), fromMs, toMs);
            } catch (IOException | RuntimeException e) {
                unknown = true;
                log.warn("official 就绪检查读取 ES 失败 {}: {}", effective.key(), message(e));
                reasons.add(OfficialReadinessReason.unknown(OfficialReadinessCodes.SEARCH_UNAVAILABLE,
                        "搜索侧（ES）不可用，无法确认可见条数（不作为 0 处理）: " + message(e)));
            }
        }
        // 已投影数未知时不能做等值比较，否则等于拿"未知"跟可见数比
        if (countsKnown && visible != null && visible != projected) {
            reasons.add(new OfficialReadinessReason(OfficialReadinessCodes.SEARCH_NOT_VISIBLE,
                    "范围内搜索实际可见 " + visible + " 条，与已投影 " + projected + " 条不一致（差 "
                            + Math.abs(visible - projected) + " 条）", Math.abs(visible - projected)));
        }

        /*
         * 台账：带窗口的范围必须用台账证明「这几天该采的采过」，投影/搜索可见只能当辅助证据。
         * 「0 条」在缺数据时和真零时长一个样，只有台账能把它俩分开——
         * 没有台账（未跟踪 / 本窗口无记录）一律不许 READY，更不许说成真零。
         */
        boolean ledgerRequired = effective.from() != null;
        boolean ledgerComplete = !ledgerRequired;
        String ledgerNote = "ledger=none";
        String ledgerRevision = null;
        OfficialScopeCoveragePort.Ledger ledger = null;
        if (ledgerRequired) {
            if (coverage == null) {
                unknown = true;
                reasons.add(OfficialReadinessReason.unknown(OfficialReadinessCodes.STORE_UNAVAILABLE,
                        "采集台账端口未接入，无法证明 " + effective.describe()
                                + " 是否采全（投影/搜索可见不能单独作为台账就绪证据）"));
            } else {
                try {
                    ledger = coverage.ledger(effective);
                } catch (RuntimeException e) {
                    unknown = true;
                    log.warn("official 就绪检查读取采集台账失败 {}: {}", effective.key(), message(e));
                    reasons.add(OfficialReadinessReason.unknown(OfficialReadinessCodes.STORE_UNAVAILABLE,
                            "采集台账（MySQL）不可达，无法确认范围是否采全（不把不可达当已采全）: " + message(e)));
                }
            }
        }
        if (ledger != null) {
            ledgerComplete = ledger.complete();
            ledgerRevision = ledger.ref();
            ledgerNote = "ledger=" + (ledger.ref() == null ? "-" : ledger.ref())
                    + (ledger.tracked() ? ":tracked" : ":untracked")
                    + (ledger.present() ? ":present" : ":absent")
                    + (ledger.complete() ? ":complete" : ":incomplete")
                    + "|platforms=" + ledger.platforms();
            if (!ledger.tracked()) {
                /*
                 * NOT_TRACKED：台账里根本没有这个 SKU/平台的预期记录。
                 * 真机事故就是这里被当成「确实没数据」：SKU 7002 台账 0 条 → 搜索可见 0 → READY/真零。
                 * 「没跟踪」只说明不知道上游该交什么，不能说明交付完整，必须拦住发布。
                 */
                reasons.add(new OfficialReadinessReason(OfficialReadinessCodes.LEDGER_MISSING,
                        "未纳入采集跟踪（NOT_TRACKED）：" + effective.describe()
                                + " 在采集台账里没有任何预期记录，无法证明该范围该采的数据已经采过；"
                                + "不能当作真零，也不能靠投影/搜索可见放行", 0L));
            } else if (!ledger.present()) {
                reasons.add(new OfficialReadinessReason(OfficialReadinessCodes.LEDGER_MISSING,
                        "缺预期台账：" + effective.describe() + " 在采集台账里没有本窗口的任何记录"
                                + "（窗口外的日期不能借，例如只采到前一天也不算），无法证明这几天应该采的数据"
                                + "已经采过；不能当作真零", 0L));
            } else if (!ledger.uncoveredDays().isEmpty()) {
                reasons.add(new OfficialReadinessReason(OfficialReadinessCodes.COLLECT_GAP,
                        "采集断档：" + effective.describe() + " 在 " + gapText(ledger)
                                + " 没有完整覆盖（跟踪平台 " + platformsText(ledger) + "，仍排队 "
                                + ledger.pendingDays().size() + " 天）；任一平台/任一天缺都不能发布",
                        ledger.uncoveredDays().size()));
            }
        }
        if (!unknown && reasons.isEmpty() && !ledgerComplete) {
            // 兜底：台账端口给出了「不完整」但没落到上面任何分支时，也不许放行
            reasons.add(new OfficialReadinessReason(OfficialReadinessCodes.LEDGER_MISSING,
                    "采集台账未证明 " + effective.describe() + " 完整覆盖，不能判定就绪", 0L));
        }

        /*
         * 治理修订：调用方给了预期版本（scope.governanceRevision）时，必须与 gov_run 里
         * 当前已完成的版本一致；读不到修订是「无法核验」，不是「没变化」。
         * 迟到修订会让 revision 变化，报告发布前的复验因此必然重新判定。
         */
        String govObserved = null;
        if (governance != null) {
            try {
                govObserved = governance.currentRevision(dataset);
            } catch (RuntimeException e) {
                if (effective.governanceRevision() != null) {
                    unknown = true;
                    log.warn("official 就绪检查读取治理修订失败 dataset={}: {}", dataset, message(e));
                    reasons.add(OfficialReadinessReason.unknown(OfficialReadinessCodes.STORE_UNAVAILABLE,
                            "治理台账（MySQL gov_run）不可达，无法核验预期治理修订 "
                                    + effective.governanceRevision() + "（不把不可达当已核验）: " + message(e)));
                } else {
                    log.debug("official 就绪检查读取治理修订失败（未要求核验）: {}", message(e));
                }
            }
        }
        String expectedGov = effective.governanceRevision();
        if (expectedGov != null) {
            if (governance == null || govObserved == null) {
                if (!unknown) {
                    unknown = true;
                    reasons.add(OfficialReadinessReason.unknown(OfficialReadinessCodes.STORE_UNAVAILABLE,
                            "无法核验预期治理修订 " + expectedGov + "（gov_run 无成功版本或治理端口未接入）"));
                }
            } else if (!sameRevision(expectedGov, govObserved)) {
                reasons.add(new OfficialReadinessReason(OfficialReadinessCodes.GOVERNANCE_REVISION_MISMATCH,
                        "治理修订不符：预期 " + expectedGov + "，当前已完成修订 " + govObserved
                                + "；迟到修订会改变口径，必须重新判定（" + effective.describe() + "）", 1L));
            }
        }
        String govNote = "gov=" + (expectedGov == null
                ? (govObserved == null ? "unknown" : govObserved)
                : expectedGov + (govObserved == null ? "/unknown" : "/" + govObserved));
        ledgerNote = ledgerNote + "|" + govNote;
        if (ledgerRevision != null) {
            // 台账凭据必须连治理修订一起快照：迟到修订后旧凭据不能继续用来发布
            ledgerRevision = ledgerRevision + "|" + govNote;
        }

        /*
         * 对账差异只有数据集粒度（审计条目带 officialKey 但不带 sku/发布日期），
         * 所以只在全盘判定里作为阻塞项；单品范围靠 SEARCH_NOT_VISIBLE + 台账覆盖来兜。
         */
        int drift;
        if (scoped) {
            drift = 0;
        } else {
            try {
                drift = unrepairedDrift(dataset);
            } catch (RuntimeException e) {
                drift = -1;   // 未知，不是 0
                unknown = true;
                log.warn("official 就绪检查读取对账审计失败 dataset={}: {}", dataset, message(e));
                reasons.add(OfficialReadinessReason.unknown(OfficialReadinessCodes.STORE_UNAVAILABLE,
                        "对账审计（MySQL）不可达，无法确认未修复差异（不把不可达当 0 条）: " + message(e)));
            }
            if (drift > 0) {
                reasons.add(new OfficialReadinessReason(OfficialReadinessCodes.RECONCILE_DRIFT,
                        "对账审计里仍有 " + drift + " 条严重差异未修复（缺失/落后/同版异内容），需重登或人工确认",
                        drift));
            }
        }

        Map<String, Long> countsView = countsKnown ? Map.copyOf(counts) : Map.of();
        OfficialReadinessState state;
        if (unknown) {
            // 任何一处基础设施不可达都不下确定性结论：下游看到 UNKNOWN 应等待或人工介入
            state = OfficialReadinessState.UNKNOWN;
        } else if (!reasons.isEmpty()) {
            state = OfficialReadinessState.NOT_READY;
        } else {
            state = OfficialReadinessState.READY;
        }

        boolean zero = state == OfficialReadinessState.READY && countsKnown && projected == 0L
                && visible != null && visible == 0L
                && (!ledgerRequired || (ledger != null && ledger.complete()));

        String revision = revision(effective, countsView, projected, visible, openBatchCount, drift, ledgerNote);
        log.info("official 就绪检查 {} state={} zero={} reasons={} revision={}", effective.key(), state, zero,
                reasons.size(), revision);
        return new OfficialReadinessView(effective, dataset, state, List.copyOf(reasons), revision,
                LocalDateTime.now(OfficialTimes.ZONE), countsView, projected, visible,
                openBatchCount, drift, ledgerRevision, zero);
    }

    /**
     * 兜底视图：控制器捕获到服务抛出的任何异常时使用（reason=INTERNAL_ERROR）。
     *
     * <p>为什么还要这一层：单个数据源的异常已经在 {@link #check} 内分类，但代码缺陷/未预期异常
     * 仍可能穿出去。发布脚本看到 500 只会当成"服务挂了"，看到 UNKNOWN 才知道"是数据没证明"。
     */
    public OfficialReadinessView unknown(String datasetKey, String code, String message) {
        String dataset = resolveDataset(datasetKey);
        log.warn("official 就绪检查降级为 UNKNOWN dataset={} code={} reason={}", dataset, code, message);
        OfficialReadinessScope scope = OfficialReadinessScope.wholeDataset(dataset, null, null);
        return new OfficialReadinessView(scope, dataset, OfficialReadinessState.UNKNOWN,
                List.of(OfficialReadinessReason.unknown(code, message)),
                revision(scope, Map.of(), -1L, null, -1, -1, "ledger=unknown"),
                LocalDateTime.now(OfficialTimes.ZONE), Map.of(), -1L, null, -1, -1, null, false);
    }

    private String resolveDataset(String datasetKey) {
        return StringUtils.hasText(datasetKey) ? datasetKey.trim() : defaultDatasetKey;
    }

    private static String message(Throwable e) {
        String msg = e.getMessage();
        return msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg;
    }

    /**
     * 数出"严重差异且未被成功重登覆盖"的条目。
     *
     * <p>{@code recent} 返回的是<b>新到旧</b>，所以按返回顺序遍历时，同一 key+category 的
     * 重登记录（REQUEUE/REQUEUED）总是出现在它那条 SCAN 之前——这正是"后发生"的语义，
     * 不需要比较时间戳（同一轮巡检里多条记录的时间戳只差毫秒，比较反而不可靠）。
     *
     * <p>为什么"成功重登"就算已处理：重登把义务交还投影链路，之后是否真的写进 ES
     * 会体现在 PROJECTED 计数与 SEARCH_NOT_VISIBLE 上，不需要在这里重复计一次，
     * 否则一条已重投的差异会一直阻塞发布直到下一轮巡检证明它消失。
     *
     * <p>补偿审计记录的 datasetKey 为 null（见 OfficialIndexReconciler.compensate），
     * 所以这里取全量窗口再按"null 或同数据集"过滤，不能用带 datasetKey 的查询把它们漏掉。
     */
    int unrepairedDrift(String datasetKey) {
        List<OfficialReconcileAuditStore.Entry> entries = audit.recent(null, AUDIT_WINDOW);
        Set<String> repaired = new HashSet<>();
        Set<String> counted = new HashSet<>();
        int drift = 0;
        for (OfficialReconcileAuditStore.Entry entry : entries) {
            String key = entry.officialKey();
            String category = entry.category();
            if (key == null || category == null) {
                continue;
            }
            if (entry.datasetKey() != null && !datasetKey.equals(entry.datasetKey())) {
                continue;
            }
            String signature = key + "|" + category;
            if ("REQUEUE".equals(entry.action()) && "REQUEUED".equals(entry.result())) {
                repaired.add(signature);
                continue;
            }
            // SCAN 才是"巡检发现"。历史上同一条差异可能出现在多轮巡检里，只算一条。
            if ("SCAN".equals(entry.action()) && SERIOUS_CATEGORIES.contains(category)
                    && !repaired.contains(signature) && counted.add(signature)) {
                drift++;
            }
        }
        return drift;
    }

    /**
     * 范围修订凭据（sha256 前 16 位）。
     *
     * <p>覆盖：<b>范围身份</b>（dataset + sku + platform + 窗口 + 时区 + 治理版本）+ 已投影数 +
     * ES 可见数 + 未完成批次数 + 未修复差异数 + 各状态计数 + 台账状态。
     *
     * <p>为什么把范围身份也串进去：两个不同范围（SKU 7002 / SKU 7001）可能凑出同样的计数，
     * 复验就会拿「别的范围」的凭据放过本范围。带上范围身份后，跨范围复用必然 revision 不等。
     *
     * <p>ES 不可达时用 {@code unknown} 占位——它同样是「这一份结论的前提」，
     * 从有数据变成查不到也必须换凭据。
     */
    static String revision(OfficialReadinessScope scope, Map<String, Long> counts, long projected, Long visible,
                           int openBatches, int drift, String ledgerNote) {
        StringBuilder canonical = new StringBuilder("official-readiness:v2");
        canonical.append("|scope=").append(scope == null ? "-" : scope.key())
                .append("|dataset=").append(scope == null ? "-" : scope.datasetKey())
                .append("|projected=").append(projected)
                .append("|visible=").append(visible == null ? "unknown" : visible)
                .append("|openBatches=").append(openBatches)
                .append("|drift=").append(drift)
                .append("|").append(ledgerNote == null ? "ledger=none" : ledgerNote)
                .append("|states=");
        for (Map.Entry<String, Long> entry : new TreeMap<>(counts).entrySet()) {
            canonical.append(entry.getKey()).append(':').append(entry.getValue()).append(';');
        }
        return sha256Hex(canonical.toString()).substring(0, 16);
    }

    /** 点名几条日期（最多 NAMED_BATCHES 个，避免原因串无限长）。 */
    private static String namedDays(List<java.time.LocalDate> days) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < days.size() && i < NAMED_BATCHES; i++) {
            if (i > 0) {
                sb.append('、');
            }
            sb.append(days.get(i));
        }
        if (days.size() > NAMED_BATCHES) {
            sb.append(" 等 ").append(days.size()).append(" 天");
        }
        return sb.toString();
    }

    /**
     * 断档描述：优先按平台点名「哪个平台 + 哪几天」，让运维不用猜是哪个渠道漏采。
     * 台账没有平台明细（旧实现/替身）时退回只点日期。
     */
    private static String gapText(OfficialScopeCoveragePort.Ledger ledger) {
        if (ledger.platformGaps().isEmpty()) {
            return namedDays(ledger.uncoveredDays());
        }
        StringBuilder sb = new StringBuilder();
        int named = 0;
        for (OfficialScopeCoveragePort.Ledger.PlatformGap gap : ledger.platformGaps()) {
            if (named >= NAMED_BATCHES) {
                break;
            }
            if (named > 0) {
                sb.append("；");
            }
            sb.append(gap.describe());
            named++;
        }
        if (ledger.platformGaps().size() > NAMED_BATCHES) {
            sb.append(" 等 ").append(ledger.platformGaps().size()).append(" 个平台存在缺口");
        }
        return sb.toString();
    }

    private static String platformsText(OfficialScopeCoveragePort.Ledger ledger) {
        return ledger.platforms().isEmpty() ? "未登记" : String.join("、", ledger.platforms());
    }

    /** 治理修订比较：允许调用方写 {@code 7} 或 {@code v7}，其余一律按字符串严格比对。 */
    static boolean sameRevision(String expected, String observed) {
        if (expected == null || observed == null) {
            return false;
        }
        return normalizeRevision(expected).equalsIgnoreCase(normalizeRevision(observed));
    }

    private static String normalizeRevision(String revision) {
        String value = revision.trim();
        if (value.startsWith("v") || value.startsWith("V")) {
            value = value.substring(1);
        }
        return value;
    }

    private static String named(List<OfficialReadinessBatchPort.BatchLag> lags) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lags.size() && i < NAMED_BATCHES; i++) {
            if (i > 0) {
                sb.append('、');
            }
            sb.append(lags.get(i).describe());
        }
        if (lags.size() > NAMED_BATCHES) {
            sb.append(" 等");
        }
        return sb.toString();
    }

    private static long count(Map<String, Long> counts, String state) {
        Long value = counts.get(state);
        return value == null ? 0L : value;
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256", e);
        }
    }
}
