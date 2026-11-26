package com.xiaomi.eagle.ai;

import com.xiaomi.eagle.ai.agentscope.AnswerDraft;
import com.xiaomi.eagle.ai.agentscope.EvidenceBundle;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模型草稿校验器：把「模型写了什么」变成「Java 能否用本轮证据复现」。
 *
 * <p>核心思想是逐句校验，而不是整轮放行：每个业务句子必须挂到本轮真实 evidenceId，
 * 商品主体、日期范围、风险等级、动作 id 都要能被证据覆盖；任何一条不能复现，
 * 整条草稿作废并交给规则兜底。这里宁可拒绝，也不猜模型想引用哪条证据。
 *
 * <p>职责边界：只做校验与占位符渲染，不访问数据库、不发 HTTP、不改业务统计。
 */
@Component
public class AiOutputValidator {

    /** 占位符：{{e1:/today/badRate}}。 */
    private static final Pattern PLACEHOLDER =
            Pattern.compile("\\{\\{\\s*(e[0-9]+)\\s*:\\s*([^{}]+?)\\s*}}");
    private static final Pattern ISO_DATE =
            Pattern.compile("(?<!\\d)(\\d{4}-\\d{2}-\\d{2})(?!\\d)");
    /** 安全类关键词：出现即要求所引证据里真的有这个标签或原话。 */
    private static final List<String> SAFETY_TERMS = List.of("过敏", "刺痛", "泛红", "红肿", "瘙痒");
    private static final Map<String, Integer> RISK_ORDER = Map.of("low", 1, "medium", 2, "high", 3);

    /** 校验数据合同：商品目录、本轮证据可用日期、风险下限。 */
    public record ValidationScope(Map<String, String> productAliases,
                                  Set<String> allowedDates,
                                  String minimumRisk) {

        public ValidationScope {
            productAliases = productAliases == null ? Map.of() : Map.copyOf(productAliases);
            allowedDates = allowedDates == null ? Set.of() : Set.copyOf(allowedDates);
        }

        public static ValidationScope empty() {
            return new ValidationScope(Map.of(), Set.of(), null);
        }

        public static ValidationScope of(Map<String, String> aliases, Set<String> dates, String minimumRisk) {
            return new ValidationScope(aliases, dates, minimumRisk);
        }
    }

    /** 校验结果：不合格时带 reasonCode，合格时带渲染后的四段文本。 */
    public record ValidationResult(boolean valid, String reasonCode, Rendered rendered) {
        public static ValidationResult invalid(String code) {
            return new ValidationResult(false, code, null);
        }
    }

    /** 渲染后的草稿：所有占位符已替换成证据里的真实数字。 */
    public record Rendered(String status, String intent, String riskLevel, String conclusion,
                           List<String> evidence, String impact, List<String> causes,
                           List<String> actionIds) {
    }

    /**
     * 生产入口：必须传 scope。scope 由调用方按 Java 商品目录与本轮事实生成，
     * 不能用空 scope 绕过商品/日期校验。
     */
    public ValidationResult validate(AnswerDraft draft, EvidenceBundle bundle,
                                     ValidationScope scope, Set<String> allowedActionIds) {
        if (draft == null) {
            return ValidationResult.invalid("INVALID_DRAFT");
        }
        String status = upper(draft.getStatus());
        if ("UNSUPPORTED".equals(status)) {
            return new ValidationResult(true, "OK", new Rendered(status, draft.getIntent(), null,
                    text(draft.getConclusion()), List.of(), null, List.of(), List.of()));
        }
        if (!"OK".equals(status) && !"NO_DATA".equals(status)) {
            return ValidationResult.invalid("STATUS_INVALID");
        }
        ValidationScope effective = scope == null ? ValidationScope.empty() : scope;

        String conclusion = text(draft.getConclusion());
        if (conclusion.isEmpty()) {
            return ValidationResult.invalid("EMPTY_CONCLUSION");
        }
        if (draft.getEvidence() == null || draft.getEvidence().isEmpty()) {
            return ValidationResult.invalid("EMPTY_EVIDENCE");
        }
        String impact = text(draft.getImpact());
        if (impact.isEmpty()) {
            return ValidationResult.invalid("EMPTY_IMPACT");
        }
        String riskLevel = lower(draft.getRiskLevel());
        if (riskLevel == null || !RISK_ORDER.containsKey(riskLevel)) {
            return ValidationResult.invalid("INVALID_RISK");
        }
        if (!riskAllowed(riskLevel, effective.minimumRisk())) {
            return ValidationResult.invalid("RISK_DOWNGRADE");
        }
        if (allowedActionIds == null) {
            allowedActionIds = Set.of();
        }
        for (String id : draft.getActionIds() == null ? List.<String>of() : draft.getActionIds()) {
            if (id != null && !id.isBlank() && !allowedActionIds.contains(id)) {
                return ValidationResult.invalid("UNKNOWN_ACTION");
            }
        }

        State state = new State(bundle, effective);
        List<String> evidence = new ArrayList<>();
        for (AnswerDraft.Claim claim : draft.getEvidence()) {
            String reason = state.render(claim, true);
            if (reason != null) {
                return ValidationResult.invalid(reason);
            }
            if (!state.lastText.isEmpty()) {
                evidence.add(state.lastText);
            }
        }
        if (evidence.isEmpty()) {
            return ValidationResult.invalid("EMPTY_EVIDENCE");
        }
        if (state.render(draft.getConclusion(), true) != null) {
            return ValidationResult.invalid(state.reason);
        }
        String renderedConclusion = state.lastText;
        if (state.render(draft.getImpact(), true) != null) {
            return ValidationResult.invalid(state.reason);
        }
        String renderedImpact = state.lastText;
        List<String> causes = new ArrayList<>();
        for (AnswerDraft.Claim claim : draft.getCauses() == null ? List.<AnswerDraft.Claim>of() : draft.getCauses()) {
            if (state.render(claim, true) != null) {
                return ValidationResult.invalid(state.reason);
            }
            if (!state.lastText.isEmpty()) {
                causes.add(state.lastText);
            }
        }
        return new ValidationResult(true, "OK", new Rendered(status, draft.getIntent(), riskLevel,
                renderedConclusion, evidence, renderedImpact, causes,
                draft.getActionIds() == null ? List.of() : draft.getActionIds()));
    }

    /**
     * 路由入口的严格校验：在原有校验之外，要求 Claim 的 taskIds 都属于本次任务单，
     * 并汇总「每个任务被哪些证据支撑」，交给覆盖核对判断 COMPLETED/PARTIAL。
     *
     * <p>刻意不在这里因为「某任务没 Claim」就整条拒绝：那样会把部分完成伪装成失败，
     * 用户就看不到已经查到的有效事实了。未知 taskId 则必须拒绝——那说明模型在编任务。
     */
    public RoutedValidation validateRouted(AnswerDraft draft, EvidenceBundle bundle,
                                           ValidationScope scope, Set<String> allowedActionIds,
                                           java.util.List<String> requiredTaskIds) {
        ValidationResult base = validate(draft, bundle, scope, allowedActionIds);
        java.util.Map<String, java.util.List<String>> taskEvidence = new java.util.LinkedHashMap<>();
        java.util.Set<String> required = requiredTaskIds == null ? java.util.Set.of()
                : java.util.Set.copyOf(requiredTaskIds);
        if (draft != null) {
            for (java.util.List<AnswerDraft.Claim> group : java.util.List.of(
                    java.util.List.of(draft.getConclusion() == null ? new AnswerDraft.Claim()
                            : draft.getConclusion()),
                    draft.getEvidence() == null ? java.util.List.<AnswerDraft.Claim>of() : draft.getEvidence(),
                    java.util.List.of(draft.getImpact() == null ? new AnswerDraft.Claim() : draft.getImpact()),
                    draft.getCauses() == null ? java.util.List.<AnswerDraft.Claim>of() : draft.getCauses())) {
                for (AnswerDraft.Claim claim : group) {
                    if (claim == null || claim.getTaskIds() == null) {
                        continue;
                    }
                    for (String taskId : claim.getTaskIds()) {
                        if (taskId == null || taskId.isBlank()) {
                            continue;
                        }
                        if (!required.isEmpty() && !required.contains(taskId)) {
                            return new RoutedValidation(ValidationResult.invalid("CLAIM_TASK_UNKNOWN"),
                                    java.util.Map.of());
                        }
                        if (claim.getEvidenceIds() != null) {
                            taskEvidence.computeIfAbsent(taskId, k -> new java.util.ArrayList<>())
                                    .addAll(claim.getEvidenceIds());
                        }
                    }
                }
            }
            // 去重但保留顺序，便于前端稳定展示。
            taskEvidence.replaceAll((k, v) -> v.stream().distinct().toList());
        }
        return new RoutedValidation(base, java.util.Map.copyOf(taskEvidence));
    }

    /** 路由校验结果：原校验结论 + 任务到证据的映射（未知任务已在内部判失败）。 */
    public record RoutedValidation(ValidationResult result,
                                   java.util.Map<String, java.util.List<String>> taskEvidence) {
    }

    /** 校验过程状态：避免每条 claim 都重复传参，也便于统一 reasonCode。 */
    private static final class State {
        private final EvidenceBundle bundle;
        private final ValidationScope scope;
        private String reason;
        private String lastText = "";

        private State(EvidenceBundle bundle, ValidationScope scope) {
            this.bundle = bundle == null ? new EvidenceBundle() : bundle;
            this.scope = scope;
        }

        /** 校验并渲染一条 claim；返回 null 表示通过，否则返回 reasonCode。 */
        private String render(AnswerDraft.Claim claim, boolean requireLink) {
            reason = null;
            lastText = "";
            if (claim == null) {
                reason = "INVALID_DRAFT";
                return reason;
            }
            String raw = text(claim);
            if (raw.isEmpty()) {
                reason = "EMPTY_CLAIM";
                return reason;
            }
            Set<String> refs = new LinkedHashSet<>();
            if (claim.getEvidenceIds() != null) {
                for (String id : claim.getEvidenceIds()) {
                    if (id != null && !id.isBlank()) {
                        refs.add(id.trim());
                    }
                }
            }
            List<String[]> placeholders = new ArrayList<>();
            Matcher m = PLACEHOLDER.matcher(raw);
            while (m.find()) {
                placeholders.add(new String[]{m.group(1), m.group(2)});
                refs.add(m.group(1));
            }
            if (claim.getMetricRefs() != null) {
                for (AnswerDraft.MetricRef ref : claim.getMetricRefs()) {
                    if (ref != null && ref.getEvidenceId() != null && ref.getPath() != null) {
                        refs.add(ref.getEvidenceId());
                        placeholders.add(new String[]{ref.getEvidenceId(), ref.getPath()});
                    }
                }
            }
            // 占位符之外不允许出现任何数字：日期另行校验，模型自写的数字一律视为编造。
            String residual = ISO_DATE.matcher(raw).replaceAll(" ");
            residual = PLACEHOLDER.matcher(residual).replaceAll(" ");
            if (residual.matches("(?s).*\\d.*")) {
                reason = "FABRICATED_NUMBER";
                return reason;
            }
            if (refs.isEmpty()) {
                // 无引用的纯文字句子不能作为业务结论进入答案。
                reason = requireLink ? "NO_EVIDENCE_LINK" : "OK";
                return requireLink ? reason : null;
            }
            List<EvidenceBundle.EvidenceItem> referenced = new ArrayList<>();
            for (String id : refs) {
                EvidenceBundle.EvidenceItem item = bundle.byId(id);
                if (item == null) {
                    reason = "UNKNOWN_EVIDENCE";
                    return reason;
                }
                referenced.add(item);
            }
            // 指标路径必须精确可解析；不再按「同名后缀唯一」猜路径。
            for (String[] ph : placeholders) {
                EvidenceBundle.EvidenceItem item = bundle.byId(ph[0]);
                if (item == null) {
                    reason = "UNKNOWN_EVIDENCE";
                    return reason;
                }
                if (EvidenceBundle.resolve(item.data(), ph[1]) == null) {
                    reason = "UNKNOWN_METRIC";
                    return reason;
                }
            }
            Set<String> evidenceSkus = new LinkedHashSet<>();
            Set<String> evidenceDates = new LinkedHashSet<>(scope.allowedDates());
            for (EvidenceBundle.EvidenceItem item : referenced) {
                evidenceSkus.addAll(skusOf(item));
                evidenceDates.addAll(datesOf(item));
            }
            Set<String> subjects = subjects(raw, claim.getSubjectSku());
            if (!subjects.isEmpty()) {
                if (evidenceSkus.isEmpty()) {
                    // 点名商品但证据里没有任何商品主体（例如只有全盘总览）→ 无法证明，拒绝。
                    reason = "SKU_MISMATCH";
                    return reason;
                }
                for (String subject : subjects) {
                    if (!evidenceSkus.contains(subject)) {
                        reason = "SKU_MISMATCH";
                        return reason;
                    }
                }
            }
            Set<String> claimDates = datesIn(raw);
            if (!claimDates.isEmpty()) {
                for (String d : claimDates) {
                    if (!evidenceDates.contains(d)) {
                        reason = "DATE_MISMATCH";
                        return reason;
                    }
                }
            }
            if (!rangeCovered(claim, evidenceDates)) {
                reason = "DATE_MISMATCH";
                return reason;
            }
            String safety = safetyIssue(raw, referenced);
            if (safety != null) {
                reason = safety;
                return reason;
            }
            lastText = renderText(raw, placeholders, bundle);
            return null;
        }

        private boolean rangeCovered(AnswerDraft.Claim claim, Set<String> evidenceDates) {
            if (claim.getStartDate() == null && claim.getEndDate() == null) {
                return true;
            }
            LocalDate start = parse(claim.getStartDate());
            LocalDate end = parse(claim.getEndDate());
            if (start == null && end == null) {
                return false;
            }
            LocalDate from = start == null ? end : start;
            LocalDate to = end == null ? start : end;
            if (from.isAfter(to)) {
                return false;
            }
            if (evidenceDates.isEmpty()) {
                return false;
            }
            // 证据日期必须覆盖 claim 范围：范围内每一天都要有证据日期与之一致或包含。
            for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
                boolean hit = false;
                for (String token : evidenceDates) {
                    if (token.equals(d.toString()) || token.startsWith(d.toString())) {
                        hit = true;
                        break;
                    }
                }
                if (!hit) {
                    return false;
                }
            }
            return true;
        }

        /** 句子点名了哪些商品；subjectSku 单独给定时也要一起校验。 */
        private Set<String> subjects(String raw, String subjectSku) {
            Set<String> found = new LinkedHashSet<>();
            if (subjectSku != null && !subjectSku.isBlank()) {
                found.add(canonical(subjectSku));
            }
            String lower = raw;
            List<Map.Entry<String, String>> aliases = new ArrayList<>(scope.productAliases().entrySet());
            aliases.sort(Comparator.comparingInt((Map.Entry<String, String> e) -> e.getKey().length()).reversed());
            Set<String> consumed = new LinkedHashSet<>();
            for (Map.Entry<String, String> e : aliases) {
                String alias = e.getKey();
                if (alias.length() < 2 || consumed.contains(e.getValue())) {
                    continue;
                }
                if (lower.contains(alias)) {
                    found.add(e.getValue());
                    consumed.add(e.getValue());
                }
            }
            return found;
        }

        private String canonical(String sku) {
            String canonical = scope.productAliases().get(sku);
            return canonical == null ? sku : canonical;
        }

        private Set<String> datesIn(String raw) {
            Set<String> dates = new TreeSet<>();
            Matcher m = ISO_DATE.matcher(raw);
            while (m.find()) {
                dates.add(m.group(1));
            }
            return dates;
        }

        /** 安全类描述必须能在所引证据的标签/原话里找到同一个词。 */
        private String safetyIssue(String raw, List<EvidenceBundle.EvidenceItem> referenced) {
            StringBuilder evidenceText = new StringBuilder();
            for (EvidenceBundle.EvidenceItem item : referenced) {
                evidenceText.append(item.data().toString());
            }
            String ev = evidenceText.toString();
            for (String term : SAFETY_TERMS) {
                if (raw.contains(term) && !ev.contains(term)) {
                    return "UNSUPPORTED_CLAIM";
                }
            }
            return null;
        }
    }

    /** 从一条证据里提取商品规范名：scope.sku、data.sku，以及 rows/items 里的 sku。 */
    private static Set<String> skusOf(EvidenceBundle.EvidenceItem item) {
        Set<String> skus = new LinkedHashSet<>();
        Object scopeSku = item.scope().get("sku");
        if (scopeSku instanceof String s && !s.isBlank()) {
            skus.add(s);
        }
        collectSkus(item.data(), skus, 0);
        return skus;
    }

    private static void collectSkus(Object node, Set<String> out, int depth) {
        if (depth > 4 || node == null) {
            return;
        }
        if (node instanceof Map<?, ?> map) {
            Object sku = map.get("sku");
            if (sku instanceof String s && !s.isBlank()) {
                out.add(s);
            }
            for (Object v : map.values()) {
                if (v instanceof Map<?, ?> || v instanceof List<?>) {
                    collectSkus(v, out, depth + 1);
                }
            }
        } else if (node instanceof List<?> list) {
            for (Object v : list) {
                if (v instanceof Map<?, ?> || v instanceof List<?>) {
                    collectSkus(v, out, depth + 1);
                }
            }
        }
    }

    /** 收集证据里的全部日期原值（字符串日期、日期区间）。 */
    private static Set<String> datesOf(EvidenceBundle.EvidenceItem item) {
        Set<String> dates = new TreeSet<>();
        collectDates(item.scope(), dates);
        collectDates(item.data(), dates);
        return dates;
    }

    private static void collectDates(Object node, Set<String> out) {
        String text = node == null ? "" : node.toString();
        Matcher m = ISO_DATE.matcher(text);
        while (m.find()) {
            out.add(m.group(1));
        }
    }

    /** 占位符渲染：只替换解析得到的值，渲染后文本里不应再有 {{ }}。 */
    private static String renderText(String raw, List<String[]> placeholders, EvidenceBundle bundle) {
        String text = raw;
        for (String[] ph : placeholders) {
            EvidenceBundle.EvidenceItem item = bundle.byId(ph[0]);
            Object value = item == null ? null : EvidenceBundle.resolve(item.data(), ph[1]);
            if (value == null) {
                continue;
            }
            Pattern p = Pattern.compile("\\{\\{\\s*" + Pattern.quote(ph[0]) + "\\s*:\\s*"
                    + Pattern.quote(ph[1]) + "\\s*}}");
            text = p.matcher(text).replaceAll(Matcher.quoteReplacement(format(value)));
        }
        return text.trim();
    }

    private static String format(Object value) {
        if (value instanceof Number n) {
            double d = n.doubleValue();
            if (d == Math.rint(d) && Math.abs(d) < 1e15) {
                return String.valueOf((long) d);
            }
            return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
        }
        return String.valueOf(value);
    }

    private static boolean riskAllowed(String risk, String minimum) {
        if (minimum == null || minimum.isBlank()) {
            return true;
        }
        Integer have = RISK_ORDER.get(risk);
        Integer floor = RISK_ORDER.get(minimum.toLowerCase(Locale.ROOT));
        return have == null || floor == null || have >= floor;
    }

    private static String text(AnswerDraft.Claim claim) {
        return claim == null || claim.getText() == null ? "" : claim.getText().trim();
    }

    private static String upper(String s) {
        return s == null || s.isBlank() ? null : s.trim().toUpperCase(Locale.ROOT);
    }

    private static String lower(String s) {
        return s == null || s.isBlank() ? null : s.trim().toLowerCase(Locale.ROOT);
    }

    private static LocalDate parse(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(s.trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** 计算日期区间的天数，供测试与调用方生成结论时使用（不参与校验放行）。 */
    public static long days(LocalDate start, LocalDate end) {
        return start == null || end == null ? 0 : ChronoUnit.DAYS.between(start, end) + 1;
    }
}
