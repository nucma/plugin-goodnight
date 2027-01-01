package run.halo.goodnight;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 把 BasicConfig 读写到插件 ConfigMap 的 basic 键。
 *
 * <p>Halo 原生设置页（settings.yaml）与插件自定义后台都写同一份 ConfigMap，
 * 两个入口看到的是同一份配置。写入用 reactive client 的 fetch→putDataItem→update，
 * ConfigMap 不存在则 create。</p>
 *
 * <p>敏感凭据（SMTP 授权码、consoleCode、unsubscribeSecret）只存 Halo Secret
 * （{@link GoodnightSecretVault}），ConfigMap 中的对应字段恒为空；历史明文配置在首次读取时
 * 自动迁移进 Secret 并从 ConfigMap 抹掉。读取失败时返回带 {@code configUnavailable} 标记的
 * 默认配置，由调用方按 fail-closed 拒绝报名/发信，而不是悄悄放开全部限制。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GoodnightSettingStore {

    /** 与 plugin.yaml 的 configMapName 一致。 */
    public static final String CONFIG_MAP_NAME = "plugin-goodnight-configmap";

    private final ReactiveExtensionClient client;
    private final GoodnightSecretVault secretVault;

    // 自建 mapper：既不依赖 Spring 注入的 bean（插件上下文隔离，注入会启动 FAILED），
    // 也不用 Halo 标记 removal 的 JsonUtils。BasicConfig 全是 String/数字/集合，裸 mapper 足够。
    private static final ObjectMapper MAPPER = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** 读取配置（与 ReactiveSettingFetcher 读同一份数据），并从 Secret 合并回敏感凭据。 */
    public Mono<GoodnightSetting.BasicConfig> get() {
        return client.fetch(ConfigMap.class, CONFIG_MAP_NAME)
            .map(this::parseConfigMap)
            .defaultIfEmpty(GoodnightSetting.defaults())
            .onErrorResume(error -> {
                log.error("读取晚安计划配置失败，按 fail-closed 处理: {}", error.toString());
                return Mono.just(unavailable());
            })
            .flatMap(this::migratePlaintextSecrets)
            .flatMap(cfg -> secretVault.load()
                .map(secrets -> applySecrets(cfg, secrets))
                .onErrorResume(error -> {
                    log.error("读取晚安计划密钥失败，按 fail-closed 处理: {}", error.toString());
                    cfg.setConfigUnavailable(true);
                    return Mono.just(cfg);
                }));
    }

    private GoodnightSetting.BasicConfig parseConfigMap(ConfigMap cm) {
        var raw = cm.getData() == null ? null : cm.getData().get(GoodnightSetting.GROUP);
        if (raw == null || raw.isBlank()) {
            return GoodnightSetting.defaults();
        }
        try {
            var cfg = MAPPER.readValue(raw, GoodnightSetting.BasicConfig.class);
            return cfg == null ? GoodnightSetting.defaults() : GoodnightSetting.normalize(cfg);
        } catch (Exception e) {
            log.error("解析晚安计划配置失败，按 fail-closed 处理: {}", e.toString());
            return unavailable();
        }
    }

    /** 历史版本把凭据明文写在 ConfigMap：读到就搬进 Secret，并把 ConfigMap 里的明文清空。 */
    private Mono<GoodnightSetting.BasicConfig> migratePlaintextSecrets(GoodnightSetting.BasicConfig cfg) {
        var extracted = extractSecrets(cfg);
        if (extracted.isEmpty()) {
            return Mono.just(cfg);
        }
        return secretVault.putAll(extracted)
            .then(stripSecretsFromConfigMap())
            .onErrorResume(error -> {
                log.warn("迁移晚安计划明文凭据到 Secret 失败（稍后重试）: {}", error.toString());
                return Mono.empty();
            })
            .thenReturn(cfg);
    }

    private Mono<Void> stripSecretsFromConfigMap() {
        return client.fetch(ConfigMap.class, CONFIG_MAP_NAME)
            .flatMap(cm -> {
                var data = cm.getData() == null ? new HashMap<String, String>() : new HashMap<>(cm.getData());
                var raw = data.get(GoodnightSetting.GROUP);
                if (raw == null || raw.isBlank()) {
                    return Mono.empty();
                }
                try {
                    var cfg = GoodnightSetting.normalize(MAPPER.readValue(raw, GoodnightSetting.BasicConfig.class));
                    stripSecrets(cfg);
                    data.put(GoodnightSetting.GROUP, MAPPER.writeValueAsString(cfg));
                    cm.setData(data);
                    return client.update(cm).then();
                } catch (Exception e) {
                    log.warn("清理 ConfigMap 明文凭据失败: {}", e.toString());
                    return Mono.empty();
                }
            });
    }

    /** 保存配置：敏感字段进 Secret，ConfigMap 里只留非敏感项。 */
    public Mono<GoodnightSetting.BasicConfig> save(GoodnightSetting.BasicConfig input) {
        var cfg = GoodnightSetting.normalize(input);
        var secrets = extractSecrets(cfg);
        var sanitized = copyOf(cfg);
        stripSecrets(sanitized);
        final String json;
        try {
            json = MAPPER.writeValueAsString(sanitized);
        } catch (Exception e) {
            throw new IllegalStateException("序列化晚安计划配置失败", e);
        }
        return persistSecrets(secrets)
            .then(writeConfigMap(json))
            .thenReturn(cfg);
    }

    private Mono<Void> persistSecrets(Map<String, String> secrets) {
        // 先清掉旧的凭据键，再补写本次非空值：管理后台清空授权码/密码时能真正删除旧密钥
        return secretVault.load()
            .flatMap(existing -> {
                var updates = new LinkedHashMap<String, String>();
                for (var key : existing.keySet()) {
                    if (key.equals(GoodnightSecretVault.KEY_CONSOLE_CODE)
                        || key.equals(GoodnightSecretVault.KEY_UNSUBSCRIBE_SECRET)
                        || (key.startsWith(GoodnightSecretVault.KEY_MAIL_PASSWORD_PREFIX)
                            && key.endsWith(GoodnightSecretVault.KEY_MAIL_PASSWORD_SUFFIX))) {
                        updates.put(key, "");
                    }
                }
                updates.putAll(secrets);
                return secretVault.putAll(updates);
            });
    }

    private Mono<Void> writeConfigMap(String json) {
        return client.fetch(ConfigMap.class, CONFIG_MAP_NAME)
            .flatMap(existing -> {
                var data = existing.getData() == null ? new HashMap<String, String>() : new HashMap<>(existing.getData());
                data.put(GoodnightSetting.GROUP, json);
                existing.setData(data);
                return client.update(existing).then();
            })
            .switchIfEmpty(Mono.defer(() -> {
                var cm = new ConfigMap();
                var metadata = new Metadata();
                metadata.setName(CONFIG_MAP_NAME);
                cm.setMetadata(metadata);
                var data = new HashMap<String, String>();
                data.put(GoodnightSetting.GROUP, json);
                cm.setData(data);
                return client.create(cm).then();
            }));
    }

    static GoodnightSetting.BasicConfig unavailable() {
        var cfg = GoodnightSetting.defaults();
        cfg.setConfigUnavailable(true);
        // 双保险：即使调用方漏判 configUnavailable，也不会把报名放开
        cfg.setSignupOpen(false);
        return cfg;
    }

    /** 从配置中提取非空敏感字段（key 与 Secret 中的键一致）。 */
    static Map<String, String> extractSecrets(GoodnightSetting.BasicConfig cfg) {
        var out = new LinkedHashMap<String, String>();
        if (cfg == null) {
            return out;
        }
        if (cfg.getConsoleCode() != null && !cfg.getConsoleCode().isBlank()) {
            out.put(GoodnightSecretVault.KEY_CONSOLE_CODE, cfg.getConsoleCode());
        }
        if (cfg.getUnsubscribeSecret() != null && !cfg.getUnsubscribeSecret().isBlank()) {
            out.put(GoodnightSecretVault.KEY_UNSUBSCRIBE_SECRET, cfg.getUnsubscribeSecret());
        }
        if (cfg.getMailAccounts() != null) {
            for (int i = 0; i < cfg.getMailAccounts().size(); i++) {
                var account = cfg.getMailAccounts().get(i);
                if (account != null && account.getPassword() != null && !account.getPassword().isBlank()) {
                    out.put(GoodnightSecretVault.mailPasswordKey(account, i), account.getPassword());
                }
            }
        }
        return out;
    }

    /** 清空配置对象中的敏感字段（用于写 ConfigMap 的副本）。 */
    static void stripSecrets(GoodnightSetting.BasicConfig cfg) {
        if (cfg == null) {
            return;
        }
        cfg.setConsoleCode("");
        cfg.setUnsubscribeSecret("");
        if (cfg.getMailAccounts() != null) {
            for (var account : cfg.getMailAccounts()) {
                if (account != null) {
                    account.setPassword("");
                }
            }
        }
    }

    /** 用 Secret 中的凭据补齐配置中为空的敏感字段（已有明文时保持原值）。 */
    static GoodnightSetting.BasicConfig applySecrets(GoodnightSetting.BasicConfig cfg, Map<String, String> secrets) {
        if (cfg == null || secrets == null || secrets.isEmpty()) {
            return cfg;
        }
        if (isBlank(cfg.getConsoleCode())) {
            cfg.setConsoleCode(secrets.getOrDefault(GoodnightSecretVault.KEY_CONSOLE_CODE, ""));
        }
        if (isBlank(cfg.getUnsubscribeSecret())) {
            cfg.setUnsubscribeSecret(secrets.getOrDefault(GoodnightSecretVault.KEY_UNSUBSCRIBE_SECRET, ""));
        }
        if (cfg.getMailAccounts() != null) {
            for (int i = 0; i < cfg.getMailAccounts().size(); i++) {
                var account = cfg.getMailAccounts().get(i);
                if (account != null && isBlank(account.getPassword())) {
                    var password = secrets.get(GoodnightSecretVault.mailPasswordKey(account, i));
                    if (password == null) {
                        for (var legacy : GoodnightSecretVault.legacyMailPasswordKeys(account, i)) {
                            password = secrets.get(legacy);
                            if (password != null) {
                                break;
                            }
                        }
                    }
                    if (password != null) {
                        account.setPassword(password);
                    }
                }
            }
        }
        return cfg;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static GoodnightSetting.BasicConfig copyOf(GoodnightSetting.BasicConfig source) {
        try {
            var json = MAPPER.writeValueAsString(source);
            return MAPPER.readValue(json, GoodnightSetting.BasicConfig.class);
        } catch (Exception e) {
            throw new IllegalStateException("复制晚安计划配置失败", e);
        }
    }
}
