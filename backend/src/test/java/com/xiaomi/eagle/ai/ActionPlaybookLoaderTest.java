package com.xiaomi.eagle.ai;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 规则库启动校验：坏规则库不能带着跑。
 * 这里直接调 validate()，不启动 Spring，也能覆盖「缺文件 / strict=false」两条加载路径。
 */
class ActionPlaybookLoaderTest {

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private ActionPlaybookLoader loader(boolean strict) throws Exception {
        ActionPlaybookLoader loader = new ActionPlaybookLoader();
        set(loader, "location", "classpath:ai/action-playbook.yml");
        set(loader, "strict", strict);
        loader.afterPropertiesSet();
        return loader;
    }

    @Test
    void loadsSeventyFourTagsAndThirtyTwoActions() throws Exception {
        ActionPlaybookLoader loader = loader(true);
        assertTrue(loader.isReady());
        ActionPlaybook book = loader.get();
        assertNotNull(book);
        assertEquals(74, book.getTagMapping().size());
        assertEquals(32, book.getCategories().stream().mapToInt(c -> c.getActions().size()).sum());
        assertEquals(14, book.getTagMapping().values().stream().filter(ActionPlaybook.TagMapping::isActionable).count());
        // 只按标签名就能反查 taxonomy id（统计接口只给名字）
        assertEquals("beauty-demo-tag-tolerance-negative", loader.idOf("使用耐受负向"));
        assertEquals(1, loader.get().getThresholds().getSafetyMinCount());
        assertEquals(20, loader.get().getThresholds().getCategorySharePct(), 0.001);
    }

    @Test
    void duplicateActionIdIsRejected() {
        ActionPlaybookLoader validator = new ActionPlaybookLoader();
        ActionPlaybook book = validBook();
        book.getCategories().get(1).getActions().get(0)
                .setActionId(book.getCategories().get(0).getActions().get(0).getActionId());
        assertTrue(validator.validate(book).stream().anyMatch(item -> item.contains("actionId 为空或重复")));
    }

    @Test
    void positiveTagCannotBeActionable() {
        ActionPlaybookLoader validator = new ActionPlaybookLoader();
        ActionPlaybook book = validBook();
        book.getTagMapping().get("beauty-demo-tag-tolerance-positive").setActionable(true);
        assertTrue(validator.validate(book).stream().anyMatch(item -> item.contains("只有四级负向标签可配动作")));
    }

    @Test
    void ownerMustBeInDepartmentList() {
        ActionPlaybookLoader validator = new ActionPlaybookLoader();
        ActionPlaybook book = validBook();
        book.getCategories().get(0).getActions().get(0).setOwner("质检");
        assertTrue(validator.validate(book).stream().anyMatch(item -> item.contains("owner 不在部门名单")));
    }

    @Test
    void missingFileFailsFastWhenStrict() throws Exception {
        ActionPlaybookLoader loader = new ActionPlaybookLoader();
        set(loader, "location", "classpath:ai/not-exists.yml");
        set(loader, "strict", true);
        assertThrows(IllegalStateException.class, loader::afterPropertiesSet);
    }

    @Test
    void missingFileDegradesWhenNotStrict() throws Exception {
        ActionPlaybookLoader loader = new ActionPlaybookLoader();
        set(loader, "location", "classpath:ai/not-exists.yml");
        set(loader, "strict", false);
        loader.afterPropertiesSet();
        assertFalse(loader.isReady());
        assertNotNull(loader.error());
    }

    /** 重新解析一份干净规则库，避免改到别的测试共享的实例。 */
    private ActionPlaybook validBook() {
        try {
            return loader(true).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
