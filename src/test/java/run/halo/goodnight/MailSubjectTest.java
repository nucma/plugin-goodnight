package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/**
 * 邮件主题净化回归：装饰符换兼容间隔号、去掉 emoji/控制字符、保留中文标点与常规 ASCII、
 * 折叠空白、连续点合并、首尾点清理，全装饰符经 sanitizeOrDefault 回退默认主题。
 */
class MailSubjectTest {

    @Test
    void 装饰符替换为间隔号且连续合并() {
        assertEquals("晚安·快乐", MailSubject.sanitize("晚安✦快乐"));
        assertEquals("晚安·快乐", MailSubject.sanitize("晚安✦✧★快乐"), "连续装饰符只留一个间隔号");
        assertEquals("晚安·快乐", MailSubject.sanitize("晚安·✦快乐"), "间隔号与装饰符相邻时合并");
        assertEquals("晚安·快乐", MailSubject.sanitize("晚安··快乐"), "连续间隔号合并");
        assertEquals("晚安·快乐", MailSubject.sanitize("晚安★快乐"));
        assertEquals("晚安·快乐", MailSubject.sanitize("晚安❖快乐"));
    }

    @Test
    void 首尾间隔号被去掉() {
        assertEquals("晚安", MailSubject.sanitize("·晚安·"));
        assertEquals("晚安", MailSubject.sanitize("✦晚安✦"), "首尾装饰符产生的间隔号不得残留");
        assertEquals("晚安·快乐", MailSubject.sanitize("✦晚安·快乐✦"));
    }

    @Test
    void 换行与空白折叠为单个空格() {
        assertEquals("晚安 快乐", MailSubject.sanitize("晚安\n快乐"));
        assertEquals("晚安 快乐", MailSubject.sanitize("晚安\n\n\t 快乐"));
        assertEquals("晚安 快乐", MailSubject.sanitize("晚安   快乐"));
        assertEquals("晚安 快乐", MailSubject.sanitize("晚安\u3000\u00a0快乐"));
        assertEquals("晚安", MailSubject.sanitize("  晚安  "));
    }

    @Test
    void 中文标点与常规ASCII保持原样() {
        assertEquals("晚安，世界！", MailSubject.sanitize("  晚安，世界！  "));
        assertEquals("（晚安）【第一封】《信》「副题」", MailSubject.sanitize("（晚安）【第一封】《信》「副题」"));
        assertEquals("Hello, World! 100% OK", MailSubject.sanitize("Hello, World! 100% OK"));
        assertEquals("A-B_C (D) [E] #1", MailSubject.sanitize("A-B_C (D) [E] #1"));
    }

    @Test
    void emoji与控制字符被去掉且不再有风险符号() {
        assertEquals("", MailSubject.sanitize("😀"), "纯 emoji 净化后为空");
        assertEquals("晚安", MailSubject.sanitize("晚安✨"), "尾部装饰/emoji 不得残留间隔号");
        assertEquals("晚安快乐", MailSubject.sanitize("晚安\u0001快乐"), "不可见控制字符直接丢弃");

        // 中段 emoji 无论被去掉还是折成间隔号，净化结果都必须不含残留 emoji 且通过风险检查
        var cleaned = MailSubject.sanitize("晚安😀快乐");
        assertFalse(cleaned.codePoints().anyMatch(cp -> cp >= 0x1F000),
            "净化结果不得残留 emoji 码点: " + cleaned);
        assertFalse(MailSubject.hasRiskySymbol(cleaned), "净化结果不应再被判为有风险符号: " + cleaned);
    }

    @Test
    void 空输入与全装饰符净化结果为空() {
        assertEquals("", MailSubject.sanitize(null));
        assertEquals("", MailSubject.sanitize(""));
        assertEquals("", MailSubject.sanitize("   "));
        assertEquals("", MailSubject.sanitize("✦"));
        assertEquals("", MailSubject.sanitize("✦★☆"));
    }

    @Test
    void sanitizeOrDefault仅在全空时回退默认主题() {
        assertEquals(GoodnightMailService.DEFAULT_SUBJECT, MailSubject.sanitizeOrDefault(null));
        assertEquals(GoodnightMailService.DEFAULT_SUBJECT, MailSubject.sanitizeOrDefault("   "));
        assertEquals(GoodnightMailService.DEFAULT_SUBJECT, MailSubject.sanitizeOrDefault("✦"));
        assertEquals(GoodnightMailService.DEFAULT_SUBJECT, MailSubject.sanitizeOrDefault("😀"));
        assertEquals(GoodnightMailService.DEFAULT_SUBJECT, MailSubject.sanitizeOrDefault("✦ 😀 ✦"));
        assertEquals("晚安·快乐", MailSubject.sanitizeOrDefault("晚安✦快乐"));
        assertEquals("（晚安）", MailSubject.sanitizeOrDefault("（晚安）"));
    }

    @Test
    void hasRiskySymbol识别装饰符与emoji() {
        assertFalse(MailSubject.hasRiskySymbol(null));
        assertFalse(MailSubject.hasRiskySymbol(""));
        assertFalse(MailSubject.hasRiskySymbol("晚安·快乐"));
        assertFalse(MailSubject.hasRiskySymbol("晚安，世界！"));
        assertFalse(MailSubject.hasRiskySymbol("（晚安）【第一封】"));
        assertFalse(MailSubject.hasRiskySymbol("Hello, OK 100%"));

        assertTrue(MailSubject.hasRiskySymbol("晚安✦快乐"));
        assertTrue(MailSubject.hasRiskySymbol("晚安★快乐"));
        assertTrue(MailSubject.hasRiskySymbol("晚安😀快乐"));
        assertTrue(MailSubject.hasRiskySymbol("晚安\u0001快乐"));
    }

    @Test
    void 净化是幂等的且结果均无风险符号() {
        for (var raw : new String[]{"晚安✦快乐", "·晚安·", "晚安😀快乐", "A  B\nC", "（晚安）✨世界"}) {
            var once = MailSubject.sanitize(raw);
            assertEquals(once, MailSubject.sanitize(once), "二次净化结果应保持不变: " + raw);
            assertFalse(MailSubject.hasRiskySymbol(once), "净化后不应再有风险符号: " + raw + " → " + once);
        }
    }
}
