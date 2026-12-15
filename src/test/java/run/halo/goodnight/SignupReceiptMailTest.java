package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/** 报名回执邮件：正文必须复刻小票字段，且转义用户内容。 */
class SignupReceiptMailTest {

    @Test
    void 回执包含小票全部字段且转义用户内容() {
        var html = SignupReceiptMailService.render(
            "张三<script>", "a@qq.com", "重庆市第八中学校", "重庆校墙联",
            "这是一段寄语内容，<b>不该变成标签</b>");
        assertTrue(html.contains("报名成功"), html);
        assertTrue(html.contains("NUCMA"), html);
        assertTrue(html.contains("收件人"), html);
        assertTrue(html.contains("收件邮箱"), html);
        assertTrue(html.contains("所属校墙"), html);
        assertTrue(html.contains("寄出内容"), html);
        assertTrue(html.contains("首封寄出"), html);
        assertTrue(html.contains("a@qq.com"), html);
        assertTrue(html.contains("重庆校墙联"), html);
        assertTrue(html.contains("晚安，好梦。"), html);
        assertTrue(html.contains("12 月 27 – 31 日"), html);
        // 用户输入必须转义，不能把 HTML 标签注入邮件
        assertTrue(html.contains("&lt;script&gt;"), html);
        assertFalse(html.contains("<script>"), html);
        assertTrue(html.contains("&lt;b&gt;"), html);
    }

    @Test
    void 缺字段时用破折号与兜底文案不出现空值() {
        var html = SignupReceiptMailService.render(null, "x@qq.com", null, null, null);
        assertTrue(html.contains("未填写"), html);
        assertTrue(html.contains("没有写下寄语"), html);
        assertFalse(html.contains("null"), html);
    }

    @Test
    void 防伪码是14位大写字母与前端同一口径() {
        // yyyyMMddHHmmss 共 14 位数字，每位映射 QWERTYUIOP，输出 14 位大写字母
        var html = SignupReceiptMailService.render("张三", "a@qq.com", "校", "墙", "一段寄语一段寄语一段寄语");
        var m = java.util.regex.Pattern.compile("防伪码 ([A-Z]{14})").matcher(html);
        assertTrue(m.find(), "防伪码应为 14 位大写字母: " + html);
        assertEquals(14, m.group(1).length());
    }
}
