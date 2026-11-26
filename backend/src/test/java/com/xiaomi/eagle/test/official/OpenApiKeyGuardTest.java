package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.common.BusinessException;
import com.xiaomi.eagle.official.OfficialNlpProperties;
import com.xiaomi.eagle.official.OpenApiKeyGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * open-api 鉴权：默认拒绝（fail-closed）、常量时间比较、日志脱敏。
 *
 * <p>这组用例存在的理由：新开一个对外的写入口，最危险的失败模式是"没配 key 就放行"，
 * 一条匿名 curl 就能往生产真源里写数据。
 */
class OpenApiKeyGuardTest {

    private static OpenApiKeyGuard guard(boolean enabled, String keys) {
        OfficialNlpProperties props = new OfficialNlpProperties();
        props.setEnabled(enabled);
        props.setApiKeys(keys);
        return new OpenApiKeyGuard(props);
    }

    @Test
    @DisplayName("api-keys 为空：所有请求被拒（fail-closed），不能默认放行")
    void emptyApiKeysRejectsEverything() {
        OpenApiKeyGuard guard = guard(true, "");

        BusinessException noKey = assertThrows(BusinessException.class, () -> guard.require(null));
        assertEquals(403, noKey.getCode());
        assertTrue(noKey.getMessage().contains("fail-closed"));

        BusinessException anyKey = assertThrows(BusinessException.class, () -> guard.require("whatever"));
        assertEquals(403, anyKey.getCode());
        assertEquals(0, guard.configuredKeyCount());
    }

    @Test
    @DisplayName("通道未启用：即使带了正确的 key 也拒绝")
    void disabledChannelRejects() {
        OpenApiKeyGuard guard = guard(false, "secret-key-0001");
        BusinessException e = assertThrows(BusinessException.class, () -> guard.require("secret-key-0001"));
        assertEquals(403, e.getCode());
        assertTrue(e.getMessage().contains("enabled=false"));
    }

    @Test
    @DisplayName("缺少 X-Api-Key：401；错误 key：403")
    void missingAndWrongKey() {
        OpenApiKeyGuard guard = guard(true, "secret-key-0001");

        BusinessException missing = assertThrows(BusinessException.class, () -> guard.require("  "));
        assertEquals(401, missing.getCode());

        BusinessException wrong = assertThrows(BusinessException.class, () -> guard.require("secret-key-0002"));
        assertEquals(403, wrong.getCode());
    }

    @Test
    @DisplayName("正确 key 放行，调用方标识脱敏（不回显完整 key）")
    void validKeyReturnsMaskedCaller() {
        OpenApiKeyGuard guard = guard(true, " secret-key-0001 , second-key-9999 ");

        String caller = guard.require("secret-key-0001");

        assertTrue(caller.endsWith("0001"));
        assertFalse(caller.contains("secret-key-0001"), "日志标识不能回显完整 key");
        assertEquals(2, guard.configuredKeyCount());
        assertEquals("key:****9999", guard.require("second-key-9999"));
    }
}
