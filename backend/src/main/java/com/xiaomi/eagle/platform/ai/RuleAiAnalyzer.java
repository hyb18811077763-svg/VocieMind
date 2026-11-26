package com.xiaomi.eagle.platform.ai;

import com.xiaomi.eagle.ai.agentscope.AiRunContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 纯 Java 规则兜底：不调用任何模型，用 facts 里的数字拼出可读说明。
 *
 * <p>为什么必须有它：模型没配 key、超时、校验失败时演示不能挂；
 * 而且兜底不能再回头请求模型一次，否则预算和费用都会翻倍。
 */
@Slf4j
@Component
public class RuleAiAnalyzer implements AiAnalyzerPort {

    @Override
    public String provider() {
        return "rule";
    }

    @Override
    public boolean ready() {
        return true;
    }

    /** 兼容入口：纯规则不调用模型，但仍保留显式方法，避免端口出现默认实现。 */
    public AnalyzeResponse analyze(AnalyzeRequest request) {
        return analyze(request, null);
    }

    @Override
    public AnalyzeResponse analyze(AnalyzeRequest request, AiRunContext context) {
        if (context != null && context.requestRemainingMillis() <= 0) {
            // 已超时/已取消：纯规则也不再产出新结论，避免超预算后继续算。
            return AnalyzeResponse.builder().provider("rule").status("UNAVAILABLE")
                    .error("请求已超出预算").build();
        }
        Map<String, Object> facts = request == null ? null : request.getFacts();
        if (facts == null || facts.isEmpty()) {
            return AnalyzeResponse.builder().provider("rule").status("NO_DATA")
                    .error("没有可用 facts").build();
        }
        Map<String, Object> today = map(facts.get("today"));
        Map<String, Object> priority = map(facts.get("prioritySku"));
        String sku = text(priority.get("sku"));
        String badRate = pct(priority.get("badRate"));
        long badCount = number(priority.get("badCount"));
        long total = number(priority.get("total"));
        String overallBadRate = pct(today.get("badRate"));
        long alerts = number(facts.get("alertCount"));

        String conclusion;
        if (sku != null) {
            conclusion = "优先跟进 " + sku + "：当日 " + total + " 条评论里差评 " + badCount
                    + " 条，差评率 " + badRate + "%，高于全盘 " + overallBadRate + "%。";
        } else {
            conclusion = "当日共 " + number(today.get("totalComments")) + " 条评论，差评率 "
                    + overallBadRate + "%，未出现样本达标的单品。";
        }

        List<String> evidence = new ArrayList<>();
        String change = joinChange(facts.get("change"));
        if (change != null) {
            evidence.add(change);
        }
        if (alerts > 0) {
            evidence.add("当日覆盖 " + alerts + " 条预警，具体状态以预警列表为准，已解决的不要当成待办。");
        }
        if (evidence.isEmpty()) {
            evidence.add("当前窗口数字来自统计接口，建议结合趋势和原话核对。");
        }

        String impact = sku == null
                ? "样本不足时不建议下结论，先看全盘趋势和原话。"
                : "如果只盯全盘平均，容易被其他商品拉平；建议先核对 " + sku + " 的原话与标签分布。";

        return AnalyzeResponse.builder()
                .provider("rule")
                .status("OK")
                .headline(conclusion)
                .conclusion(conclusion)
                .points(evidence)
                .evidence(evidence)
                .causes(List.of())
                .impact(impact)
                .riskLevel(riskLevel(priority, today))
                .disclaimer("规则兜底：模型不可用时仅陈述接口数字，不含生成式推断。")
                .build();
    }

    private String joinChange(Object raw) {
        Map<String, Object> change = map(raw);
        if (change.isEmpty()) {
            return null;
        }
        Object text = change.get("summary");
        if (text != null && !String.valueOf(text).isBlank()) {
            return String.valueOf(text);
        }
        String cur = pct(change.get("badRate"));
        String prev = pct(change.get("previousBadRate"));
        if (cur != null && prev != null) {
            return "全盘差评率 " + cur + "%，前一日 " + prev + "%。";
        }
        return null;
    }

    private String riskLevel(Map<String, Object> priority, Map<String, Object> today) {
        double rate = Math.max(dec(priority.get("badRate")), dec(today.get("badRate")));
        if (rate >= 40) {
            return "high";
        }
        if (rate >= 25) {
            return "medium";
        }
        return "low";
    }

    private String pct(Object v) {
        if (!(v instanceof Number n)) {
            return null;
        }
        return String.format(java.util.Locale.ROOT, "%.2f", n.doubleValue());
    }

    private double dec(Object v) {
        return v instanceof Number n ? n.doubleValue() : 0d;
    }

    private long number(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }

    private String text(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }
}
