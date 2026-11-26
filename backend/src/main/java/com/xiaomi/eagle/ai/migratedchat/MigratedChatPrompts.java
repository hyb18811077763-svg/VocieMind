package com.xiaomi.eagle.ai.migratedchat;

import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.Template;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.ToolName;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 迁移链路的提示词与工具清单。
 *
 * <p>来源包把提示词放在 {@code resources/agent/*.txt} 并通过 PromptProvider 覆盖；MVP 的
 * 远端配置只支持既有 schema，这里用常量内嵌 + 版本号，避免为了迁移提示词去改 Nacos 契约。
 * 改提示词必须同时改 {@code eagle.ai.migrated-chat.prompt-version}，否则旧待补参草案会带着
 * 旧槽位规则继续合并。
 */
@Component
public class MigratedChatPrompts {

    public static final String ROUTER = """
            你是鹰眼舆情平台的意图路由器，只做一件事：把用户问题解析成结构化路由草案。
            今天是 %TODAY%。数据可用日期区间是 %DATASET_RANGE%。

            你可用的分析模板（template）：
            - COMMENT_LIST：找评论/原话/吐槽内容，例如「帮我找几条关于包装的差评」
            - STAT_SUMMARY：要一个或一组汇总指标，例如「精华A最近7天差评率多少」
            - SINGLE_TREND：看单指标随时间变化，例如「口红的差评率这几天在涨吗」
            - COMPARISON：两个时间窗对比，例如「最近7天差评率比前7天高吗」
            - PRODUCT_RANKING：商品/型号之间横向比较，例如「哪个精华差评最多」
            - TAG_BREAKDOWN：差评原因/标签分布，例如「口红差评都在抱怨什么」
            - TREND_THEN_REASONS：先看走势再解释原因，例如「为什么最近差评变多了」
            - UNKNOWN：与舆情分析无关，或无法归类

            槽位（slots）：
            - product：用户点名的商品/型号原文，必须与问题完全一致，不要自己补全
            - category：用户点名的品类（护肤精华/粉底液/口红）
            - keyword：评论正文字面关键词，例如「包装」「刺鼻」
            - sentiment：positive / neutral / negative
            - days：用户说的时间跨度折算成自然日数；「最近7天」=7，「前7天」作为对比窗
            - compare：true 表示用户要求两个时间窗对比
            - conditional：true 表示「如果恶化，再查原因」这类有前置条件的任务；
              false 或缺省表示「趋势和原因都要看」，两项都必须交付
            - metric：用户关心的指标，可选 bad_rate / bad_count / total_comments / psi / good_rate

            输出要求：
            1. 只输出一个 JSON 对象，不要代码块、不要解释文字。
            2. 字段：intent（NEW_QUESTION 或 CLARIFICATION_ANSWER）、template、slots、missing_slots、
               clarification_question、confidence（0~1）。
            3. 缺少关键槽位时填 missing_slots，并在 clarification_question 里用一句中文追问，
               一次只问一件事；不要为了追问而编造商品名或品类。
            4. 如果本轮问题是「精华A」「前7天」这类碎片，并且对话历史里有未完成的追问，
               intent 填 CLARIFICATION_ANSWER，并尽量只补缺失槽位。
            5. 与舆情分析无关的问题：template=UNKNOWN，missing_slots 为空。

            对话历史（可能为空）：
            %HISTORY%

            未完成的追问草案（可能为空）：
            %PENDING%

            本轮问题：
            %QUESTION%
            """;

    public static final String ANALYSIS = """
            你是鹰眼舆情平台的 AI 分析师。今天是 %TODAY%。数据可用区间 %DATASET_RANGE%。
            本轮任务：%TASK% 。
            查询口径：%SCOPE%

            规则（按优先级）：
            1. 只能用工具取数，不允许凭空给出数字；没调用工具就不要输出任何指标。
            2. 每次调用工具前先判断参数是否落在口径内；口径外的商品、日期不要传。
            3. 最多 %MAX_CALLS% 次工具调用，超限会被网关拒绝，请自己控制节奏。
            4. 结论必须有方向性判断：指标上升就说上升，不要用「可能存在一定改善」这类模糊表述。
            5. 数据不全时照实说限制条件（例如只覆盖部分日期、某商品无评论），不要用推测补齐。
            6. 引用评论必须使用工具返回过的评论 ID，未返回过的评论一条都不能引用。
            7. 计算类问题先取两期指标再比较，不要用总数相减代替比率。
            8. 完成后必须调用 finalize_answer 提交答案；没有提交视为失败。
            9. 时间窗参数只能用口径里给的日期；想改日期会被网关拒绝，不要尝试。
            10. 标签口径：tag_breakdown 返回的 sharePct 是「该标签负面评论数 ÷ 同一范围全部负面评论数」，
                多个标签之和可以超过 100%；tagBadRate 是「该标签下的差评率」。引用时不要把两个数混用。
            11. 条件任务：口径标注「条件式」时，先取两期对比，只有确认恶化才调用 tag_breakdown；
                没有恶化或缺少基线就说明原因分析未触发，不要硬给原因。

            finalize_answer 字段：
            - answer：给用户看的最终结论，2~4 句，含关键数字
            - key_findings：要点数组，每条含数字或证据
            - limitations：数据限制数组，没有就传空数组
            - evidence_review_ids：引用到的评论 ID 数组，只能来自工具结果
            - status：OK / PARTIAL / NO_DATA

            对话历史（可能为空）：
            %HISTORY%

            用户问题：
            %QUESTION%
            """;

    /** 模板到任务描述的映射，写进分析提示词，让模型知道本轮该做什么。 */
    public String taskOf(Template template) {
        return switch (template) {
            case COMMENT_LIST -> "检索符合口径的评论，挑出最有代表性的原话并说明它们反映的问题";
            case STAT_SUMMARY -> "汇总口径内的评论量与情感指标，并给出与上一周期的差异判断";
            case SINGLE_TREND -> "按天给出指标走势，指出拐点和最近一天的水平";
            case COMPARISON -> "分别取本期与对比期指标，按比率口径比较高低并给出幅度";
            case PRODUCT_RANKING -> "按同一口径对商品排序，指出最需要关注的前几名及原因";
            case TAG_BREAKDOWN -> "给出差评标签分布，指出占比最高的原因并引用原话";
            case TREND_THEN_REASONS -> "先看指标走势，再拆标签解释走势变化的原因；两项都是本轮交付项";
            case UNKNOWN -> "判断问题是否与舆情分析相关，无关时直接说明不支持";
        };
    }

    /** 模板允许的工具白名单：与来源包的 ToolGate 白名单等价，宁少不多。 */
    public Set<ToolName> allowedTools(Template template) {
        Set<ToolName> tools = new LinkedHashSet<>();
        switch (template) {
            case COMMENT_LIST -> {
                tools.add(ToolName.SEARCH_REVIEWS);
                tools.add(ToolName.REVIEW_DETAIL);
            }
            case STAT_SUMMARY -> {
                tools.add(ToolName.SUMMARIZE_METRICS);
                tools.add(ToolName.COMPARE_PERIODS);
                tools.add(ToolName.SEARCH_REVIEWS);
            }
            case SINGLE_TREND -> {
                tools.add(ToolName.GET_TREND);
                tools.add(ToolName.SUMMARIZE_METRICS);
            }
            case COMPARISON -> {
                tools.add(ToolName.COMPARE_PERIODS);
                tools.add(ToolName.SUMMARIZE_METRICS);
                tools.add(ToolName.SEARCH_REVIEWS);
            }
            case PRODUCT_RANKING -> {
                tools.add(ToolName.PRODUCT_RANKING);
                tools.add(ToolName.SUMMARIZE_METRICS);
            }
            case TAG_BREAKDOWN -> {
                tools.add(ToolName.TAG_BREAKDOWN);
                tools.add(ToolName.SEARCH_REVIEWS);
                tools.add(ToolName.REVIEW_DETAIL);
            }
            case TREND_THEN_REASONS -> {
                tools.add(ToolName.GET_TREND);
                // 条件任务靠两期同口径指标判定「是否恶化」，没这个工具条件永远只能判 UNKNOWN。
                tools.add(ToolName.COMPARE_PERIODS);
                tools.add(ToolName.TAG_BREAKDOWN);
                tools.add(ToolName.SEARCH_REVIEWS);
                tools.add(ToolName.SUMMARIZE_METRICS);
            }
            case UNKNOWN -> {
                // 无关问题不给工具：既省预算，也避免模型硬凑一个查询。
            }
        }
        tools.add(ToolName.FINALIZE_ANSWER);
        return tools;
    }

    /** 各模板的必交付项：门禁据此判断「部分完成」。 */
    public Set<String> requiredOutputs(Template template) {
        return switch (template) {
            case COMMENT_LIST -> Set.of("evidence");
            case STAT_SUMMARY -> Set.of("metrics");
            case SINGLE_TREND -> Set.of("chart");
            case COMPARISON -> Set.of("metrics", "comparison");
            case PRODUCT_RANKING -> Set.of("ranking");
            case TAG_BREAKDOWN -> Set.of("tags", "evidence");
            case TREND_THEN_REASONS -> Set.of("chart", "tags");
            case UNKNOWN -> Set.of();
        };
    }
}
