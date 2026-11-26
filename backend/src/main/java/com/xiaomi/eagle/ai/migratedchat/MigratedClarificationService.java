package com.xiaomi.eagle.ai.migratedchat;

import com.xiaomi.eagle.ai.conversation.AiConversationService;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.PendingDraft;
import com.xiaomi.eagle.ai.migratedchat.MigratedChatModels.RouteDraft;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 补参：把「还缺点什么」的问句和草案存进会话，下一轮合并。
 *
 * <p>来源包 {@code ClarificationService} 的等价实现，但不新建表：草案写在既有 ASSISTANT
 * 消息的 {@code answer.pendingRoute} 里（与路由链路共用同一个字段，靠 {@code kind} 区分）。
 * 这样历史记录、导出、删除会话都不需要改表结构。
 *
 * <p>作废条件写死在一条方法里：跨数据集、跨提示词版本、超时、超过补参轮数——四条任一命中
 * 就不复用，按新问题处理。宁可多问一次，也不拿过期范围回答新问题。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MigratedClarificationService {

    private final AiConversationService conversationService;
    private final MigratedChatProperties properties;

    /** 读取并校验待补参草案；任何一项不满足都返回空。 */
    public Optional<PendingDraft> pending(String conversationId) {
        Map<String, Object> raw = conversationService.pendingChatDraft(conversationId);
        if (raw == null || raw.isEmpty()) {
            return Optional.empty();
        }
        if (!PendingDraft.KIND.equals(String.valueOf(raw.get("kind")))) {
            return Optional.empty();
        }
        Object created = raw.get("createdAtMillis");
        long createdAt = created instanceof Number n ? n.longValue() : 0L;
        if (createdAt <= 0
                || Instant.now().toEpochMilli() - createdAt > Duration.ofSeconds(
                        properties.getPendingTtlSeconds()).toMillis()) {
            return Optional.empty();
        }
        if (!conversationService.datasetVersion().equals(String.valueOf(raw.get("datasetVersion")))) {
            return Optional.empty();
        }
        if (!properties.getPromptVersion().equals(String.valueOf(raw.get("promptVersion")))) {
            return Optional.empty();
        }
        int round = raw.get("round") instanceof Number n ? n.intValue() : 0;
        if (round >= properties.getMaxClarificationRounds()) {
            return Optional.empty();
        }
        RouteDraft draft = new RouteDraft(
                parseIntent(raw.get("intent")),
                parseTemplate(raw.get("template")),
                mapOf(raw.get("slots")),
                listOf(raw.get("missingSlots")),
                stringOf(raw.get("clarificationQuestion")),
                raw.get("confidence") instanceof Number c ? c.doubleValue() : 0.0d);
        return Optional.of(new PendingDraft(stringOf(raw.get("originalQuestion")), draft, round,
                String.valueOf(raw.get("datasetVersion")), String.valueOf(raw.get("promptVersion")),
                createdAt, PendingDraft.KIND));
    }

    /** 本轮追问要落库的草案：轮次在上一轮基础上 +1，原问题始终保持第一次的写法。 */
    public Map<String, Object> encode(RouteDraft draft, String question, PendingDraft previous) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("kind", PendingDraft.KIND);
        map.put("originalQuestion", previous == null || !StringUtils.hasText(previous.originalQuestion())
                ? question : previous.originalQuestion());
        map.put("round", previous == null ? 1 : previous.round() + 1);
        map.put("intent", draft.intent() == null ? MigratedChatModels.Intent.NEW_QUESTION.name()
                : draft.intent().name());
        map.put("template", draft.template() == null ? MigratedChatModels.Template.UNKNOWN.name()
                : draft.template().name());
        map.put("slots", draft.slots() == null ? Map.of() : draft.slots());
        map.put("missingSlots", draft.missingSlots() == null ? java.util.List.of() : draft.missingSlots());
        map.put("clarificationQuestion", draft.clarificationQuestion());
        map.put("confidence", draft.confidence());
        map.put("datasetVersion", conversationService.datasetVersion());
        map.put("promptVersion", properties.getPromptVersion());
        map.put("createdAtMillis", Instant.now().toEpochMilli());
        return map;
    }

    private MigratedChatModels.Intent parseIntent(Object raw) {
        try {
            return MigratedChatModels.Intent.valueOf(String.valueOf(raw));
        } catch (IllegalArgumentException e) {
            return MigratedChatModels.Intent.NEW_QUESTION;
        }
    }

    private MigratedChatModels.Template parseTemplate(Object raw) {
        try {
            return MigratedChatModels.Template.valueOf(String.valueOf(raw));
        } catch (IllegalArgumentException e) {
            return MigratedChatModels.Template.UNKNOWN;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> mapOf(Object raw) {
        return raw instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private java.util.List<String> listOf(Object raw) {
        if (raw instanceof java.util.List<?> list) {
            java.util.List<String> out = new java.util.ArrayList<>();
            for (Object item : list) {
                if (item != null) {
                    out.add(String.valueOf(item));
                }
            }
            return out;
        }
        return java.util.List.of();
    }

    private String stringOf(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }
}
