package com.xiaomi.eagle.test.report;

import com.xiaomi.eagle.common.Utf8Text;
import com.xiaomi.eagle.report.ReportModels;
import com.xiaomi.eagle.report.ReportScopes;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 中文编码回归：UTF-8 字节被当成 cp1252/Latin-1 解出的乱码不能再进报告提示与范围键。
 *
 * <p>真机原文：{@code 数据集 ç¾Žå¦†:user 下没有已完成的导入批次}，
 * 其中 {@code ç¾Žå¦†} 就是 {@code 美妆} 的 UTF-8 字节被按 cp1252 解码的结果
 * （含 U+017D/U+2020，说明是 cp1252 而非纯 Latin-1）。
 */
class ReportEncodingTest {

    /** 乱码样本：美妆 的 UTF-8 字节 E7 BE 8E E5 A6 86 被 cp1252 解码。 */
    private static final String MOJIBAKE = new String("美妆".getBytes(Charset.forName("UTF-8")),
            Charset.forName("windows-1252"));

    @Test
    void mojibakeSampleIsReallyBroken() {
        // 先证明样本确实是坏的那种（否则下面的断言没有意义）
        assertFalse(MOJIBAKE.contains("美妆"), "样本必须是乱码：" + MOJIBAKE);
        assertTrue(MOJIBAKE.indexOf('\u017D') >= 0 || MOJIBAKE.indexOf('\u2020') >= 0,
                "cp1252 乱码的特征字符：" + MOJIBAKE);
    }

    @Test
    void repairRestoresChineseIndustry() {
        assertEquals("美妆", Utf8Text.repair(MOJIBAKE));
        assertEquals("dataset 美妆:user", Utf8Text.repair("dataset " + MOJIBAKE + ":user"));
    }

    /**
     * 真机库里就是双重编码：{@code cfg_dataset_version.industry} 的 HEX
     * 是 {@code C3A7C2BEC5BDC3A5C2A6E280A0}（美妆 → cp1252 错解 → 再按 UTF-8 存）。
     */
    @Test
    void repairHandlesDoubleEncodedValueFromRealDatabase() {
        byte[] dbBytes = new byte[]{(byte) 0xC3, (byte) 0xA7, (byte) 0xC2, (byte) 0xBE, (byte) 0xC5,
                (byte) 0xBD, (byte) 0xC3, (byte) 0xA5, (byte) 0xC2, (byte) 0xA6, (byte) 0xE2, (byte) 0x80,
                (byte) 0xA0};
        String asReadByUtf8 = new String(dbBytes, java.nio.charset.StandardCharsets.UTF_8);
        assertEquals("ç¾Žå¦†", asReadByUtf8, "UTF-8 连接读出来是单层乱码");
        assertEquals("美妆", Utf8Text.repair(asReadByUtf8));

        String doubleWrapped = new String(MOJIBAKE.getBytes(Charset.forName("windows-1252")),
                java.nio.charset.StandardCharsets.UTF_8);
        assertEquals("美妆", Utf8Text.repair(doubleWrapped), "双层乱码也要能还原");
    }

    @Test
    void repairLeavesHealthyTextAlone() {
        assertEquals("美妆", Utf8Text.repair("美妆"));
        assertEquals("ds:美妆:official", Utf8Text.repair("ds:美妆:official"));
        assertEquals("plain ascii", Utf8Text.repair("plain ascii"));
        assertEquals("café", Utf8Text.repair("café"), "正常重音字符不能被改");
        assertEquals(null, Utf8Text.repair(null));
    }

    @Test
    void scopeKeyFromLegacyMojibakeIndustryIsChinese() {
        // 历史库里 industry 存的是乱码时，scopeKey 仍要拼成中文，而不是 ds:---:user
        ReportModels.ReportScope scope = ReportModels.ReportScope.of(ReportModels.DAILY,
                LocalDate.of(2026, 11, 25), MOJIBAKE, false, null);
        assertEquals("ds:美妆:user", scope.datasetKey());
        assertEquals("ds:美妆:user", scope.scopeKey());
    }

    @Test
    void chineseScopeKeySurvivesResolutionAndNoteHasNoMojibake() {
        String requested = "ds:美妆:official";
        ReportModels.ReportScope scope = ReportScopes.resolve(ReportModels.DAILY, LocalDate.of(2026, 11, 25),
                requested, null, MOJIBAKE, false, List.of());

        assertEquals(requested, scope.scopeKey(), "传了 scopeKey 就原样用（白名单校验后）");
        String note = "数据集 " + scope.datasetKey() + " 下没有已完成的导入批次";
        assertTrue(note.contains("美妆"), () -> "提示里必须是中文数据集名：" + note);
        assertFalse(note.contains("Ã") || note.contains("å") || note.contains("ç"),
                () -> "提示不能有 mojibake：" + note);
    }

    @Test
    void officialDatasetIsRecognised() {
        assertTrue(ReportScopes.official("ds:美妆:official"));
        assertFalse(ReportScopes.official("ds:美妆:user"));
        assertFalse(ReportScopes.official(null));
    }
}
