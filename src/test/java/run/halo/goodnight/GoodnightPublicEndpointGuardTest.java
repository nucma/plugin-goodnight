package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 公开端点守卫回归：
 * 1) 修改本人寄语先校验报名窗口再消费验证码（窗口关闭不得烧掉用户手里的码）；
 * 2) 退订提交前确认报名仍存在（后台删除报名后旧链接不得落退订记录）。
 */
class GoodnightPublicEndpointGuardTest {

    private static RateLimiterRegistry permissiveRegistry() {
        var limiter = RateLimiter.of("gn-guard-test",
            RateLimiterConfig.custom()
                .limitForPeriod(100)
                .limitRefreshPeriod(Duration.ofMinutes(1))
                .timeoutDuration(Duration.ZERO)
                .build());
        var registry = mock(RateLimiterRegistry.class);
        when(registry.rateLimiter(anyString(), any(RateLimiterConfig.class))).thenReturn(limiter);
        return registry;
    }

    private static GoodnightPublicEndpoint endpoint(ReactiveExtensionClient client,
            GoodnightSetting setting, VerificationCodeService codeService,
            UnsubscribeService unsubscribe) {
        return new GoodnightPublicEndpoint(client, setting, codeService, permissiveRegistry(),
            unsubscribe, mock(IpLocationService.class), mock(SignupReceiptMailService.class),
            mock(GoodnightSecretStore.class));
    }

    private static ServerRequest rateLimitedRequest() {
        var request = mock(ServerRequest.class);
        when(request.headers()).thenReturn(mock(ServerRequest.Headers.class));
        when(request.remoteAddress()).thenReturn(Optional.empty());
        when(request.exchange()).thenReturn(mock(ServerWebExchange.class));
        return request;
    }

    private static ServerResponse invoke(GoodnightPublicEndpoint endpoint, String method,
                                         ServerRequest request) throws Exception {
        var m = GoodnightPublicEndpoint.class.getDeclaredMethod(method, ServerRequest.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        var mono = (Mono<ServerResponse>) m.invoke(endpoint, request);
        var response = mono.block();
        assertNotNull(response);
        return response;
    }

    private static Signup signup(String name, String email) {
        var signup = new Signup();
        var md = new Metadata();
        md.setName(name);
        signup.setMetadata(md);
        var spec = new Signup.SignupSpec();
        spec.setEmail(email);
        spec.setWish("旧寄语");
        signup.setSpec(spec);
        return signup;
    }

    @Test
    void 修改寄语窗口已结束先拦窗口不消费验证码() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        var setting = mock(GoodnightSetting.class);
        var cfg = GoodnightSetting.defaults();
        cfg.setSignupEndAt("2020-01-01T00:00");
        when(setting.get()).thenReturn(Mono.just(cfg));
        var codes = mock(VerificationCodeService.class);
        var unsubscribe = mock(UnsubscribeService.class);
        var endpoint = endpoint(client, setting, codes, unsubscribe);

        var request = rateLimitedRequest();
        when(request.bodyToMono(GoodnightPublicEndpoint.WishUpdateRequest.class))
            .thenReturn(Mono.just(new GoodnightPublicEndpoint.WishUpdateRequest(
                "Me@QQ.com", "123456", "一".repeat(20))));

        var response = invoke(endpoint, "updateMyWish", request);

        assertEquals(403, response.statusCode().value(), "报名窗口已结束应返回 403");
        verify(codes, never()).verify(anyString(), anyString());
        verify(codes, never()).check(anyString(), anyString());
    }

    @Test
    void 修改寄语手动关闭报名时先拦窗口不消费验证码() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        var setting = mock(GoodnightSetting.class);
        var cfg = GoodnightSetting.defaults();
        cfg.setSignupOpen(false);
        when(setting.get()).thenReturn(Mono.just(cfg));
        var codes = mock(VerificationCodeService.class);
        var endpoint = endpoint(client, setting, codes, mock(UnsubscribeService.class));

        var request = rateLimitedRequest();
        when(request.bodyToMono(GoodnightPublicEndpoint.WishUpdateRequest.class))
            .thenReturn(Mono.just(new GoodnightPublicEndpoint.WishUpdateRequest(
                "me@qq.com", "123456", "一".repeat(20))));

        var response = invoke(endpoint, "updateMyWish", request);

        assertEquals(403, response.statusCode().value(), "后台关闭报名应返回 403");
        verifyNoInteractions(codes);
    }

    @Test
    void 修改寄语窗口内校验验证码后更新() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        var codes = mock(VerificationCodeService.class);
        when(codes.verify("x@qq.com", "123456")).thenReturn(true);
        var endpoint = endpoint(client, setting, codes, mock(UnsubscribeService.class));

        var signup = signup("s-1", "x@qq.com");
        when(client.listAll(eq(Signup.class), any(ListOptions.class), eq(Sort.unsorted())))
            .thenReturn(Flux.just(signup));
        when(client.update(signup)).thenReturn(Mono.just(signup));

        var request = rateLimitedRequest();
        var newWish = "新".repeat(20);
        when(request.bodyToMono(GoodnightPublicEndpoint.WishUpdateRequest.class))
            .thenReturn(Mono.just(new GoodnightPublicEndpoint.WishUpdateRequest(
                " X@QQ.com ", "123456", newWish)));

        var response = invoke(endpoint, "updateMyWish", request);

        assertEquals(200, response.statusCode().value());
        verify(codes).verify("x@qq.com", "123456");
        verify(client).update(signup);
        assertEquals(newWish, signup.getSpec().getWish());
    }

    @Test
    void 修改寄语报名记录已删除返回404且不消费验证码() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        when(client.listAll(eq(Signup.class), any(ListOptions.class), eq(Sort.unsorted())))
            .thenReturn(Flux.empty());
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        var codes = mock(VerificationCodeService.class);
        // 即使验证码本身有效，也不得在报名记录缺失时被消费
        when(codes.verify("gone@qq.com", "123456")).thenReturn(true);
        var endpoint = endpoint(client, setting, codes, mock(UnsubscribeService.class));

        var request = rateLimitedRequest();
        when(request.bodyToMono(GoodnightPublicEndpoint.WishUpdateRequest.class))
            .thenReturn(Mono.just(new GoodnightPublicEndpoint.WishUpdateRequest(
                "Gone@QQ.com", "123456", "新".repeat(20))));

        var response = invoke(endpoint, "updateMyWish", request);

        assertEquals(404, response.statusCode().value(), "报名记录不存在应返回 404");
        verify(codes, never()).verify(anyString(), anyString());
        verify(client, never()).update(any(Signup.class));
    }

    @Test
    void 修改寄语验证码错误时不更新记录且返回400() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        var signup = signup("s-kept", "wrong-code@qq.com");
        when(client.listAll(eq(Signup.class), any(ListOptions.class), eq(Sort.unsorted())))
            .thenReturn(Flux.just(signup));
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        var codes = mock(VerificationCodeService.class);
        when(codes.verify("wrong-code@qq.com", "000000")).thenReturn(false);
        var endpoint = endpoint(client, setting, codes, mock(UnsubscribeService.class));

        var request = rateLimitedRequest();
        when(request.bodyToMono(GoodnightPublicEndpoint.WishUpdateRequest.class))
            .thenReturn(Mono.just(new GoodnightPublicEndpoint.WishUpdateRequest(
                "wrong-code@qq.com", "000000", "新".repeat(20))));

        var response = invoke(endpoint, "updateMyWish", request);

        assertEquals(400, response.statusCode().value(), "验证码错误应返回 400");
        verify(client, never()).update(any(Signup.class));
        assertEquals("旧寄语", signup.getSpec().getWish(), "验证码校验失败不得改动记录");
    }

    @Test
    void 退订提交时报名已删除不落退订记录() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        when(client.listAll(eq(Signup.class), any(ListOptions.class), eq(Sort.unsorted())))
            .thenReturn(Flux.empty());
        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.resolveEmail("key-gone")).thenReturn(Mono.just("gone@qq.com"));
        var endpoint = endpoint(client, mock(GoodnightSetting.class),
            mock(VerificationCodeService.class), unsubscribe);

        var request = mock(ServerRequest.class);
        when(request.bodyToMono(Map.class)).thenReturn(Mono.just(Map.of("k", "key-gone")));

        var response = invoke(endpoint, "confirmUnsubscribe", request);

        assertEquals(400, response.statusCode().value(), "报名记录已删除时退订应被拒绝");
        verify(unsubscribe, never()).unsubscribe(anyString(), anyString());
    }

    @Test
    void 退订提交时报名仍存在正常落库() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        var signup = signup("s-keep", "keep@qq.com");
        when(client.listAll(eq(Signup.class), any(ListOptions.class), eq(Sort.unsorted())))
            .thenReturn(Flux.just(signup));
        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.resolveEmail("key-keep")).thenReturn(Mono.just("keep@qq.com"));
        when(unsubscribe.unsubscribe("keep@qq.com", "mail")).thenReturn(Mono.just(true));
        var endpoint = endpoint(client, mock(GoodnightSetting.class),
            mock(VerificationCodeService.class), unsubscribe);

        var request = mock(ServerRequest.class);
        when(request.bodyToMono(Map.class)).thenReturn(Mono.just(Map.of("k", "key-keep")));

        var response = invoke(endpoint, "confirmUnsubscribe", request);

        assertEquals(200, response.statusCode().value());
        verify(unsubscribe).unsubscribe("keep@qq.com", "mail");
    }

    @Test
    void 公开配置命中短TTL缓存且失效后重算() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        when(client.countBy(eq(Signup.class), isNull())).thenReturn(Mono.just(3L));
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        var endpoint = endpoint(client, setting,
            mock(VerificationCodeService.class), mock(UnsubscribeService.class));
        var request = rateLimitedRequest();

        assertEquals(200, invoke(endpoint, "getConfig", request).statusCode().value());
        assertEquals(200, invoke(endpoint, "getConfig", request).statusCode().value());
        verify(setting, times(1)).get();
        verify(client, times(1)).countBy(eq(Signup.class), isNull());

        var invalidate = GoodnightPublicEndpoint.class.getDeclaredMethod("invalidateCaches");
        invalidate.setAccessible(true);
        invalidate.invoke(endpoint);
        assertEquals(200, invoke(endpoint, "getConfig", request).statusCode().value());
        verify(setting, times(2)).get();
    }
}
