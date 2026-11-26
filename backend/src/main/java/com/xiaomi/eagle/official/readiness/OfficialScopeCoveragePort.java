package com.xiaomi.eagle.official.readiness;

import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 预期台账端口：回答「这个范围<i>本来应该有</i>多少天的数据被采过，实际采到没有」。
 *
 * <p>为什么就绪判定必须问这一句：只看「已投影几条 / ES 可见几条」无法区分
 * <b>真零</b>（范围内本来就没人评论）和<b>缺数据</b>（上游还没采/没投影完）。
 * 两者在报告里长得一模一样——都是 0 条——但一个可以发布，一个必须继续等。
 * 台账（{@code collect_coverage}，逐日、带 {@code COMPLETE_EMPTY} 零记录完成态）
 * 是唯一能证明「这一天确实采过且确实没有评论」的证据。<b>投影/搜索可见只能当辅助证据，
 * 绝不能单独证明台账就绪</b>：SKU 7002 在台账里 0 行时，搜索可见 0 条只说明「没东西」，
 * 不说明「该采的都采了」。
 *
 * <p>四类结论落在 {@link Ledger} 上，处置动作完全不同：
 * <ol>
 *   <li>{@code tracked=false}：该 SKU / 平台根本没纳入采集跟踪（NOT_TRACKED），
 *       台账里没有任何预期记录——判 {@code LEDGER_MISSING}，不许当作真零；</li>
 *   <li>{@code tracked=true, present=false}：跟踪了，但本窗口一条台账都没有
 *       （例如只有前一天的记录）——同样 {@code LEDGER_MISSING}，不得借用窗口外的日期；</li>
 *   <li>{@code present=true, uncoveredDays} 非空：窗口内某些平台/某些天没有完整覆盖，
 *       判 {@code COLLECT_GAP}，原因点名缺失的平台与日期；</li>
 *   <li>台账读取抛异常：调用方降级为 {@code UNKNOWN + STORE_UNAVAILABLE}，不当作「没缺口」。</li>
 * </ol>
 */
public interface OfficialScopeCoveragePort {

    /**
     * 读该范围的逐日覆盖情况。
     *
     * @throws RuntimeException 台账不可达（MySQL 失败）：调用方必须降级为 UNKNOWN，不能当作「没缺口」
     */
    Ledger ledger(OfficialReadinessScope scope);

    /**
     * 台账结论。
     *
     * @param present      窗口内是否存在任何预期台账记录（false = 缺本窗口证据）
     * @param tracked      该 SKU/平台是否纳入过采集跟踪（false = NOT_TRACKED，台账里从来不该有它）
     * @param uncoveredDays 窗口内没有完整覆盖的日子（含完全没有记录的日子），跨平台取并集
     * @param pendingDays  窗口内仍在排队（PLANNED）的日子
     * @param platforms    该 SKU 在本窗口出现的跟踪平台集合（平台=null 时逐个核对）
     * @param platformGaps 按平台归并的缺口（点名「哪个平台 + 哪几天」），任一平台缺都算不完整
     * @param ref          台账引用（scope/平台集合/状态摘要），进 revision 凭据
     */
    record Ledger(boolean present, boolean tracked, List<LocalDate> uncoveredDays,
                  List<LocalDate> pendingDays, Set<String> platforms,
                  List<PlatformGap> platformGaps, String ref) {

        /** 某平台在窗口内未完整覆盖的日子。 */
        public record PlatformGap(String platform, List<LocalDate> days) {

            public PlatformGap {
                platform = platform == null ? "*" : platform;
                days = days == null ? List.of() : List.copyOf(days);
            }

            public String describe() {
                return "平台 " + platform + " " + days;
            }
        }

        public Ledger {
            uncoveredDays = uncoveredDays == null ? List.of() : List.copyOf(uncoveredDays);
            pendingDays = pendingDays == null ? List.of() : List.copyOf(pendingDays);
            // 保留插入顺序：revision 里会拼平台集合，顺序抖动会让同一份数据算出不同凭据
            platforms = platforms == null ? Set.of()
                    : java.util.Collections.unmodifiableSet(new LinkedHashSet<>(platforms));
            platformGaps = platformGaps == null ? List.of() : List.copyOf(platformGaps);
        }

        /** 范围完整：跟踪在、窗口有台账、且窗口每一天每个跟踪平台都有完整覆盖。 */
        public boolean complete() {
            return tracked && present && uncoveredDays.isEmpty();
        }

        public static Ledger present(String ref, List<LocalDate> uncoveredDays, List<LocalDate> pendingDays) {
            return present(ref, uncoveredDays, pendingDays, Set.of(), List.of());
        }

        public static Ledger present(String ref, List<LocalDate> uncoveredDays, List<LocalDate> pendingDays,
                                     Set<String> platforms, List<PlatformGap> platformGaps) {
            return new Ledger(true, true, uncoveredDays, pendingDays, platforms, platformGaps, ref);
        }

        /** 跟踪过，但本窗口没有任何台账记录（不能借用窗口外的日期）。 */
        public static Ledger missing() {
            return missing(null);
        }

        public static Ledger missing(String ref) {
            return new Ledger(false, true, List.of(), List.of(), Set.of(), List.of(), ref);
        }

        /** 从未纳入采集跟踪（NOT_TRACKED）：台账里根本没有它的预期记录。 */
        public static Ledger notTracked(String ref) {
            return new Ledger(false, false, List.of(), List.of(), Set.of(), List.of(), ref);
        }
    }
}
