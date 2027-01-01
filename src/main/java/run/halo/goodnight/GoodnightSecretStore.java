package run.halo.goodnight;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Secret;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 退订/候补验证码签名密钥管理。
 *
 * <p>优先使用管理员在设置中显式配置的 {@code unsubscribeSecret}；留空时首次自动生成
 * 48 字节随机密钥并存入 Halo Secret（{@code plugin-goodnight-unsubscribe-secret}）。
 * 绝不回退到源码硬编码密钥；Secret 读取或创建失败时直接失败（fail-closed），
 * 避免任何人用公开源码伪造退订链接或候补验证码。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GoodnightSecretStore {

    public static final String SECRET_NAME = "plugin-goodnight-unsubscribe-secret";
    private static final String SECRET_KEY = "goodnight.unsubscribe.v1.secret";
    /** 历史键名：只读兼容，新写入一律用带前缀的键（HALO-141）。 */
    private static final String LEGACY_SECRET_KEY = "secret";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ReactiveExtensionClient client;
    private final GoodnightSetting setting;

    /**
     * 不再使用 5 分钟内存缓存：外部在 Halo Secret 轮换签名密钥后立即生效，
     * 避免旧链接/new link 校验窗口不一致。Secret 读取是轻量扩展查询，失败仍 fail-closed。
     */
    public Mono<String> get() {
        return setting.get()
            .map(cfg -> cfg.getUnsubscribeSecret() == null ? "" : cfg.getUnsubscribeSecret().trim())
            .flatMap(configured -> configured.isEmpty() ? ensureSecret() : Mono.just(configured));
    }

    private Mono<String> ensureSecret() {
        return client.fetch(Secret.class, SECRET_NAME)
            .flatMap(existing -> {
                String raw = rawValue(existing);
                if (raw != null && !raw.isBlank()) {
                    return Mono.just(raw);
                }
                String fresh = generate();
                // 合并现有键，绝不覆盖管理员在同一 Secret 中保存的其它条目（HALO-211）
                var data = new java.util.LinkedHashMap<String, String>();
                if (existing.getData() != null) {
                    existing.getData().forEach((k, v) -> {
                        if (k != null && v != null) {
                            data.put(k, new String(v, StandardCharsets.UTF_8));
                        }
                    });
                }
                if (existing.getStringData() != null) {
                    data.putAll(existing.getStringData());
                }
                data.put(SECRET_KEY, fresh);
                existing.setStringData(data);
                existing.setData(null);
                return client.update(existing).thenReturn(fresh);
            })
            .switchIfEmpty(Mono.defer(this::createSecret))
            .onErrorResume(error -> {
                // 并发首次创建可能撞上「已存在」；重读一次拿已生成的密钥，其余错误继续向上传播
                log.warn("初始化退订密钥发生竞争，重试读取: {}", error.toString());
                return client.fetch(Secret.class, SECRET_NAME)
                    .map(secret -> {
                        String raw = rawValue(secret);
                        if (raw == null || raw.isBlank()) {
                            throw new IllegalStateException("无法读取退订签名密钥", error);
                        }
                        return raw;
                    });
            });
    }

    private Mono<String> createSecret() {
        String fresh = generate();
        var secret = new Secret();
        var metadata = new Metadata();
        metadata.setName(SECRET_NAME);
        secret.setMetadata(metadata);
        secret.setStringData(Map.of(SECRET_KEY, fresh));
        return client.create(secret).thenReturn(fresh);
    }

    private static String generate() {
        byte[] bytes = new byte[48];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String rawValue(Secret secret) {
        String value = readKey(secret, SECRET_KEY);
        if (value != null) {
            return value;
        }
        return readKey(secret, LEGACY_SECRET_KEY);
    }

    private static String readKey(Secret secret, String key) {
        if (secret.getStringData() != null) {
            String value = secret.getStringData().get(key);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        if (secret.getData() != null && secret.getData().get(key) != null) {
            String value = new String(secret.getData().get(key), StandardCharsets.UTF_8);
            if (!value.isBlank()) {
                return value;
            }
        }
        return null;
    }
}
