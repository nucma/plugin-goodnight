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

    private static final int MAX_CONFLICT_RETRIES = 5;

    /**
     * 原子合并写入：在单次 fetch→merge→update 内完成，避免 load 与 write 之间
     * 被并发写入覆盖；遇到乐观锁/并发创建冲突时基于最新版本重试；空值表示删除该键。
     */
    public Mono<Void> putAll(Map<String, String> entries) {
        if (entries == null || entries.isEmpty()) {
            return Mono.empty();
        }
        return putAllAttempt(entries, 0);
    }

    private Mono<Void> putAllAttempt(Map<String, String> entries, int attempt) {
        return client.fetch(Secret.class, SECRET_NAME)
            .flatMap(secret -> {
                var merged = new LinkedHashMap<>(readMap(secret));
                entries.forEach((key, value) -> {
                    if (key == null) {
                        return;
                    }
                    if (value == null || value.isBlank()) {
                        merged.remove(key);
                    } else {
                        merged.put(key, value);
                    }
                });
                secret.setStringData(merged);
                secret.setData(null);
                return client.update(secret).then();
            })
            .switchIfEmpty(Mono.defer(() -> {
                var secret = new Secret();
                var metadata = new Metadata();
                metadata.setName(SECRET_NAME);
                secret.setMetadata(metadata);
                var initial = new LinkedHashMap<String, String>();
                entries.forEach((key, value) -> {
                    if (key != null && value != null && !value.isBlank()) {
                        initial.put(key, value);
                    }
                });
                secret.setStringData(initial);
                return client.create(secret).then();
            }))
            .onErrorResume(error -> attempt < MAX_CONFLICT_RETRIES && isConflict(error)
                ? putAllAttempt(entries, attempt + 1)
                : Mono.error(error));
    }

    private static boolean isConflict(Throwable error) {
        Throwable cursor = error;
        while (cursor != null) {
            var text = String.valueOf(cursor.getMessage()).toLowerCase(java.util.Locale.ROOT);
            if (text.contains("409") || text.contains("optimisticlock") || text.contains("conflict")
                || text.contains("alreadyexists") || text.contains("already exists")
                || text.contains("versionmismatch")) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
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

    /**
     * 发信账号密码在 Secret 中的唯一键：有 id 时沿用 {@code mailAccount.<id>.password}；
     * 无 id 时带序号与用户名，避免同 username 账号共用同一密码键（HALO-141）。
     */
    static String mailPasswordKey(GoodnightSetting.MailAccount account, int index) {
        String id = account == null ? "" : (account.getId() == null ? "" : account.getId().trim());
        String identity;
        if (!id.isEmpty()) {
            identity = id;
        } else {
            String username = account == null || account.getUsername() == null
                ? "" : account.getUsername().trim();
            identity = index + "." + (username.isEmpty() ? "account" : username);
        }
        identity = identity.replaceAll("[^A-Za-z0-9._-]", "_");
        if (identity.length() > 48) {
            identity = identity.substring(0, 48);
        }
        return KEY_MAIL_PASSWORD_PREFIX + identity + KEY_MAIL_PASSWORD_SUFFIX;
    }

    /** 历史键名（升级前按 id/username 或序号命名），只读兼容以保留存量密码。 */
    static java.util.List<String> legacyMailPasswordKeys(GoodnightSetting.MailAccount account, int index) {
        String identity = account == null ? "" : (account.getId() == null ? "" : account.getId().trim());
        if (identity.isEmpty()) {
            identity = account == null || account.getUsername() == null ? "" : account.getUsername().trim();
        }
        var keys = new java.util.ArrayList<String>();
        if (!identity.isEmpty()) {
            keys.add(KEY_MAIL_PASSWORD_PREFIX + identity + KEY_MAIL_PASSWORD_SUFFIX);
        }
        keys.add(KEY_MAIL_PASSWORD_PREFIX + "idx-" + index + KEY_MAIL_PASSWORD_SUFFIX);
        return keys;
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
