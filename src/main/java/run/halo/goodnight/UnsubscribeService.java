package run.halo.goodnight;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 退订服务：令牌签名/校验、退订落库、退订名单读取。
 *
 * <p>令牌是邮箱的 HMAC-SHA256 签名（密钥来自设置 unsubscribeSecret 或自动生成的 Halo Secret），
 * 不依赖登录会话，邮件链接可直接打开确认页。校验时按邮箱重算并常量时间比较，
 * 防止篡改邮箱退订他人。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UnsubscribeService {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String AES_ALGORITHM = "AES/GCM/NoPadding";
    private static final int GCM_IV_LENGTH = 12;
    private static final int GCM_TAG_LENGTH = 128;
    private static final SecureRandom LINK_RANDOM = new SecureRandom();

    private final ReactiveExtensionClient client;
    private final GoodnightSetting setting;
    private final GoodnightSecretStore secretStore;

    /** 生成退订令牌。 */
    public Mono<String> token(String email) {
        return secret().map(s -> sign(normalize(email), s));
    }

    /** 生成邮件页底的退订链接：只带加密标识，不把邮箱暴露在链接里。 */
    public Mono<String> unsubscribeUrl(String email, String baseUrl) {
        var root = baseUrl == null || baseUrl.isBlank()
            ? "https://nucma.cn" : baseUrl.replaceAll("/+$", "");
        var path = "/apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/unsubscribe";
        return secret()
            .map(s -> root + path + "?k=" + encrypt(normalize(email), s))
            .onErrorReturn(root + path);
    }

    /** 从加密标识还原邮箱；失败返回空串。 */
    public Mono<String> resolveEmail(String key) {
        if (key == null || key.isBlank()) return Mono.just("");
        return secret()
            .map(s -> decrypt(key.trim(), s))
            .onErrorReturn("");
    }

    private static String encrypt(String email, String secret) {
        try {
            var iv = new byte[GCM_IV_LENGTH];
            LINK_RANDOM.nextBytes(iv);
            var cipher = Cipher.getInstance(AES_ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, aesKey(secret), new GCMParameterSpec(GCM_TAG_LENGTH, iv));
            var payload = cipher.doFinal(email.getBytes(StandardCharsets.UTF_8));
            var combined = new byte[iv.length + payload.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(payload, 0, combined, iv.length, payload.length);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(combined);
        } catch (Exception e) {
            throw new IllegalStateException("生成退订链接失败", e);
        }
    }

    private static String decrypt(String key, String secret) {
        try {
            var combined = Base64.getUrlDecoder().decode(key);
            if (combined.length <= GCM_IV_LENGTH) return "";
            var iv = new byte[GCM_IV_LENGTH];
            var payload = new byte[combined.length - GCM_IV_LENGTH];
            System.arraycopy(combined, 0, iv, 0, iv.length);
            System.arraycopy(combined, iv.length, payload, 0, payload.length);
            var cipher = Cipher.getInstance(AES_ALGORITHM);
            cipher.init(Cipher.DECRYPT_MODE, aesKey(secret), new GCMParameterSpec(GCM_TAG_LENGTH, iv));
            return new String(cipher.doFinal(payload), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static SecretKeySpec aesKey(String secret) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        return new SecretKeySpec(digest.digest(secret.getBytes(StandardCharsets.UTF_8)), "AES");
    }

    /** 校验令牌与邮箱是否匹配。 */
    public Mono<Boolean> verify(String email, String token) {
        if (email == null || email.isBlank() || token == null || token.isBlank()) {
            return Mono.just(false);
        }
        return secret().map(s -> constantEquals(sign(normalize(email), s), token.trim()));
    }

    /** 落库退订记录（幂等：已退订则不重复创建）。 */
    public Mono<Boolean> unsubscribe(String email, String source) {
        var normalized = normalize(email);
        if (normalized.isEmpty()) {
            return Mono.just(false);
        }
        return client.listAll(Unsubscribe.class, null, Sort.unsorted())
            .filter(u -> u.getSpec() != null && normalized.equals(normalize(u.getSpec().getEmail())))
            .collectList()
            .flatMap(existing -> {
                if (!existing.isEmpty()) {
                    return Mono.just(true);
                }
                var record = new Unsubscribe();
                var metadata = new Metadata();
                metadata.setName(java.util.UUID.randomUUID().toString());
                metadata.setCreationTimestamp(Instant.now());
                record.setMetadata(metadata);
                var spec = new Unsubscribe.UnsubscribeSpec();
                spec.setEmail(normalized);
                spec.setUnsubscribedAt(Instant.now().toString());
                spec.setSource(source == null || source.isBlank() ? "mail" : source);
                record.setSpec(spec);
                return client.create(record).thenReturn(true);
            })
            .onErrorResume(error -> {
                log.warn("退订落库失败: {}", error.toString());
                return Mono.just(false);
            });
    }

    /**
     * 某个邮箱是否已在退订名单（小写归一后精确比较）。
     *
     * <p>读取退订名单失败时向调用方抛错（fail-closed），绝不当成「未退订」继续发信或允许退订。</p>
     */
    public Mono<Boolean> isUnsubscribed(String email) {
        var normalized = normalize(email);
        if (normalized.isEmpty()) {
            return Mono.just(false);
        }
        return client.listAll(Unsubscribe.class, null, Sort.unsorted())
            .any(u -> u.getSpec() != null && normalized.equals(normalize(u.getSpec().getEmail())))
            .onErrorMap(this::unavailable);
    }

    /**
     * 全部退订邮箱（小写）集合，发信前排除。
     *
     * <p>无法确认退订名单时抛错并告警，发信/补发链路必须暂停而不是给可能已退订的人继续发信。</p>
     */
    public Mono<Set<String>> unsubscribedEmails() {
        return client.listAll(Unsubscribe.class, null, Sort.unsorted())
            .map(u -> u.getSpec() == null ? "" : normalize(u.getSpec().getEmail()))
            .filter(email -> !email.isEmpty())
            .<Set<String>>collect(LinkedHashSet::new, Set::add)
            .onErrorMap(this::unavailable);
    }

    private IllegalStateException unavailable(Throwable error) {
        log.error("读取退订名单失败，已暂停发信以避免向已退订者投递: {}", error.toString());
        return new IllegalStateException("无法确认退订名单，已暂停本次发信，请稍后重试（原因：" + error.getMessage() + "）", error);
    }

    private Mono<String> secret() {
        return secretStore.get();
    }

    private static String normalize(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    private static String sign(String email, String secret) {
        try {
            var mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            var raw = mac.doFinal(email.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder(raw.length * 2);
            for (var b : raw) {
                sb.append(String.format("%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("生成退订令牌失败", e);
        }
    }

    private static boolean constantEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }
}
