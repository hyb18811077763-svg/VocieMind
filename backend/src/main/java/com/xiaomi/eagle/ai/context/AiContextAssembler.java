package com.xiaomi.eagle.ai.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaomi.eagle.entity.AiConversationMessage;
import com.xiaomi.eagle.repository.AiConversationMessageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 会话上下文组装：滚动摘要 + 有界近期原文 + 当前请求/待补字段/授权边界。
 *
 * <p>与执行期压缩分工：
 * <ul>
 *   <li>这里负责「进入提示词之前」的确定性裁剪，摘要落库，重启后仍可复用；</li>
 *   <li>{@code HarnessRuntimeFactory} 的 compaction 负责原生 Harness 执行中的上下文压缩；</li>
 *   <li>指标值、证据 ID、授权与预算始终保存在结构化状态里，不依赖摘要文本。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiContextAssembler {

    private final AiConversationMessageRepository messageRepository;
    private final AiConversationSummaryRepository summaryRepository;
    private final AiContextProperties properties;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 组装提示词历史。
     *
     * @param conversationId 会话 ID
     * @param question       当前问题（必须原样保留）
     * @param pending        待补字段说明，可为空
     * @param authBoundary   已授权数据集/商品/时间窗说明，可为空
     * @param charBudget     本次上下文可用字符预算，<=0 时用配置默认值
     */
    public String assemble(String conversationId, String question, String pending, String authBoundary,
                           int charBudget) {
        int budget = charBudget > 0 ? charBudget : properties.getContextCharBudget();
        StringBuilder fixed = new StringBuilder();
        if (authBoundary != null && !authBoundary.isBlank()) {
            fixed.append("[授权边界] ").append(authBoundary.trim()).append('\n');
        }
        if (pending != null && !pending.isBlank()) {
            fixed.append("[待补字段] ").append(pending.trim()).append('\n');
        }
        fixed.append("[当前请求] ").append(question == null ? "" : question.trim()).append('\n');
        int fixedBudget = Math.min(properties.getFixedSectionCharBudget(), Math.max(400, budget / 3));
        String fixedText = clip(fixed.toString(), fixedBudget);

        String summaryText = "";
        if (properties.isSummaryEnabled() && conversationId != null) {
            summaryText = summaryRepository.findById(conversationId)
                    .map(AiConversationSummaryEntity::getSummaryText)
                    .orElse("");
        }
        int summaryBudget = Math.min(properties.getSummaryMaxChars(), Math.max(0, (budget - fixedText.length()) / 4));
        String summarySection = summaryText == null || summaryText.isBlank() ? ""
                : "[历史摘要 v" + summaryRepository.findById(conversationId)
                        .map(AiConversationSummaryEntity::getSummaryVersion).orElse(1L) + "] "
                + clip(summaryText, summaryBudget) + "\n";

        int recentBudget = Math.max(600, budget - fixedText.length() - summarySection.length());
        String recentSection = recentContext(conversationId, recentBudget);
        return (summarySection + recentSection + fixedText).trim();
    }

    /**
     * 成功收尾后推进摘要：只压缩「最近原文窗口之外」的消息，版本条件写入。
     * 摘要失败只记录日志并保留旧摘要，下一次请求仍能用旧摘要 + 有界原文回答。
     */
    @Transactional
    public void refreshSummary(String conversationId) {
        if (!properties.isSummaryEnabled() || !properties.isSummaryWriteEnabled()
                || conversationId == null || conversationId.isBlank()) {
            return;
        }
        try {
            int limit = Math.max(properties.getRecentMessageLimit() + properties.getSummaryTriggerMessages(),
                    properties.getSummarySourceMessages());
            List<AiConversationMessage> rows = new ArrayList<>(
                    messageRepository.findByConversationIdOrderByCreatedAtDescIdDesc(
                            conversationId, PageRequest.of(0, limit)));
            Collections.reverse(rows);
            if (rows.size() <= properties.getSummaryTriggerMessages()) {
                return;
            }
            int cutoff = rows.size() - Math.max(2, properties.getRecentMessageLimit());
            if (cutoff <= 0) {
                return;
            }
            List<AiConversationMessage> source = rows.subList(0, cutoff);
            String previous = summaryRepository.findById(conversationId)
                    .map(AiConversationSummaryEntity::getSummaryText).orElse("");
            String summarized = summarize(previous, source);
            if (summarized.isBlank()) {
                return;
            }
            String covered = source.get(source.size() - 1).getId();
            advance(conversationId, covered, summarized, source.size());
        } catch (RuntimeException e) {
            log.warn("ai.context summary skipped conversation={} reason={}", conversationId, e.getMessage());
        }
    }

    private void advance(String conversationId, String coveredMessageId, String summaryText, int reviewed) {
        for (int attempt = 0; attempt < 2; attempt++) {
            AiConversationSummaryEntity existing = summaryRepository.findById(conversationId).orElse(null);
            Instant now = Instant.now();
            if (existing == null) {
                AiConversationSummaryEntity created = new AiConversationSummaryEntity();
                created.setConversationId(conversationId);
                created.setCoveredMessageId(coveredMessageId);
                created.setSummaryText(summaryText);
                created.setSummaryVersion(1L);
                created.setReviewedMessages(reviewed);
                created.setUpdatedAt(now);
                try {
                    summaryRepository.saveAndFlush(created);
                    return;
                } catch (RuntimeException race) {
                    // 另一个请求先插入：重读后走版本条件更新。
                    continue;
                }
            }
            long expected = existing.getSummaryVersion();
            int updated = summaryRepository.updateIfVersion(conversationId, expected, expected + 1,
                    coveredMessageId, summaryText, reviewed, now);
            if (updated > 0) {
                return;
            }
        }
        log.info("ai.context summary concurrent update lost conversation={} covered={}", conversationId, coveredMessageId);
    }

    private String recentContext(String conversationId, int charBudget) {
        if (conversationId == null || conversationId.isBlank() || charBudget <= 0) {
            return "";
        }
        List<AiConversationMessage> rows = new ArrayList<>(
                messageRepository.findByConversationIdOrderByCreatedAtDescIdDesc(
                        conversationId, PageRequest.of(0, Math.max(1, properties.getRecentMessageLimit()))));
        if (rows.isEmpty()) {
            return "";
        }
        Collections.reverse(rows);
        List<String> lines = new ArrayList<>();
        int used = 0;
        // 从最近一条向前装预算：越新的对话越重要。
        for (int i = rows.size() - 1; i >= 0; i--) {
            AiConversationMessage m = rows.get(i);
            String line = roleLabel(m.getRole()) + ": " + messageText(m.getContentJson());
            if (line.isBlank()) {
                continue;
            }
            if (used + line.length() > charBudget && !lines.isEmpty()) {
                break;
            }
            lines.add(clip(line, Math.max(200, charBudget / 2)));
            used += lines.get(lines.size() - 1).length();
        }
        if (lines.isEmpty()) {
            return "";
        }
        Collections.reverse(lines);
        return "[最近原文]\n" + String.join("\n", lines) + "\n";
    }

    private String summarize(String previous, List<AiConversationMessage> source) {
        StringBuilder sb = new StringBuilder();
        if (previous != null && !previous.isBlank()) {
            sb.append(clip(previous, Math.max(200, properties.getSummaryMaxChars() / 2))).append('\n');
        }
        int remaining = Math.max(200, properties.getSummaryMaxChars() - sb.length());
        List<String> bullets = new ArrayList<>();
        for (AiConversationMessage m : source) {
            String text = messageText(m.getContentJson());
            if (text.isBlank()) {
                continue;
            }
            String bullet = "- " + roleLabel(m.getRole()) + "：" + clip(text.replaceAll("\\s+", " ").trim(), 180);
            if (remaining - bullet.length() < 0) {
                break;
            }
            bullets.add(bullet);
            remaining -= bullet.length();
        }
        sb.append(String.join("\n", bullets));
        return sb.toString().trim();
    }

    private String messageText(String contentJson) {
        if (contentJson == null || contentJson.isBlank()) {
            return "";
        }
        try {
            JsonNode node = objectMapper.readTree(contentJson);
            String text = node.path("text").asText("").trim();
            if (!text.isBlank()) {
                return text;
            }
            String nested = node.path("answer").path("answer").asText("").trim();
            if (!nested.isBlank()) {
                return nested;
            }
            return node.path("answer").path("summary").asText("").trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static String roleLabel(String role) {
        return "USER".equalsIgnoreCase(role) ? "用户" : "助手";
    }

    private static String clip(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, Math.max(0, max));
    }
}
