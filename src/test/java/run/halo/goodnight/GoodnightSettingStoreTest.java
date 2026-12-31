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

        var vault = mock(GoodnightSecretVault.class);
        when(vault.load()).thenReturn(Mono.just(Map.of()));
        when(vault.putAll(any())).thenReturn(Mono.empty());
        when(client.update(any(ConfigMap.class))).thenReturn(Mono.just(configMapWith("{}")));

        var cfg = new GoodnightSettingStore(client, vault).get().block();

        assertNotNull(cfg);
        assertTrue(cfg.isSmtpEnabled(), "未知字段不应让 smtpEnabled 回落默认 false");
        assertEquals("a1", cfg.getDefaultMailAccountId());
        assertEquals("sender@qq.com", cfg.getMailAccounts().get(0).getUsername());
        assertFalse(cfg.isConfigUnavailable(), "正常读取不得标记不可用");
    }

    @Test
    void 明文凭据迁移进Secret并从ConfigMap抹掉() throws Exception {
        var raw = new LinkedHashMap<String, Object>();
        raw.put("consoleCode", "console-123");
        raw.put("unsubscribeSecret", "unsub-key");
        var account = new LinkedHashMap<String, Object>();
        account.put("id", "a1");
        account.put("password", "smtp-pass");
        raw.put("mailAccounts", new ArrayList<>(java.util.List.of(account)));

        var cm = configMapWith(new ObjectMapper().writeValueAsString(raw));
        var client = mock(ReactiveExtensionClient.class);
        when(client.fetch(ConfigMap.class, GoodnightSettingStore.CONFIG_MAP_NAME)).thenReturn(Mono.just(cm));
        when(client.update(any(ConfigMap.class))).thenReturn(Mono.just(cm));
        var vault = mock(GoodnightSecretVault.class);
        final Map<String, String>[] captured = new Map[1];
        when(vault.putAll(any())).thenAnswer(inv -> {
            captured[0] = inv.getArgument(0);
            return Mono.empty();
        });
        when(vault.load()).thenReturn(Mono.just(Map.of(
            GoodnightSecretVault.KEY_CONSOLE_CODE, "console-123",
            GoodnightSecretVault.KEY_UNSUBSCRIBE_SECRET, "unsub-key",
            GoodnightSecretVault.mailPasswordKey(GoodnightSetting.normalize((GoodnightSetting.BasicConfig)
                new ObjectMapper().readValue(new ObjectMapper().writeValueAsString(raw), GoodnightSetting.BasicConfig.class))
                .getMailAccounts().get(0), 0), "smtp-pass")));

        var cfg = new GoodnightSettingStore(client, vault).get().block();

        assertNotNull(captured[0], "明文凭据必须写入 Secret");
        assertEquals("console-123", captured[0].get(GoodnightSecretVault.KEY_CONSOLE_CODE));
        assertEquals("unsub-key", captured[0].get(GoodnightSecretVault.KEY_UNSUBSCRIBE_SECRET));
        var stored = new ObjectMapper().readValue(cm.getData().get(GoodnightSetting.GROUP), Map.class);
        assertEquals("", stored.get("consoleCode"), "ConfigMap 不得残留明文授权码");
        assertEquals("", stored.get("unsubscribeSecret"), "ConfigMap 不得残留明文签名密钥");
        var storedAccounts = (java.util.List<Map<String, Object>>) stored.get("mailAccounts");
        assertEquals("", storedAccounts.get(0).get("password"), "ConfigMap 不得残留明文 SMTP 密码");
        assertNotNull(cfg);
        assertEquals("console-123", cfg.getConsoleCode(), "内存配置仍要拿到真实密钥");
        assertEquals("smtp-pass", cfg.getMailAccounts().get(0).getPassword());
    }

    @Test
    void 配置读取失败按failClosed拒绝而不是放开() {
        var client = mock(ReactiveExtensionClient.class);
        when(client.fetch(ConfigMap.class, GoodnightSettingStore.CONFIG_MAP_NAME))
            .thenReturn(Mono.error(new IllegalStateException("db down")));
        var vault = mock(GoodnightSecretVault.class);
        when(vault.load()).thenReturn(Mono.just(Map.of()));

        var cfg = new GoodnightSettingStore(client, vault).get().block();

        assertNotNull(cfg);
        assertTrue(cfg.isConfigUnavailable(), "读取失败必须标记不可用");
        assertFalse(cfg.isSignupOpen(), "读取失败不得沿用默认的报名开放");
    }

    @Test
    void 配置JSON损坏按failClosed处理() {
        var cm = configMapWith("{not-json");
        var client = mock(ReactiveExtensionClient.class);
        when(client.fetch(ConfigMap.class, GoodnightSettingStore.CONFIG_MAP_NAME)).thenReturn(Mono.just(cm));
        var vault = mock(GoodnightSecretVault.class);
        when(vault.load()).thenReturn(Mono.just(Map.of()));

        var cfg = new GoodnightSettingStore(client, vault).get().block();

        assertNotNull(cfg);
        assertTrue(cfg.isConfigUnavailable());
        assertFalse(cfg.isSignupOpen());
    }

    @Test
    void 保存时敏感字段进Secret且ConfigMap不落明文() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        when(client.fetch(ConfigMap.class, GoodnightSettingStore.CONFIG_MAP_NAME))
            .thenReturn(Mono.empty());
        var savedCm = new ConfigMap();
        var metadata = new Metadata();
        metadata.setName(GoodnightSettingStore.CONFIG_MAP_NAME);
        savedCm.setMetadata(metadata);
        when(client.create(any(ConfigMap.class))).thenAnswer(inv -> {
            ConfigMap created = inv.getArgument(0);
            savedCm.setData(created.getData());
            return Mono.just(created);
        });
        var vault = mock(GoodnightSecretVault.class);
        when(vault.load()).thenReturn(Mono.just(Map.of()));
        final Map<String, String>[] captured = new Map[1];
        when(vault.putAll(any())).thenAnswer(inv -> {
            captured[0] = inv.getArgument(0);
            return Mono.empty();
        });

        var input = new GoodnightSetting.BasicConfig();
        input.setConsoleCode("code-1");
        input.setUnsubscribeSecret("sec-1");
        var account = new GoodnightSetting.MailAccount();
        account.setId("a1");
        account.setUsername("u@qq.com");
        account.setPassword("pw-1");
        input.setMailAccounts(new ArrayList<>(java.util.List.of(account)));

        new GoodnightSettingStore(client, vault).save(input).block();

        assertNotNull(captured[0]);
        assertEquals("code-1", captured[0].get(GoodnightSecretVault.KEY_CONSOLE_CODE));
        assertEquals("sec-1", captured[0].get(GoodnightSecretVault.KEY_UNSUBSCRIBE_SECRET));
        assertEquals("pw-1", captured[0].get("mailAccount.a1.password"));
        var stored = new ObjectMapper().readValue(savedCm.getData().get(GoodnightSetting.GROUP), Map.class);
        assertEquals("", stored.get("consoleCode"));
        assertEquals("", stored.get("unsubscribeSecret"));
        var storedAccounts = (java.util.List<Map<String, Object>>) stored.get("mailAccounts");
        assertEquals("", storedAccounts.get(0).get("password"));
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
