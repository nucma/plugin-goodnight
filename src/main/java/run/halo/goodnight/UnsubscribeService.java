package run.halo.goodnight;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 退订服务：令牌签名/校验、退订落库、退订名单读取。
 *
 * <p>令牌是邮箱的 HMAC-SHA256 签名（密钥来自设置 unsubscribeSecret，缺省用固定兜底值），
 * 不依赖登录会话，邮件链接可直接打开确认页。校验时按邮箱重算并常量时间比较，
 * 防止篡改邮箱退订他人。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UnsubscribeService {

    /** 未配置密钥时的兜底值；后台设置可覆盖，改密钥会使旧链接失效（可接受）。 */
    private static final String DEFAULT_SECRET = "nucma-goodnight-unsubscribe-2026";
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final ReactiveExtensionClient client;
    private final GoodnightSetting setting;

    /** 生成退订令牌。 */
    public Mono<String> token(String email) {
        return secret().map(s -> sign(normalize(email), s));
    }

    /** 生成邮件页底的退订链接（含邮箱与签名令牌）。baseUrl 为空时用站点默认地址。 */
    public Mono<String> unsubscribeUrl(String email, String baseUrl) {
        var root = baseUrl == null || baseUrl.isBlank()
            ? "https://nucma.cn" : baseUrl.replaceAll("/+$", "");
        var path = "/apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/unsubscribe";
        try {
            var encoded = java.net.URLEncoder.encode(normalize(email), StandardCharsets.UTF_8);
            return token(email).map(token -> root + path + "?email=" + encoded + "&token=" + token);
        } catch (Exception e) {
            return Mono.just(root + path);
        }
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
        return client.listAll(Unsubscribe.class, null, null)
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

    /** 全部退订邮箱（小写）集合，发信前排除。 */
    public Mono<Set<String>> unsubscribedEmails() {
        return client.listAll(Unsubscribe.class, null, null)
            .map(u -> u.getSpec() == null ? "" : normalize(u.getSpec().getEmail()))
            .filter(email -> !email.isEmpty())
            .<Set<String>>collect(LinkedHashSet::new, Set::add)
            .onErrorReturn(new LinkedHashSet<String>());
    }

    private Mono<String> secret() {
        return setting.get().map(cfg -> {
            var s = cfg.getUnsubscribeSecret();
            return s == null || s.isBlank() ? DEFAULT_SECRET : s;
        }).defaultIfEmpty(DEFAULT_SECRET).onErrorReturn(DEFAULT_SECRET);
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
