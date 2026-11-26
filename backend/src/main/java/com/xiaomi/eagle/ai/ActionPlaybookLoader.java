package com.xiaomi.eagle.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 启动时加载并校验规则库。
 *
 * <p>为什么要在启动就校验：规则库是动作白名单的来源，YAML 写错（缺标签、重复 actionId、
 * 部门名不在名单里）时如果放过，模型会拿到一份残规则，回答里就可能出现规则库外的动作。
 * 所以默认 {@code strict=true} 直接让应用起不来；本地只想先看看板时可以设
 * {@code EAGLE_AI_PLAYBOOK_STRICT=false}，此时规则库标记为不可用，工具与规则链路都会
 * 明确说「暂无法给出规则化建议」，而不是让模型自由发挥。
 */
@Component
@Slf4j
public class ActionPlaybookLoader implements InitializingBean {

    private static final List<String> LAYERS = List.of("immediate", "short_term", "watch");
    private static final List<String> PRIORITIES = List.of("P0", "P1", "P2");
    private static final String SNAPSHOT = "demo/beauty/维度快照.json";
    private static final int TITLE_MAX = 20;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${eagle.ai.playbook.location:classpath:ai/action-playbook.yml}")
    private String location;

    @Value("${eagle.ai.playbook.strict:true}")
    private boolean strict;

    private ActionPlaybook playbook;
    /** tagName → 映射：统计接口只给标签名（FocusPoint.tagName），不给 taxonomy id。 */
    private Map<String, ActionPlaybook.TagMapping> byName = Map.of();
    /** tagName → taxonomy id：工具出参要带 tagId，但统计接口只给名字。 */
    private Map<String, String> idByName = Map.of();
    private Map<String, ActionPlaybook.Category> categoryById = Map.of();
    private String error;

    @Override
    public void afterPropertiesSet() {
        try {
            load();
        } catch (RuntimeException e) {
            error = e.getMessage();
            if (strict) {
                throw e;
            }
            log.error("ai.playbook disabled: {}", e.getMessage());
            playbook = null;
        }
    }

    private void load() {
        ActionPlaybook parsed;
        try (InputStream in = new ClassPathResource(stripPrefix(location)).getInputStream()) {
            parsed = new Yaml().loadAs(in, ActionPlaybook.class);
        } catch (Exception e) {
            throw new IllegalStateException("规则库 " + location + " 无法解析：" + e.getMessage(), e);
        }
        if (parsed == null) {
            throw new IllegalStateException("规则库 " + location + " 为空");
        }
        List<String> problems = validate(parsed);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("规则库校验失败：" + String.join("；", problems));
        }

        Map<String, ActionPlaybook.TagMapping> names = new HashMap<>();
        Map<String, String> ids = new HashMap<>();
        parsed.getTagMapping().forEach((id, mapping) -> {
            if (mapping.getName() != null) {
                names.put(mapping.getName(), mapping);
                ids.put(mapping.getName(), id);
            }
        });
        Map<String, ActionPlaybook.Category> categories = new LinkedHashMap<>();
        for (ActionPlaybook.Category category : parsed.getCategories()) {
            categories.put(category.getId(), category);
        }
        this.playbook = parsed;
        this.byName = Map.copyOf(names);
        this.idByName = Map.copyOf(ids);
        this.categoryById = Map.copyOf(categories);
        this.error = null;
        log.info("ai.playbook loaded version={} tags={} actions={}",
                parsed.getVersion(), parsed.getTagMapping().size(),
                parsed.getCategories().stream().mapToInt(c -> c.getActions().size()).sum());
    }

    /** 校验清单与实施文档 §4.1 一一对应，失败信息要能直接定位到 YAML 的哪个键。 */
    List<String> validate(ActionPlaybook book) {
        List<String> problems = new ArrayList<>();
        if (book.getThresholds() == null) {
            problems.add("缺少 thresholds");
        }
        if (book.getLimits() == null || book.getLimits().getMaxPerLayer() <= 0 || book.getLimits().getMaxTotal() <= 0) {
            problems.add("limits.maxPerLayer / maxTotal 必须为正数");
        }
        if (book.getDepartments() == null || book.getDepartments().isEmpty()) {
            problems.add("缺少 departments");
        }
        for (String layer : LAYERS) {
            if (book.getLayers() == null || !book.getLayers().containsKey(layer)) {
                problems.add("缺少层定义 " + layer);
            }
        }

        Map<String, String> snapshot = snapshotTags();
        if (snapshot.isEmpty()) {
            problems.add("读取 " + SNAPSHOT + " 失败，无法核对标签映射");
        } else {
            Set<String> mapped = book.getTagMapping() == null ? Set.of() : book.getTagMapping().keySet();
            for (String id : snapshot.keySet()) {
                if (!mapped.contains(id)) {
                    problems.add("标签映射缺少 " + id);
                }
            }
            for (String id : mapped) {
                if (!snapshot.containsKey(id)) {
                    problems.add("标签映射含维度快照里没有的 id " + id);
                }
            }
            if (book.getTagMapping() != null) {
                book.getTagMapping().forEach((id, mapping) -> {
                    String expected = snapshot.get(id);
                    if (expected != null && mapping.getName() != null && !expected.equals(mapping.getName())) {
                        problems.add("标签名与快照不一致 " + id + "：" + mapping.getName() + " != " + expected);
                    }
                    if (mapping.isActionable()
                            && (!Integer.valueOf(4).equals(mapping.getLevel())
                            || !"NEGATIVE".equalsIgnoreCase(String.valueOf(mapping.getPolarity())))) {
                        problems.add("只有四级负向标签可配动作：" + id);
                    }
                });
            }
        }

        Set<String> actionIds = new HashSet<>();
        Set<String> categoryIds = new HashSet<>();
        boolean skuLevel = false;
        if (book.getCategories() != null) {
            for (ActionPlaybook.Category category : book.getCategories()) {
                if (category.getId() == null || !categoryIds.add(category.getId())) {
                    problems.add("问题大类 id 为空或重复：" + category.getId());
                }
                if ("sku-level".equals(category.getId())) {
                    skuLevel = true;
                }
                for (ActionPlaybook.Action action : category.getActions()) {
                    String id = action.getActionId();
                    if (id == null || id.isBlank() || !actionIds.add(id)) {
                        problems.add("actionId 为空或重复：" + id);
                    }
                    if (!LAYERS.contains(action.getLayer())) {
                        problems.add(id + " 的 layer 非法：" + action.getLayer());
                    }
                    if (action.getPriority() == null
                            || !PRIORITIES.contains(action.getPriority().toUpperCase(Locale.ROOT))) {
                        problems.add(id + " 的 priority 非法：" + action.getPriority());
                    }
                    if (book.getDepartments() != null && !book.getDepartments().contains(action.getOwner())) {
                        problems.add(id + " 的 owner 不在部门名单：" + action.getOwner());
                    }
                    if (action.getTitle() == null || action.getTitle().isBlank()
                            || action.getTitle().length() > TITLE_MAX) {
                        problems.add(id + " 的 title 缺失或超过 " + TITLE_MAX + " 字");
                    }
                    if (isBlank(action.getText()) || isBlank(action.getWatchMetric())
                            || isBlank(action.getExpectedEffect())) {
                        problems.add(id + " 缺少 text / watchMetric / expectedEffect");
                    }
                    if (category.isSafety() && "immediate".equals(action.getLayer())
                            && !"P0".equalsIgnoreCase(action.getPriority())) {
                        problems.add(id + " 属于安全类立即处理，priority 必须是 P0");
                    }
                }
            }
        }
        if (book.getTagMapping() != null) {
            book.getTagMapping().forEach((id, mapping) -> {
                if (mapping.getCategoryId() != null && !mapping.getCategoryId().isBlank()
                        && !categoryIds.contains(mapping.getCategoryId())) {
                    problems.add(id + " 的 categoryId 不存在：" + mapping.getCategoryId());
                }
            });
        }
        if (!skuLevel) {
            problems.add("缺少 sku-level 商品级跟进大类");
        } else if (actionIds.stream().noneMatch("sku-watch-badrate-3d"::equals)) {
            problems.add("sku-level 缺少 sku-watch-badrate-3d");
        }
        return problems;
    }

    /** 维度快照的 tags[].id → name，只用于启动校验，不进数据库。 */
    private Map<String, String> snapshotTags() {
        Map<String, String> tags = new LinkedHashMap<>();
        try (InputStream in = new ClassPathResource(SNAPSHOT).getInputStream()) {
            JsonNode root = objectMapper.readTree(in);
            for (JsonNode tag : root.path("tags")) {
                String id = tag.path("id").asText(null);
                if (id != null && !id.isBlank()) {
                    tags.put(id, tag.path("name").asText(""));
                }
            }
        } catch (Exception e) {
            log.warn("ai.playbook snapshot read failed: {}", e.getMessage());
        }
        return tags;
    }

    private static String stripPrefix(String location) {
        String value = location == null ? "" : location.trim();
        return value.startsWith("classpath:") ? value.substring("classpath:".length()) : value;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    public ActionPlaybook get() {
        return playbook;
    }

    public boolean isReady() {
        return playbook != null;
    }

    public String error() {
        return error;
    }

    public Map<String, ActionPlaybook.TagMapping> byName() {
        return byName;
    }

    public ActionPlaybook.TagMapping mappingOf(String key) {
        if (key == null) {
            return null;
        }
        ActionPlaybook.TagMapping byId = playbook == null ? null : playbook.getTagMapping().get(key);
        return byId != null ? byId : byName.get(key);
    }

    /** 按标签名反查 taxonomy id；未映射的标签返回 null，调用方自己决定跳过。 */
    public String idOf(String tagName) {
        return tagName == null ? null : idByName.get(tagName);
    }

    public ActionPlaybook.Category category(String id) {
        return categoryById.get(id);
    }

    public List<ActionPlaybook.Category> categories() {
        return playbook == null ? List.of() : playbook.getCategories();
    }
}
