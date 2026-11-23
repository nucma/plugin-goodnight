package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** 邮箱归一化单测：落库与查重口径一致，堵住大小写绕过去重。 */
class EmailNormalizeTest {

    @Test
    void 大小写与空白归一() {
        assertEquals("aa@qq.com", GoodnightPublicEndpoint.normalizeEmail("  AA@QQ.com "));
        assertEquals("aa@qq.com", GoodnightPublicEndpoint.normalizeEmail("aa@qq.com"));
        assertEquals("", GoodnightPublicEndpoint.normalizeEmail(null));
        assertEquals("aa@qq.com",
            GoodnightPublicEndpoint.normalizeEmail("AA@QQ.com"),
            "不同大小写应归一到同一值，确保查重命中同一索引");
    }
}
