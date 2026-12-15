package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * 通知扩展资源一致性：每个 NotificationTemplate 的 reasonType 必须有对应的 ReasonType 声明。
 * 漏声明时模板能注册成功、Halo 不会报错，直到真正发信才在运行时 404 ReasonType not found——
 * 这正是定时晚安信全量失败的根因，必须在构建期拦住。
 */
class NotificationExtensionConsistencyTest {

    private String resource(String name) throws IOException {
        try (var in = getClass().getClassLoader().getResourceAsStream("extensions/" + name)) {
            assertNotNull(in, "缺少资源 extensions/" + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void 每个模板的ReasonType都已声明() throws IOException {
        var reasonsYaml = resource("notification.yaml");
        var templatesYaml = resource("notification-templates.yaml");

        var declared = new HashSet<String>();
        var mReason = Pattern.compile("kind:\\s*ReasonType\\s*\\nmetadata:\\s*\\n\\s*name:\\s*([^\\s]+)")
            .matcher(reasonsYaml);
        while (mReason.find()) declared.add(mReason.group(1));
        assertFalse(declared.isEmpty(), "notification.yaml 应声明 ReasonType");

        var referenced = new HashSet<String>();
        var mTpl = Pattern.compile("reasonType:\\s*([^\\s]+)").matcher(templatesYaml);
        while (mTpl.find()) referenced.add(mTpl.group(1));
        assertFalse(referenced.isEmpty(), "notification-templates.yaml 应引用 ReasonType");

        for (var ref : referenced) {
            assertTrue(declared.contains(ref),
                "模板引用的 ReasonType [" + ref + "] 未在 notification.yaml 声明，发信时会 404；已声明: " + declared);
        }
    }

    @Test
    void 邮箱检测结果只含布尔不含报名详情() {
        var fields = GoodnightPublicEndpoint.EmailCheckView.class.getRecordComponents();
        assertEquals(1, fields.length, "检测接口只回 registered，不能泄露昵称/学校/寄语等详情");
        assertEquals("registered", fields[0].getName());
        assertEquals(boolean.class, fields[0].getType());
    }

    @Test
    void HTML原样发信的ReasonType与代码常量一致() throws IOException {
        var reasonsYaml = resource("notification.yaml");
        assertTrue(reasonsYaml.contains("name: " + GoodnightMailService.MAIL_RAW_REASON),
            "notification.yaml 必须声明代码使用的 " + GoodnightMailService.MAIL_RAW_REASON);
        assertTrue(reasonsYaml.contains("name: " + VerificationCodeService.CODE_REASON),
            "notification.yaml 必须声明代码使用的 " + VerificationCodeService.CODE_REASON);
    }
}
