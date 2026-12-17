package run.halo.goodnight;

import java.util.Locale;

/**
 * 邮件主题净化：避免接收端状态栏/通知栏把主题里的装饰符号显示成乱码。
 *
 * <p>运营写的信件标题带 {@code ✦} 等装饰符号时，JavaMail 会把主题编成 RFC 2047
 * encoded-word；部分中文客户端（QQ 邮箱手机端、部分安卓状态栏）对非 GBK 符号或
 * 折行的多段 encoded-word 解码不完整，出现乱码或「=?UTF-8?B?...?=」残片。
 * 发信前统一把常用装饰符号（✦ ★ ✉ 等，见 {@link #isDecorativeSymbol}）换成兼容性好的
 * 间隔号 {@code ·}，emoji / 私用区 / 不可见控制字符等直接丢弃，并把换行折叠为空格；
 * 中文与常规标点保持原样。</p>
 */
final class MailSubject {

    private static final String SAFE_CJK_PUNCT = "，。、；：？！…—–·～（）【】《》「」『』〈〉“”‘’";

    private MailSubject() {}

    /** 净化主题文本；null 返回空串。 */
    static String sanitize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        var out = new StringBuilder(raw.length());
        boolean lastWasDot = false;
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '\r' || cp == '\n' || cp == '\t' || cp == '\u00a0' || cp == '\u3000') {
                appendSpace(out);
                lastWasDot = false;
                continue;
            }
            if (cp == ' ') {
                appendSpace(out);
                lastWasDot = false;
                continue;
            }
            if (Character.isLetterOrDigit(cp)) {
                out.appendCodePoint(cp);
                lastWasDot = false;
                continue;
            }
            if (cp == '·' || cp == '•' || cp == '・') {
                if (!lastWasDot) {
                    out.append('·');
                    lastWasDot = true;
                }
                continue;
            }
            if (isDecorativeSymbol(cp)) {
                // ✦ ★ ☆ ❖ 等装饰符：换成兼容性最好的间隔号，避免接收端乱码
                if (!lastWasDot) {
                    out.append('·');
                    lastWasDot = true;
                }
                continue;
            }
            if ((cp >= 0x21 && cp <= 0x7e)
                || SAFE_CJK_PUNCT.indexOf(cp) >= 0
                || "（）".indexOf(cp) >= 0) {
                out.appendCodePoint(cp);
                lastWasDot = false;
                continue;
            }
            // 其余 emoji / 私用区 / 不可见控制字符直接丢弃
        }
        var result = out.toString().trim();
        // 去掉首尾多余的间隔号与连续空格
        while (result.endsWith("·")) {
            result = result.substring(0, result.length() - 1).trim();
        }
        while (result.startsWith("·")) {
            result = result.substring(1).trim();
        }
        return result.replaceAll(" {2,}", " ");
    }

    private static void appendSpace(StringBuilder out) {
        if (out.length() > 0 && out.charAt(out.length() - 1) != ' ') {
            out.append(' ');
        }
    }

    private static boolean isDecorativeSymbol(int cp) {
        return switch (cp) {
            case '✦', '✧', '★', '☆', '❖', '❀', '✿', '✤', '✱', '✳', '✴', '✷', '✸', '✹',
                 '✺', '❁', '❂', '❃', '❉', '❊', '❋', '◆', '◇', '●', '○', '◦', '▪', '▫',
                 '■', '□', '▲', '△', '▼', '▽', '♦', '♢', '♡', '♥', '♪', '♫', '☾', '☽',
                 '☀', '☁', '☂', '☃', '✉', '✈', '✔', '✓', '✕', '✖', '➤', '➜', '→', '←' -> true;
            // 只有上面显式列出的装饰符（✦ ★ ✉ 等）才替换成间隔号；
            // 其余符号（emoji 属 So、私用区、不可见控制字符等）返回 false，
            // 交给 sanitize 的丢弃分支直接去掉（与类 Javadoc「去掉 emoji 等非文本字符」一致）。
            // 例：「晚安😀快乐」→「晚安快乐」，而不是「晚安·快乐」。
            default -> false;
        };
    }

    /**
     * 净化主题并保证结果非空：先净化，净化后为空（如标题只含 ✦ / emoji 等装饰符）时回退默认主题。
     *
     * <p>邮件主题不允许是空串：部分客户端会显示「(无主题)」或被网关直接丢弃，
     * 通知中心模板 {@code [(${mailSubject})]} 也会渲染成一对空括号。
     * 这是发信前的最后一道保护：独立 SMTP、Halo 系统邮箱、通知中心三条链路都走这里，
     * 保证同一次发信在各通道拿到的主题一致且非空。回退值就是现有默认主题常量
     * {@link GoodnightMailService#DEFAULT_SUBJECT}（编译期常量，不引入运行时依赖）。</p>
     */
    static String sanitizeOrDefault(String raw) {
        var cleaned = sanitize(raw);
        // 净化后为空（全是装饰符/emoji/空白）才回退，正常标题不受影响
        return cleaned.isBlank() ? GoodnightMailService.DEFAULT_SUBJECT : cleaned;
    }

    /** 是否仍含可能引起接收端乱码的非文本/装饰符号（供测试与排查）。 */
    static boolean hasRiskySymbol(String subject) {
        if (subject == null) {
            return false;
        }
        var lower = subject.toLowerCase(Locale.ROOT);
        for (int i = 0; i < lower.length(); ) {
            int cp = lower.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isLetterOrDigit(cp) || cp == ' ' || cp == '·') {
                continue;
            }
            if ((cp >= 0x21 && cp <= 0x7e) || SAFE_CJK_PUNCT.indexOf(cp) >= 0) {
                continue;
            }
            return true;
        }
        return false;
    }
}
