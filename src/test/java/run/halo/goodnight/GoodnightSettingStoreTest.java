package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/** 配置读取回归：历史未知字段不得让整份 SMTP 配置回落默认值。 */
class GoodnightSettingStoreTest {

    private static ConfigMap configMapWith(String basicJson) {
        var cm = new ConfigMap();
        var metadata = new Metadata();
        metadata.setName(GoodnightSettingStore.CONFIG_MAP_NAME);
        cm.setMetadata(metadata);
        cm.setData(Map.of(GoodnightSetting.GROUP, basicJson));
        return cm;
    }

    @Test
    void normalize补齐全部引用类型字段防止读写两条路径漂移() throws Exception {
        // 回归防护：读(config)与写(Store)曾各写一份缺省兜底，字段范围漂移(Store 有 unsubscribeSecret、
        // Setting 没有)，将来加字段必漏一处。现在共用 GoodnightSetting.normalize。
        // 用反射枚举 BasicConfig 所有引用类型字段，normalize(null) 后不得仍有 null。
        var cfg = GoodnightSetting.normalize(null);
        assertNotNull(cfg);
        for (var field : GoodnightSetting.BasicConfig.class.getDeclaredFields()) {
            if (field.getType().isPrimitive()) continue;
            field.setAccessible(true);
            Object value = field.get(cfg);
            assertNotNull(value, "normalize 未补齐字段: " + field.getName());
        }
    }

    @Test
    void 未知字段不影响SMTP账号读取() throws Exception {
        var account = new LinkedHashMap<String, Object>();
        account.put("id", "a1");
        account.put("host", "smtp.qq.com");
        account.put("port", 465);
        account.put("username", "sender@qq.com");
        account.put("password", "app-password");
        account.put("enabled", true);
        account.put("legacyField", "ignore-me");

        var raw = new LinkedHashMap<String, Object>();
        raw.put("settingsLocation", "请在侧栏「晚安计划」页面设置");
        raw.put("smtpEnabled", true);
        raw.put("defaultMailAccountId", "a1");
        raw.put("mailAccounts", new ArrayList<>(java.util.List.of(account)));

        var client = mock(ReactiveExtensionClient.class);
        when(client.fetch(ConfigMap.class, GoodnightSettingStore.CONFIG_MAP_NAME))
            .thenReturn(Mono.just(configMapWith(new ObjectMapper().writeValueAsString(raw))));

        var cfg = new GoodnightSettingStore(client).get().block();

        assertNotNull(cfg);
        assertTrue(cfg.isSmtpEnabled(), "未知字段不应让 smtpEnabled 回落默认 false");
        assertEquals("a1", cfg.getDefaultMailAccountId());
        assertEquals("sender@qq.com", cfg.getMailAccounts().get(0).getUsername());
    }

    @Test
    void Halo原生反序列化也忽略未知字段() throws Exception {
        var json = """
            {"settingsLocation":"历史字段","smtpEnabled":true,"mailBody":"<p>96% OK</p>"}
            """;
        var cfg = new ObjectMapper().readValue(json, GoodnightSetting.BasicConfig.class);
        assertTrue(cfg.isSmtpEnabled());
        assertEquals("<p>96% OK</p>", cfg.getMailBody());
    }
}
