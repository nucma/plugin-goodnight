package run.halo.goodnight;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

/** 退订/候补签名密钥：自动生成随机密钥存 Halo Secret，且失败时 fail-closed。 */
class GoodnightSecretStoreTest {

    @Test
    void generatesRandomSecretStoredInHaloSecret() {
        var client = mock(ReactiveExtensionClient.class);
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        var stored = new AtomicReference<Secret>();
        when(client.fetch(Secret.class, GoodnightSecretStore.SECRET_NAME))
            .thenAnswer(inv -> Mono.justOrEmpty(stored.get()));
        when(client.create(any(Secret.class))).thenAnswer(inv -> {
            var created = (Secret) inv.getArgument(0);
            stored.set(created);
            return Mono.just(created);
        });

        var store = new GoodnightSecretStore(client, setting);
        var first = store.get().block();
        var second = store.get().block();
        assertThat(first).isNotNull().hasSizeGreaterThanOrEqualTo(43);
        assertThat(first).isEqualTo(second);
        assertThat(first).isNotEqualTo("nucma-goodnight-unsubscribe-2026")
            .isNotEqualTo("nucma-goodnight-waitlist-2026");
        assertThat(Base64.getUrlDecoder().decode(first).length).isGreaterThanOrEqualTo(32);
    }

    @Test
    void failsClosedWhenSecretCannotBeCreated() {
        var client = mock(ReactiveExtensionClient.class);
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        when(client.fetch(Secret.class, GoodnightSecretStore.SECRET_NAME))
            .thenReturn(Mono.error(new IllegalStateException("secret store unavailable")));

        var store = new GoodnightSecretStore(client, setting);
        assertThatThrownBy(() -> store.get().block())
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void hardcodedLegacySecretCannotForgeUnsubscribeToken() {
        var client = mock(ReactiveExtensionClient.class);
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        var stored = new AtomicReference<Secret>();
        when(client.fetch(Secret.class, GoodnightSecretStore.SECRET_NAME))
            .thenAnswer(inv -> Mono.justOrEmpty(stored.get()));
        when(client.create(any(Secret.class))).thenAnswer(inv -> {
            var created = (Secret) inv.getArgument(0);
            stored.set(created);
            return Mono.just(created);
        });

        var unsubscribe = new UnsubscribeService(client, setting, new GoodnightSecretStore(client, setting));
        var forged = unsubscribe.token("victim@qq.com").block();
        assertThat(forged).isNotNull();
        // 用旧源码硬编码密钥签出的令牌必须校验失败
        var legacyToken = signWith("victim@qq.com", "nucma-goodnight-unsubscribe-2026");
        assertThat(Boolean.TRUE.equals(unsubscribe.verify("victim@qq.com", legacyToken).block())).isFalse();
        assertThat(Boolean.TRUE.equals(unsubscribe.verify("victim@qq.com", forged).block())).isTrue();
    }

    private static String signWith(String email, String secret) {
        try {
            var mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal(email.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder(raw.length * 2);
            for (byte b : raw) {
                sb.append(String.format("%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
