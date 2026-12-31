package run.halo.goodnight;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

/**
 * 晚安计划敏感凭据保险库（Halo Secret {@code plugin-goodnight-secrets}）。
 *
 * <p>SMTP 授权码、发信台授权码（consoleCode）、退订签名密钥（unsubscribeSecret）不再明文存进
 * ConfigMap，而是存进 Halo Secret 的 {@code stringData}；ConfigMap 里对应的字段保持为空。
 * 读取配置时由 {@link GoodnightSettingStore} 从 Secret 合并回内存对象，页面与发送链路无感知。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GoodnightSecretVault {

    public static final String SECRET_NAME = "plugin-goodnight-secrets";
    public static final String KEY_CONSOLE_CODE = "consoleCode";
    public static final String KEY_UNSUBSCRIBE_SECRET = "unsubscribeSecret";
    public static final String KEY_MAIL_PASSWORD_PREFIX = "mailAccount.";
    public static final String KEY_MAIL_PASSWORD_SUFFIX = ".password";

    private final ReactiveExtensionClient client;

    /** 读取全部凭据；Secret 不存在视为空（首次安装）。 */
    public Mono<Map<String, String>> load() {
        return client.fetch(Secret.class, SECRET_NAME)
            .map(GoodnightSecretVault::readMap)
            .defaultIfEmpty(Map.of())
            .onErrorResume(error -> isNotFound(error) ? Mono.just(Map.of()) : Mono.error(error));
    }

    /** 合并写入：只覆盖传入的键，保留 Secret 中其它键；空值表示删除该键。 */
    public Mono<Void> putAll(Map<String, String> entries) {
        if (entries == null || entries.isEmpty()) {
            return Mono.empty();
        }
        return load()
            .flatMap(existing -> {
                var merged = new LinkedHashMap<>(existing);
                entries.forEach((key, value) -> {
                    if (value == null || value.isBlank()) {
                        merged.remove(key);
                    } else {
                        merged.put(key, value);
                    }
                });
                return write(merged);
            });
    }

    private Mono<Void> write(Map<String, String> data) {
        return client.fetch(Secret.class, SECRET_NAME)
            .flatMap(secret -> {
                secret.setStringData(data);
                secret.setData(null);
                return client.update(secret);
            })
            .switchIfEmpty(Mono.defer(() -> {
                var secret = new Secret();
                var metadata = new Metadata();
                metadata.setName(SECRET_NAME);
                secret.setMetadata(metadata);
                secret.setStringData(data);
                return client.create(secret);
            }))
            .then();
    }

    static Map<String, String> readMap(Secret secret) {
        var out = new HashMap<String, String>();
        if (secret.getStringData() != null) {
            secret.getStringData().forEach((k, v) -> {
                if (k != null && v != null) {
                    out.put(k, v);
                }
            });
        }
        if (secret.getData() != null) {
            secret.getData().forEach((k, v) -> {
                if (k != null && v != null && !out.containsKey(k)) {
                    out.put(k, new String(v, StandardCharsets.UTF_8));
                }
            });
        }
        return out;
    }

    /** 发信账号密码在 Secret 中的键：优先账号 id，其次账号名，最后序号。 */
    static String mailPasswordKey(GoodnightSetting.MailAccount account, int index) {
        String identity = account == null ? "" : (account.getId() == null ? "" : account.getId().trim());
        if (identity.isEmpty()) {
            identity = account == null || account.getUsername() == null ? "" : account.getUsername().trim();
        }
        if (identity.isEmpty()) {
            identity = "idx-" + index;
        }
        return KEY_MAIL_PASSWORD_PREFIX + identity + KEY_MAIL_PASSWORD_SUFFIX;
    }

    static boolean isNotFound(Throwable error) {
        Throwable cursor = error;
        while (cursor != null) {
            if ("ExtensionNotFoundException".equals(cursor.getClass().getSimpleName())) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }
}
