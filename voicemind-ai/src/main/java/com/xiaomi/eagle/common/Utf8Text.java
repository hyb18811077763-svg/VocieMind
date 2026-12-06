package com.xiaomi.eagle.common;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * UTF-8 文本修复：把「UTF-8 字节被当成单字节字符集解码」得到的乱码还原回中文。
 *
 * <p>真机现象：就绪提示写成 {@code 数据集 ç¾Žå¦†:user 下没有已完成的导入批次}。
 * {@code 美妆} 的 UTF-8 字节是 {@code E7 BE 8E E5 A6 86}，被按 Windows-1252/Latin-1 解出来
 * 就是 {@code ç¾Žå¦†}（注意这里有 U+017D、U+2020，说明走的是 cp1252 而不是纯 Latin-1）。
 *
 * <p>为什么不在每个调用点各修一次：这类乱码可能来自历史数据（库里存的就是坏的）、
 * 旧版导入器、或某个没配 characterEncoding 的连接。修在「读出来之后的边界」一次，
 * 后续拼 scopeKey、写错误信息、做日志都不会再传播。
 *
 * <p>安全性：只在「确定像乱码」时才改（含 cp1252 特征字符且不含任何中日韩字符），
 * 正常中文、英文、纯 ASCII 一律原样返回；还原失败也返回原值，绝不产出替换字符 '?'。
 */
public final class Utf8Text {

    private static final String CP1252 = "windows-1252";

    private Utf8Text() {
    }

    /** 修复单个字符串；null/空/正常文本原样返回。支持双重乱码（UTF-8→cp1252→UTF-8）。 */
    public static String repair(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        String current = value;
        // 真机库里 industry 的 HEX 是 C3A7C2BEC5BDC3A5C2A6E280A0：美妆 被错解后再按 UTF-8 存了一遍，
        // 所以要允许连续还原；每轮都必须"有进展"才继续，避免把正常文本越修越坏。
        for (int round = 0; round < 4; round++) {
            if (hasWide(current) || !looksMojibake(current)) {
                break;
            }
            String next = decode(current, CP1252);
            if (next == null || next.equals(current)) {
                next = decode(current, StandardCharsets.ISO_8859_1);
            }
            if (next == null || next.equals(current)) {
                break;
            }
            current = next;
        }
        return current;
    }

    /** 数据集键/行业名等短标识：修复后再交给调用方拼接。 */
    public static String repairOr(String value, String fallback) {
        String fixed = repair(value);
        return fixed == null || fixed.isBlank() ? fallback : fixed;
    }

    private static String decode(String value, String charsetName) {
        try {
            return decode(value, Charset.forName(charsetName));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String decode(String value, Charset charset) {
        byte[] bytes;
        try {
            bytes = value.getBytes(charset);
        } catch (RuntimeException e) {
            return null;
        }
        // 只有单字节字符集才会 1:1 映射；长度不一致说明这个字符集不是它的原编码
        if (bytes.length != value.length()) {
            return null;
        }
        for (int i = 0; i < bytes.length; i++) {
            // 编码时出现 '?' 说明有字符不属于该字符集：这不是乱码，别乱改
            if (value.charAt(i) > 0x7F && bytes[i] == '?') {
                return null;
            }
        }
        String decoded = new String(bytes, StandardCharsets.UTF_8);
        return decoded.indexOf('\uFFFD') >= 0 ? null : decoded;
    }

    /** 含中日韩字符：已经是正常中文，不再尝试「修复」。 */
    private static boolean hasWide(String value) {
        for (int i = 0; i < value.length(); i++) {
            Character.UnicodeBlock block = Character.UnicodeBlock.of(value.charAt(i));
            if (block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                    || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                    || block == Character.UnicodeBlock.HIRAGANA
                    || block == Character.UnicodeBlock.KATAKANA
                    || block == Character.UnicodeBlock.HANGUL_SYLLABLES) {
                return true;
            }
        }
        return false;
    }

    /** cp1252 把 UTF-8 字节当单字节读的典型特征：Latin-1 高位区 + 0x80–0x9F 的映射字符。 */
    private static boolean looksMojibake(String value) {
        boolean high = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= '\u00C0' && c <= '\u00FF') {
                high = true;
            } else if (c >= '\u0080' && c <= '\u009F') {
                high = true;
            } else if (c == '\u017D' || c == '\u017E' || c == '\u0152' || c == '\u0153'
                    || c == '\u0160' || c == '\u0161' || c == '\u0192' || c == '\u02C6'
                    || c == '\u02DC' || c == '\u2013' || c == '\u2014' || c == '\u2018'
                    || c == '\u2019' || c == '\u201A' || c == '\u201C' || c == '\u201D'
                    || c == '\u201E' || c == '\u2020' || c == '\u2021' || c == '\u2022'
                    || c == '\u2026' || c == '\u2030' || c == '\u2039' || c == '\u203A'
                    || c == '\u20AC' || c == '\u2122') {
                high = true;
            }
        }
        return high;
    }
}
