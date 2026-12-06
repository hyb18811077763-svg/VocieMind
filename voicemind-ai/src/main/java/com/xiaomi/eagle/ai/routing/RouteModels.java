package com.xiaomi.eagle.ai.routing;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 路由层全部不可变数据合同：模型候选（RouteDraft）→ Java 校验（RoutePlan）→ 覆盖核对。
 *
 * <p>为什么单独一个文件：这些类型是「模型能说什么」与「Java 允许执行什么」之间的唯一边界。
 * record + List.copyOf 保证模型输出被复制后不会再被别处改写；本包不依赖 HTTP、JPA 实体或 Spring，
 * 便于离线单测直接构造。
 *
 * <p>RouteDraft 只表示候选，任何字段都不等于可执行；只有 {@link RoutePlan} 才可能携带可执行范围，
 * 且必须由 {@code RoutePlanValidator} 生成。
 */
public final class RouteModels {

    private RouteModels() {
    }

    /** 路由结论：可执行 / 需澄清 / 不支持（能力或越界）。 */
    public enum Decision {
        READY, NEEDS_CLARIFICATION, UNSUPPORTED
    }

    /**
     * 七类原有分析需求。任务到只读工具的映射固定在 Java，模型不能改。
     */
    public enum TaskType {
        OVERVIEW("get_overview", "总览"),
        SKU_STATUS("get_sku_status", "单品状态"),
        TREND("get_trend", "趋势"),
        NEGATIVE_REASON("get_negative_reasons", "差评原因"),
        ALERT_FOLLOW("get_alerts", "预警跟进"),
        RANKING("get_sku_ranking", "商品排行"),
        ACTION_ADVICE("get_action_playbook", "行动建议");

        private final String tool;
        private final String label;

        TaskType(String tool, String label) {
            this.tool = tool;
            this.label = label;
        }

        public String tool() {
            return tool;
        }

        public String label() {
            return label;
        }

        /** 只有单品任务必须指定商品；其余任务允许品类/全盘。 */
        public boolean requiresSku() {
            return this == SKU_STATUS;
        }

        /** 反向映射：工具名 → 任务；未注册工具返回 null，由调用方拒绝。 */
        public static TaskType ofTool(String tool) {
            for (TaskType type : values()) {
                if (type.tool.equals(tool)) {
                    return type;
                }
            }
            return null;
        }
    }

    public enum ScopeKind {
        SKU, CATEGORY, ALL, UNRESOLVED
    }

    public enum TimeKind {
        DEFAULT, TODAY, YESTERDAY, LAST_7_DAYS, THIS_WEEK, EXPLICIT
    }

    /** 待补字段：追问原因由 Java 按这些枚举生成，不原样输出模型自由文本。 */
    public enum MissingField {
        SKU, SCOPE, DATE, TASK
    }

    public enum RouteSource {
        MODEL, RULE, RULE_FALLBACK
    }

    public enum Coverage {
        COMPLETE, PARTIAL, NONE
    }

    public enum TaskState {
        COMPLETED, NOT_COMPLETED
    }

    /** 日期候选：kind=EXPLICIT 时必须两端都有 ISO 日期（单日两端相同）。 */
    public record TimeSpec(TimeKind kind, String startDate, String endDate) {
    }

    /** 模型候选任务单：不做实体解析，只引用输入目录里的名字或原句。 */
    public record RouteDraft(Decision decision, List<TaskType> tasks, ScopeKind scopeKind, String skuRef,
                             String categoryRef, TimeSpec time, List<MissingField> missingFields,
                             String clarificationQuestion) {

        public RouteDraft {
            tasks = tasks == null ? List.of() : List.copyOf(tasks);
            missingFields = missingFields == null ? List.of() : List.copyOf(missingFields);
            scopeKind = scopeKind == null ? ScopeKind.UNRESOLVED : scopeKind;
            time = time == null ? new TimeSpec(TimeKind.DEFAULT, null, null) : time;
        }
    }

    /** 已校验范围：日期为真实 LocalDate，商品/品类为目录规范名。 */
    public record Scope(ScopeKind scopeKind, Long productId, String canonicalSku, String categoryId,
                        String canonicalCategory, LocalDate startDate, LocalDate endDate, String dateBasis) {

        public static Scope unresolved() {
            return new Scope(ScopeKind.UNRESOLVED, null, null, null, null, null, null, null);
        }

        /** 范围指纹：工具参数规范化与证据范围比对都用它，避免各写一套判断。 */
        public String fingerprint() {
            return scopeKind + "|" + (canonicalSku == null ? "" : canonicalSku) + "|"
                    + (canonicalCategory == null ? "" : canonicalCategory) + "|"
                    + startDate + "|" + endDate;
        }
    }

    public record RouteTask(String id, TaskType type) {
    }

    /**
     * 校验后的执行计划。除 READY 外不携带可执行范围语义：调用方必须按 decision 分支，
     * 不能凭 tasks 自行执行。
     */
    public record RoutePlan(String routerVersion, Decision decision, List<RouteTask> tasks, Scope scope,
                            List<MissingField> missingFields, String reasonCode,
                            String clarificationQuestion, RouteSource routeSource, int requestedTaskCount) {

        public RoutePlan {
            tasks = tasks == null ? List.of() : List.copyOf(tasks);
            missingFields = missingFields == null ? List.of() : List.copyOf(missingFields);
            scope = scope == null ? Scope.unresolved() : scope;
            decision = decision == null ? Decision.NEEDS_CLARIFICATION : decision;
            routeSource = routeSource == null ? RouteSource.RULE : routeSource;
        }

        public boolean ready() {
            return decision == Decision.READY;
        }

        /** 主意图取任务单首任务，不再从第一个工具反推。 */
        public TaskType primaryType() {
            return tasks.isEmpty() ? null : tasks.get(0).type();
        }

        public List<TaskType> types() {
            return tasks.stream().map(RouteTask::type).toList();
        }

        public boolean has(TaskType type) {
            return types().contains(type);
        }
    }

    /** 单个任务的覆盖结论：只有「证据 + 草稿都覆盖」才算 COMPLETED。 */
    public record TaskCoverage(String id, TaskType type, TaskState state, List<String> evidenceIds) {

        public TaskCoverage {
            evidenceIds = evidenceIds == null ? List.of() : List.copyOf(evidenceIds);
        }
    }

    public record RouteCoverage(Coverage coverage, List<TaskCoverage> tasks) {

        public RouteCoverage {
            tasks = tasks == null ? List.of() : List.copyOf(tasks);
            coverage = coverage == null ? Coverage.NONE : coverage;
        }

        /** 未完成的任务（含“查到了但没被回答覆盖”的任务），用于 PARTIAL 文案。 */
        public List<TaskCoverage> incomplete() {
            return tasks.stream().filter(t -> t.state() == TaskState.NOT_COMPLETED).toList();
        }
    }

    /** 商品目录条目：只给模型看规范名/别名，不给它数据库 id 之外的东西。 */
    public record ProductRef(Long productId, String skuName, String category, List<String> aliases) {

        public ProductRef {
            aliases = aliases == null ? List.of() : List.copyOf(aliases);
        }
    }

    /**
     * 待澄清计划：持久化在 answer_json 里，仅保存业务信息（任务/范围/待补字段/版本），
     * 不含模型推理、提示词或凭据。
     */
    public record PendingRoute(String requestId, String routerVersion, String datasetVersion,
                               String createdAt, RoutePlan plan) {
    }

    /**
     * 路由输入：本轮问题 + 可信目录/日期 + 会话继承范围。
     *
     * <p>客户端 context 进来的商品/日期只作为「页面上下文」，必须经过目录校验；
     * 已授权范围也不会因为上一轮问了商品就被污染成全盘或反之。
     */
    public record RouteInput(String text, LocalDate basisDate, String basisDateSource,
                             LocalDate datasetStart, LocalDate datasetEnd, LocalDate datasetDefaultDate,
                             List<ProductRef> products, List<String> categories,
                             PendingRoute pending, String pageSku) {

        public RouteInput {
            products = products == null ? List.of() : List.copyOf(products);
            categories = categories == null ? List.of() : List.copyOf(categories);
        }

        public RouteInput withPending(PendingRoute next) {
            return new RouteInput(text, basisDate, basisDateSource, datasetStart, datasetEnd,
                    datasetDefaultDate, products, categories, next, pageSku);
        }
    }

    /**
     * 对外 route 对象（NlResponse.route / SSE answer.route）。
     * scope 用 Map 是为了和前端 JSON 稳定对齐；构造只能来自 Java 校验结果。
     */
    public record RouteView(String routerVersion, String decision, String source, Map<String, Object> scope,
                            List<Map<String, Object>> tasks, String coverage, String clarificationQuestion,
                            List<String> missingFields, String reasonCode) {
    }
}
