package com.xiaomi.eagle.ai.agentscope;

import com.fasterxml.jackson.annotation.JsonCreator;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 模型内部草稿，不原样返回前端。
 *
 * <p>为什么不让模型直接输出 NlResponse：那样模型可以自由写数字、编评论和动作。
 * 草稿只允许「结论 + 引用」，数字用占位符 {@code {{e1:/today/badRate}}}，
 * Java 校验后再渲染成最终文字。
 */
@Data
public class AnswerDraft {

    /** OK / NO_DATA / UNSUPPORTED */
    private String status;
    private String intent;
    /** high / medium / low；不能低于业务规则算出的等级。 */
    private String riskLevel;
    private Claim conclusion;
    private List<Claim> evidence = new ArrayList<>();
    private Claim impact;
    private List<Claim> causes = new ArrayList<>();
    /** 只能引用 action-playbook 本轮返回的动作 id。 */
    private List<String> actionIds = new ArrayList<>();

    @Data
    public static class Claim {
        public Claim() {
        }

        /** 模型有时把 claim 写成纯字符串；兼容成只有 text 的引用，仍要过校验。 */
        /**
         * 模型有时把 claim 写成纯字符串、有时写成 {text,evidenceIds,metricRefs} 对象，
         * 两种都接受；解析出来的内容仍然要过 AiOutputValidator。
         */
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public Claim(com.fasterxml.jackson.databind.JsonNode node) {
            if (node == null || node.isNull()) {
                return;
            }
            if (node.isTextual()) {
                this.text = node.asText();
                return;
            }
            this.text = node.path("text").asText(null);
            if (node.hasNonNull("subjectSku")) {
                this.subjectSku = node.path("subjectSku").asText(null);
            }
            if (node.hasNonNull("startDate")) {
                this.startDate = node.path("startDate").asText(null);
            }
            if (node.hasNonNull("endDate")) {
                this.endDate = node.path("endDate").asText(null);
            }
            node.path("evidenceIds").forEach(id -> this.evidenceIds.add(id.asText()));
            node.path("taskIds").forEach(id -> this.taskIds.add(id.asText()));
            node.path("metricRefs").forEach(ref -> {
                if (ref.isTextual()) {
                    int idx = ref.asText().indexOf(':');
                    if (idx > 0) {
                        this.metricRefs.add(new MetricRef(ref.asText().substring(0, idx),
                                ref.asText().substring(idx + 1)));
                    }
                } else if (ref.hasNonNull("evidenceId")) {
                    this.metricRefs.add(new MetricRef(ref.path("evidenceId").asText(),
                            ref.path("path").asText(null)));
                }
            });
        }

        /** 测试与内部构造用；正常反序列化走 Jackson。 */
        public Claim(String text, List<String> evidenceIds, List<MetricRef> metricRefs) {
            this.text = text;
            this.evidenceIds = evidenceIds == null ? new ArrayList<>() : new ArrayList<>(evidenceIds);
            this.metricRefs = metricRefs == null ? new ArrayList<>() : new ArrayList<>(metricRefs);
        }

        /** 中文结论句；数字必须写成占位符。 */
        private String text;
        /** 引用的证据 id，如 e1。 */
        private List<String> evidenceIds = new ArrayList<>();
        /** 精确指标引用；path 为 JSON Pointer。 */
        private List<MetricRef> metricRefs = new ArrayList<>();
        /** 该句主体商品规范名；null 表示全盘结论。 */
        private String subjectSku;
        /** 该句涉及的日期范围起点（含），用于校验证据覆盖。 */
        private String startDate;
        /** 该句涉及的日期范围终点（含）。 */
        private String endDate;
        /**
         * 该句覆盖的路由任务 id（如 t1/t2）。旧入口没有路由任务单时可缺省；
         * 新路由入口要求非空且必须是本次计划里的 id，Java 用它判断任务是否真的被回答。
         */
        private List<String> taskIds = new ArrayList<>();
    }

    @Data
    public static class MetricRef {
        private String evidenceId;
        private String path;

        public MetricRef() {
        }

        public MetricRef(String evidenceId, String path) {
            this.evidenceId = evidenceId;
            this.path = path;
        }
    }
}
