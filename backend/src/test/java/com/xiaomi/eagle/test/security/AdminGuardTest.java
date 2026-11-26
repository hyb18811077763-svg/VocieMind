package com.xiaomi.eagle.test.security;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.search.es.DatasetScope;
import com.xiaomi.eagle.security.AdminGuard;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 写入口必须是服务端闸门，不能只靠前端隐藏按钮。
 *
 * <p>覆盖四种请求：无口令、错口令、总开关关闭、正确口令；顺带验证数据集标识只接受合法形态，
 * 非法值一律回退到配置的演示数据集（否则前端传个乱七八糟的 key 就能越过隔离）。
 */
class AdminGuardTest {

    private AdminGuard guard(String token, boolean writeEnabled) {
        AdminGuard guard = new AdminGuard();
        ReflectionTestUtils.setField(guard, "adminToken", token);
        ReflectionTestUtils.setField(guard, "writeEnabled", writeEnabled);
        return guard;
    }

    @Test
    void missingTokenIsRejected() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> guard("eagle-demo-admin", true).require(null, "张三", "删除评论"));
        assertTrue(e.getMessage().contains("管理员操作"), e.getMessage());
    }

    @Test
    void wrongTokenIsRejected() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> guard("eagle-demo-admin", true).require("nope", "张三", "重建索引"));
        assertTrue(e.getMessage().contains("口令不正确"), e.getMessage());
    }

    /** 共享环境一键收口：即使口令正确也不放行。 */
    @Test
    void closedWritesRejectEvenWithToken() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> guard("eagle-demo-admin", false).require("eagle-demo-admin", "张三", "导入回滚"));
        assertTrue(e.getMessage().contains("写入口已关闭"), e.getMessage());
    }

    @Test
    void operatorIsReturnedForAudit() {
        assertEquals("张三（演示）", guard("eagle-demo-admin", true)
                .require(" eagle-demo-admin ", "张三（演示）", "删除评论"));
        // 没填操作者也要留痕，但标明是未知来源
        assertEquals("unknown", guard("eagle-demo-admin", true).require("eagle-demo-admin", "", "删除评论"));
    }

    @Test
    void datasetKeyOnlyAcceptsKnownShape() {
        assertEquals("ds:美妆:user", DatasetScope.resolve("ds:美妆:user", "ds:美妆:demo"));
        assertEquals("ds:美妆:demo", DatasetScope.resolve("eagle-mvp-reviews-v1", "ds:美妆:demo"));
        assertEquals("ds:美妆:demo", DatasetScope.resolve(null, "ds:美妆:demo"));
        assertEquals("ds:美妆:demo", DatasetScope.resolve("ds:美妆:prod", "ds:美妆:demo"));
        assertNotNull(DatasetScope.configured());
    }
}
