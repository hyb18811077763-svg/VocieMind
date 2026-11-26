package com.xiaomi.eagle.ai.v2;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * G4 门：依次校验 结构 → 任务覆盖 → 口径 → 证据 → 条件结论。
 *
 * <p>为什么顺序不能变：结构不成立就没有「回答」可谈；任务没覆盖时再核对数字只会
 * 把「答非所问」包装成「数字正确」；口径不一致的数字比没有数字更危险。
 *
 * <p>数字核对只针对「指标声明」（百分比、千分位计数），不拿年份/天数/日期做严格比对，
 * 否则正常解释句会被误判。模型显式声明的 citedNumbers 一律全量核对。
 */
public class AnswerGate {

    private static final Pattern PERCENT = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*%");
    private static final Pattern THOUSANDS = Pattern.compile("\\d{1,3}(?:,\\d{3})+");
    private static final Pattern PLAIN_DECLARED = Pattern.compile("^\\d+(?:\\.\\d+)?$");

    /** 需要证据支撑的任务：差评原因/预警跟进必须能点到原文。 */
    private static final Set<String> EVIDENCE_TASKS = Set.of("NEGATIVE_REASON", "ALERT_FOLLOW");

    /**
     * 装配器标记「契约给不出这个值」的前缀。命中它就判 MISSING：
     * 写 0 会让「算不出来」被读成「确实是 0」，比不给值更危险。
     */
    public static final String CONTRACT_MISSING = "契约缺失：";

    /**
     * 情感分布与 C/T 对账不通过的前缀（{@code POSITIVE+NEUTRAL+NEGATIVE != C} 或
     * {@code C+UNCONFIRMED != T}）。命中就降级：这批分桶和分母不是同一份数据，
     * 三项分布任何一个都可能错。
     */
    public static final String CONSISTENCY_FAILED = "metric-contract:CONSISTENCY_FAILED";

    /**
     * 旧引擎自报的数字与 L6 同范围口径冲突（典型：引擎按别的窗口算成 0 条，L6 同一范围是 8 条）。
     * 命中就整段正文按可信事实重建：解释文本必须以验收过的事实为输入，
     * 否则回答里会同时出现「8 条」和「0 条评论」两句自相矛盾的话。
     */
    public static final String ENGINE_SCOPE_STALE = "引擎正文与 L6 口径不一致：已按 L6 事实重建";

    public AiV2Models.GateReport check(AiV2Models.PinnedRoute route, AiV2Models.TrustedFacts facts,
                                       AiV2Models.NarrativeDraft draft) {
        List<String> checks = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        AiV2Models.NarrativeDraft narrative = draft == null ? AiV2Models.NarrativeDraft.of("", "unknown") : draft;

        // 1. 结构：必须有正文；短回答至少要有结论（长回答结论可以溶进正文）。
        if (narrative.blank()) {
            missing.add("缺少回答正文");
            checks.add("structure:FAIL(empty)");
        } else if (narrative.text().trim().length() < 8) {
            missing.add("回答正文过短");
            checks.add("structure:FAIL(short)");
        } else if (narrative.conclusion().isBlank() && narrative.text().trim().length() < 60) {
            missing.add("缺少结论");
            checks.add("structure:FAIL(no-conclusion)");
        } else {
            checks.add("structure:OK");
        }

        // 2. 任务覆盖：计划里要求的任务必须出现在可信事实与正文声明里。
        String task = route == null || route.intent() == null ? null : route.intent().task();
        if (task != null && facts != null && !"OVERVIEW".equals(task) && !facts.taskIds().contains(task)) {
            missing.add("任务未覆盖：" + task);
            checks.add("coverage:FAIL(" + task + ")");
        } else if (draft != null && !draft.taskIds().isEmpty() && facts != null
                && !facts.taskIds().containsAll(draft.taskIds())) {
            missing.add("回答声明了未执行的任务");
            checks.add("coverage:FAIL(declared)");
        } else {
            checks.add("coverage:OK");
        }

        // 3. 口径：版本必须与 G2 冻结的一致；声明的数字必须来自可信集合。
        //    没有冻结的 QueryContext 时不允许静默跳过：口径没校验，就等于这份数字没有出处，
        //    必须记 UNVERIFIED 并点名缺项（内核据此 degraded=true，不把旧引擎数当可信值交付）。
        if (route != null && route.pinnedContext()) {
            if (facts == null || !route.metricContractVersion().equals(facts.metricContractVersion())) {
                missing.add("指标口径版本不一致");
                checks.add("metric-contract:FAIL(version)");
            } else {
                checks.add("metric-contract:OK(" + facts.metricContractVersion() + ")");
            }
        } else if (route != null) {
            missing.add("无可信范围：未冻结 L6 QueryContext，指标口径未校验");
            checks.add("metric-contract:UNVERIFIED(no-query-context)");
        } else {
            missing.add("无可信范围：缺少范围解析结果，指标口径未校验");
            checks.add("metric-contract:UNVERIFIED(no-scope)");
        }
        // 契约缺项（T/C/N 算不出来、比率不可计算…）一律判 MISSING：不能拿 0 或旧引擎数字补位
        List<String> contractMissing = new ArrayList<>();
        if (facts != null) {
            for (String item : facts.missingData()) {
                if (item != null && item.startsWith(CONTRACT_MISSING)) {
                    contractMissing.add(item);
                }
            }
        }
        if (!contractMissing.isEmpty()) {
            missing.addAll(contractMissing);
            checks.add("metric-contract:MISSING(" + contractMissing.size() + ")");
        }
        // 情感分布不变量失败（POSITIVE+NEUTRAL+NEGATIVE != C 或 C+UNCONFIRMED != T）同样判 MISSING：
        // 分布和分母对不上，说明这批分桶不是同一份数据，任何一项都不能当可信值交付
        List<String> consistencyFailed = new ArrayList<>();
        if (facts != null) {
            for (String item : facts.missingData()) {
                if (item != null && item.startsWith(CONSISTENCY_FAILED)) {
                    consistencyFailed.add(item);
                }
            }
        }
        if (!consistencyFailed.isEmpty()) {
            missing.addAll(consistencyFailed);
            checks.add(CONSISTENCY_FAILED + "(" + consistencyFailed.size() + ")");
        }
        Set<String> allowed = facts == null ? Set.of() : facts.allowedNumbers();
        List<String> unknownClaims = unknownClaims(narrative, allowed);
        if (!unknownClaims.isEmpty()) {
            missing.add("以下数字未在统计结果中找到：" + String.join("/", unknownClaims));
            checks.add("numbers:FAIL(" + unknownClaims.size() + ")");
        } else {
            checks.add("numbers:OK");
        }

        // 4. 证据：原因类任务没有证据就不能下结论。
        if (task != null && EVIDENCE_TASKS.contains(task.toUpperCase(Locale.ROOT))
                && (facts == null || facts.evidenceIds().isEmpty())) {
            missing.add("缺少可核对证据");
            checks.add("evidence:FAIL(empty)");
        } else {
            checks.add("evidence:OK");
        }

        // 5. 条件结论：有 T002 判定时，正文声明必须与判定一致；UNDETERMINED 必须明说。
        AiV2Models.ConditionalOutcome conditional = facts == null ? null
                : facts.conditional(AiV2Models.ConditionalOutcome.RULE_T002);
        if (conditional == null) {
            checks.add("condition:SKIP");
        } else if (narrative.conditionClaim() != null
                && !conditional.verdict().equalsIgnoreCase(narrative.conditionClaim())) {
            missing.add("条件结论与策略判定不一致（" + conditional.verdict() + "）");
            checks.add("condition:FAIL(mismatch)");
        } else if (narrative.conditionClaim() == null
                && AiV2Models.ConditionalOutcome.UNDETERMINED.equals(conditional.verdict())) {
            missing.add("条件结论无法判定，正文未说明");
            checks.add("condition:FAIL(undetermined-silent)");
        } else {
            checks.add("condition:OK(" + conditional.verdict() + ")");
        }

        return missing.isEmpty() ? AiV2Models.GateReport.pass(checks)
                : AiV2Models.GateReport.fail(missing, checks);
    }

    /**
     * 用统计结果纠正正文（不增加模型调用）：把可信指标、证据数、条件结论追加成更正段，
     * 并清掉模型自己声明的未核对数字，避免二次校验仍然失败。
     */
    public AiV2Models.NarrativeDraft correct(AiV2Models.TrustedFacts facts,
                                             AiV2Models.NarrativeDraft draft) {
        StringBuilder text = new StringBuilder(draft == null ? "" : draft.text().trim());
        if (text.length() > 0) {
            text.append("\n\n");
        }
        text.append("【按统计结果更正】");
        if (facts != null) {
            for (Map.Entry<String, Object> entry : facts.metrics().entrySet()) {
                text.append("\n- ").append(entry.getKey()).append("：").append(stringify(entry.getValue()));
            }
            text.append("\n- 可核对证据：").append(facts.evidenceIds().size()).append(" 条");
            AiV2Models.ConditionalOutcome conditional =
                    facts.conditional(AiV2Models.ConditionalOutcome.RULE_T002);
            if (conditional != null) {
                text.append("\n- 条件结论（T002）：").append(conditional.verdict())
                        .append("（").append(conditional.reason()).append("）");
            }
        }
        Set<String> cited = new LinkedHashSet<>((draft == null ? Set.<String>of() : draft.citedNumbers()));
        cited.retainAll(facts == null ? Set.of() : facts.allowedNumbers());
        return new AiV2Models.NarrativeDraft(text.toString(),
                draft == null ? "" : draft.conclusion(),
                draft == null ? "corrected" : draft.provider(),
                cited, draft == null ? Set.of() : draft.taskIds(),
                draft == null ? null : draft.conditionClaim(),
                draft == null ? List.of() : draft.actions());
    }

    /**
     * 用可信事实重建整段正文（不拼接旧正文）：旧正文里的日期、条数、结论都来自别的窗口，
     * 保留任何一句都可能与 L6 数字矛盾。这里只写 L6 契约能证明的字段。
     */
    public static AiV2Models.NarrativeDraft rebuild(AiV2Models.TrustedFacts facts) {
        StringBuilder text = new StringBuilder("【按 L6 同范围口径重算】");
        if (facts != null) {
            Map<String, Object> metrics = facts.metrics();
            Object total = metrics.get("T");
            Object positive = metrics.get("POSITIVE");
            Object negative = metrics.get("NEGATIVE");
            Object psi = metrics.get("psi");
            if (total != null) {
                text.append("\n- 评论总数：").append(stringify(total)).append(" 条");
            }
            if (positive != null && negative != null) {
                text.append("\n- 正向：").append(stringify(positive)).append(" 条；负向：")
                        .append(stringify(negative)).append(" 条");
            }
            if (psi != null) {
                text.append("\n- PSI：").append(stringify(psi)).append("%");
            }
            text.append("\n- 可核对证据：").append(facts.evidenceIds().size()).append(" 条");
        }
        text.append("\n旧引擎正文与本次冻结范围不一致，已整体替换为统计口径结论。");
        return new AiV2Models.NarrativeDraft(text.toString(), "", "corrected",
                facts == null ? Set.of() : facts.allowedNumbers(), Set.of(), null, List.of());
    }

    /** 正文里的指标声明：百分比与千分位数字；声明列表（citedNumbers）全量参与核对。 */
    public static List<String> unknownClaims(AiV2Models.NarrativeDraft draft, Set<String> allowed) {
        if (draft == null) {
            return List.of();
        }
        LinkedHashSet<String> claims = new LinkedHashSet<>();
        Matcher percent = PERCENT.matcher(draft.text());
        while (percent.find()) {
            claims.add(normalizeNumber(percent.group(1)));
        }
        Matcher thousands = THOUSANDS.matcher(draft.text());
        while (thousands.find()) {
            claims.add(normalizeNumber(thousands.group()));
        }
        for (String cited : draft.citedNumbers()) {
            if (cited != null && PLAIN_DECLARED.matcher(cited.trim()).matches()) {
                claims.add(normalizeNumber(cited.trim()));
            }
        }
        if (allowed == null || allowed.isEmpty()) {
            // 没有任何可信数字：允许纯文字回答，但显式声明数字仍算无依据。
            return new ArrayList<>(draft.citedNumbers());
        }
        List<String> unknown = new ArrayList<>();
        for (String claim : claims) {
            if (!allowed.contains(claim) && !allowed.contains(claim + "%")) {
                unknown.add(claim);
            }
        }
        return unknown;
    }

    public static String normalizeNumber(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.replace(",", "").replace("%", "").trim();
        try {
            double parsed = Double.parseDouble(value);
            if (parsed == Math.rint(parsed) && Math.abs(parsed) < 1_000_000_000d) {
                return String.valueOf((long) parsed);
            }
            return String.valueOf(parsed);
        } catch (NumberFormatException e) {
            return value;
        }
    }

    /** 可信数字集合：调用方把所有允许出现的数字放进来（已 normalize）。 */
    public static Set<String> allowedOf(Object... values) {
        Set<String> allowed = new LinkedHashSet<>();
        for (Object value : values) {
            if (value == null) {
                continue;
            }
            if (value instanceof Number number) {
                allowed.add(normalizeNumber(String.valueOf(number)));
            } else if (value instanceof Iterable<?> iterable) {
                for (Object item : iterable) {
                    if (item != null) {
                        allowed.add(normalizeNumber(String.valueOf(item)));
                    }
                }
            } else {
                allowed.add(normalizeNumber(String.valueOf(value)));
            }
        }
        return allowed;
    }

    private static String stringify(Object value) {
        if (value == null) {
            return "无";
        }
        if (value instanceof Map<?, ?> map) {
            List<String> parts = new ArrayList<>();
            map.forEach((k, v) -> parts.add(k + "=" + v));
            return String.join(", ", parts);
        }
        return String.valueOf(value);
    }
}
