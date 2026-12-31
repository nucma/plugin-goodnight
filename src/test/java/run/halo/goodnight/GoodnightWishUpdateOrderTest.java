package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.web.reactive.function.server.EntityResponse;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 修改本人寄语的校验顺序回归（独立于实现的验收用例）：
 * 固定顺序应为 参数校验(400) → 报名窗口(403) → 查报名记录(404) → 消费验证码(400) → 更新(200)。
 * 关键点：窗口关闭不得查库/烧码；记录缺失不得烧码；验证码失败不得改记录；成功只验码一次。
 */
class GoodnightWishUpdateOrderTest {

    private static final String EMAIL = "x@qq.com";
    private static final String CODE = "246810";
    private static final String NEW_WISH = "新".repeat(20);

    private static RateLimiterRegistry permissiveRegistry() {
        var limiter = RateLimiter.of("gn-wish-order-test",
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
            GoodnightSetting setting, VerificationCodeService codeService) {
        return new GoodnightPublicEndpoint(client, setting, codeService, permissiveRegistry(),
            mock(UnsubscribeService.class), mock(IpLocationService.class),
            mock(SignupReceiptMailService.class), mock(GoodnightSecretStore.class));
    }

    private static ServerRequest requestFor(GoodnightPublicEndpoint.WishUpdateRequest body) {
        var request = mock(ServerRequest.class);
        when(request.headers()).thenReturn(mock(ServerRequest.Headers.class));
        when(request.remoteAddress()).thenReturn(Optional.empty());
        when(request.exchange()).thenReturn(mock(ServerWebExchange.class));
        when(request.bodyToMono(GoodnightPublicEndpoint.WishUpdateRequest.class))
            .thenReturn(Mono.just(body));
        return request;
    }

    @SuppressWarnings("unchecked")
    private static Mono<ServerResponse> mono(GoodnightPublicEndpoint endpoint,
                                             ServerRequest request) throws Exception {
        Method m = GoodnightPublicEndpoint.class.getDeclaredMethod(
            "updateMyWish", ServerRequest.class);
        m.setAccessible(true);
        return (Mono<ServerResponse>) m.invoke(endpoint, request);
    }

    private static ServerResponse invoke(GoodnightPublicEndpoint endpoint, ServerRequest request)
            throws Exception {
        var response = mono(endpoint, request).block();
        assertNotNull(response);
        return response;
    }

    private static Signup signup(String name, String email, String wish) {
        var signup = new Signup();
        var md = new Metadata();
        md.setName(name);
        signup.setMetadata(md);
        var spec = new Signup.SignupSpec();
        spec.setEmail(email);
        spec.setWish(wish);
        signup.setSpec(spec);
        return signup;
    }

    @Test
    void 窗口已结束时返回403且不查库不验码() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        var setting = mock(GoodnightSetting.class);
        var cfg = GoodnightSetting.defaults();
        cfg.setSignupEndAt("2020-01-01T00:00");
        when(setting.get()).thenReturn(Mono.just(cfg));
        var codes = mock(VerificationCodeService.class);
        var endpoint = endpoint(client, setting, codes);

        var response = invoke(endpoint, requestFor(
            new GoodnightPublicEndpoint.WishUpdateRequest(EMAIL, CODE, NEW_WISH)));

        assertEquals(403, response.statusCode().value(), "窗口已结束应返回 403");
        verify(client, never()).listAll(any(), any(), any());
        verify(client, never()).update(any());
        verifyNoInteractions(codes);
        var body = (GoodnightPublicEndpoint.ErrorResponse) ((EntityResponse<?>) response).entity();
        assertTrue(body.message().contains("结束"), body.message());
    }

    @Test
    void 后台手动关闭报名时返回403且不查库不验码() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        var setting = mock(GoodnightSetting.class);
        var cfg = GoodnightSetting.defaults();
        cfg.setSignupOpen(false);
        when(setting.get()).thenReturn(Mono.just(cfg));
        var codes = mock(VerificationCodeService.class);
        var endpoint = endpoint(client, setting, codes);

        var response = invoke(endpoint, requestFor(
            new GoodnightPublicEndpoint.WishUpdateRequest(EMAIL, CODE, NEW_WISH)));

        assertEquals(403, response.statusCode().value(), "后台关闭报名应返回 403");
        verify(client, never()).listAll(any(), any(), any());
        verify(client, never()).update(any());
        verifyNoInteractions(codes);
    }

    @Test
    void 报名记录缺失时返回404且不验码不更新() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        when(client.listAll(eq(Signup.class), any(ListOptions.class), eq(Sort.unsorted())))
            .thenReturn(Flux.empty());
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        var codes = mock(VerificationCodeService.class);
        // 即使码本身有效，记录不存在也不得消费它
        when(codes.verify(EMAIL, CODE)).thenReturn(true);
        var endpoint = endpoint(client, setting, codes);

        var response = invoke(endpoint, requestFor(
            new GoodnightPublicEndpoint.WishUpdateRequest(" X@QQ.com ", CODE, NEW_WISH)));

        assertEquals(404, response.statusCode().value(), "记录缺失应返回 404");
        verify(client).listAll(eq(Signup.class), any(ListOptions.class), eq(Sort.unsorted()));
        verify(codes, never()).verify(anyString(), anyString());
        verify(codes, never()).check(anyString(), anyString());
        verify(client, never()).update(any());
        var body = (GoodnightPublicEndpoint.ErrorResponse) ((EntityResponse<?>) response).entity();
        assertEquals("该邮箱没有报名记录", body.message());
    }

    @Test
    void 参数非法时返回400且不读配置不查库不验码() throws Exception {
        List<GoodnightPublicEndpoint.WishUpdateRequest> invalid = List.of(
            new GoodnightPublicEndpoint.WishUpdateRequest("not-an-email", CODE, NEW_WISH),
            new GoodnightPublicEndpoint.WishUpdateRequest(null, CODE, NEW_WISH),
            new GoodnightPublicEndpoint.WishUpdateRequest(EMAIL, CODE, "太短了"),
            new GoodnightPublicEndpoint.WishUpdateRequest(EMAIL, CODE, null),
            new GoodnightPublicEndpoint.WishUpdateRequest(
                EMAIL, CODE, "一".repeat(GoodnightPublicEndpoint.WISH_MAX + 1)));
        for (var body : invalid) {
            var client = mock(ReactiveExtensionClient.class);
            var setting = mock(GoodnightSetting.class);
            when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
            var codes = mock(VerificationCodeService.class);
            var endpoint = endpoint(client, setting, codes);

            var response = invoke(endpoint, requestFor(body));

            assertEquals(400, response.statusCode().value(), "参数非法应返回 400: " + body);
            verify(setting, never()).get();
            verify(client, never()).listAll(any(), any(), any());
            verify(client, never()).update(any());
            verifyNoInteractions(codes);
        }
    }

    @Test
    void 修改成功时顺序为查记录后验码且验码只一次() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        var codes = mock(VerificationCodeService.class);
        when(codes.verify(EMAIL, CODE)).thenReturn(true);
        var endpoint = endpoint(client, setting, codes);

        var signup = signup("s-ok", EMAIL, "旧寄语");
        when(client.listAll(eq(Signup.class), any(ListOptions.class), eq(Sort.unsorted())))
            .thenReturn(Flux.just(signup));
        when(client.update(signup)).thenReturn(Mono.just(signup));

        var response = invoke(endpoint, requestFor(
            new GoodnightPublicEndpoint.WishUpdateRequest(" X@QQ.com ", CODE, NEW_WISH)));

        assertEquals(200, response.statusCode().value());
        var body = (GoodnightPublicEndpoint.WishView) ((EntityResponse<?>) response).entity();
        assertEquals(NEW_WISH, body.wish(), "响应应回显新寄语");
        assertTrue(body.editable(), "窗口内应标记可修改");
        assertEquals(NEW_WISH, signup.getSpec().getWish(), "记录应写入新寄语（已 trim）");
        verify(codes, times(1)).verify(EMAIL, CODE);
        verify(codes, never()).check(anyString(), anyString());
        verify(client, times(1)).update(signup);

        // 写入顺序：先查报名记录 → 再消费验证码 → 最后更新记录
        var order = inOrder(client, codes);
        order.verify(client).listAll(eq(Signup.class), any(ListOptions.class), eq(Sort.unsorted()));
        order.verify(codes).verify(EMAIL, CODE);
        order.verify(client).update(signup);
    }

    @Test
    void 验证码错误时返回400且不更新记录() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        var codes = mock(VerificationCodeService.class);
        when(codes.verify(EMAIL, CODE)).thenReturn(false);
        var endpoint = endpoint(client, setting, codes);

        var signup = signup("s-bad-code", EMAIL, "旧寄语");
        when(client.listAll(eq(Signup.class), any(ListOptions.class), eq(Sort.unsorted())))
            .thenReturn(Flux.just(signup));

        var response = invoke(endpoint, requestFor(
            new GoodnightPublicEndpoint.WishUpdateRequest(EMAIL, CODE, NEW_WISH)));

        assertEquals(400, response.statusCode().value(), "验证码错误应返回 400");
        var body = (GoodnightPublicEndpoint.ErrorResponse) ((EntityResponse<?>) response).entity();
        assertEquals("验证码错误或已过期，请重新获取", body.message());
        verify(codes, times(1)).verify(EMAIL, CODE);
        verify(client, never()).update(any());
        assertEquals("旧寄语", signup.getSpec().getWish(), "验码失败不得改动记录");
    }

    @Test
    void 配置读取为空时按窗口开放继续查库并完成修改() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.empty());
        var codes = mock(VerificationCodeService.class);
        when(codes.verify(EMAIL, CODE)).thenReturn(true);
        var endpoint = endpoint(client, setting, codes);
        var signup = signup("s-default-cfg", EMAIL, "旧寄语");
        when(client.listAll(eq(Signup.class), any(ListOptions.class), eq(Sort.unsorted())))
            .thenReturn(Flux.just(signup));
        when(client.update(signup)).thenReturn(Mono.just(signup));

        var response = invoke(endpoint, requestFor(
            new GoodnightPublicEndpoint.WishUpdateRequest(EMAIL, CODE, NEW_WISH)));

        assertEquals(200, response.statusCode().value(),
            "配置读不到时与报名校验口径一致：按默认（开放）放行");
        assertEquals(NEW_WISH, signup.getSpec().getWish());
    }

    @Test
    void 更新记录抛错时错误向上抛出不会伪装成200() throws Exception {
        var client = mock(ReactiveExtensionClient.class);
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        var codes = mock(VerificationCodeService.class);
        when(codes.verify(EMAIL, CODE)).thenReturn(true);
        var endpoint = endpoint(client, setting, codes);
        var signup = signup("s-conflict", EMAIL, "旧寄语");
        when(client.listAll(eq(Signup.class), any(ListOptions.class), eq(Sort.unsorted())))
            .thenReturn(Flux.just(signup));
        when(client.update(signup)).thenReturn(Mono.error(new IllegalStateException("conflict")));

        var thrown = assertThrows(IllegalStateException.class,
            () -> mono(endpoint, requestFor(
                new GoodnightPublicEndpoint.WishUpdateRequest(EMAIL, CODE, NEW_WISH))).block());

        assertEquals("conflict", thrown.getMessage());
        verify(codes, times(1)).verify(EMAIL, CODE);
    }
}
