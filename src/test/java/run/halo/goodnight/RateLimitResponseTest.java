package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * IP 限流命中必须返回 429，不能冒泡成 500。
 * 曾经限流异常在 withRateLimit 内转成 TooManyRequestsException 往外抛，
 * 落在各端点 onErrorResume 的外层无法捕获，最终 500；前端只显示兜底的「发送失败」，
 * 用户误以为邮件系统坏了，实际只是短时间点了太多次。
 */
class RateLimitResponseTest {

    @Test
    void 限流命中返回429而非500() throws Exception {
        var config = RateLimiterConfig.custom()
            .limitForPeriod(1)
            .limitRefreshPeriod(Duration.ofMinutes(1))
            .timeoutDuration(Duration.ZERO)
            .build();
        var limiter = RateLimiter.of("gn-test-limit", config);
        assertTrue(limiter.acquirePermission(), "首次应放行");
        assertFalse(limiter.acquirePermission(), "第二次应被限流");

        var registry = mock(RateLimiterRegistry.class);
        when(registry.rateLimiter(anyString(), any(RateLimiterConfig.class))).thenReturn(limiter);

        var request = mock(ServerRequest.class);
        when(request.headers()).thenReturn(mock(ServerRequest.Headers.class));
        when(request.remoteAddress()).thenReturn(Optional.empty());
        var exchange = mock(ServerWebExchange.class);
        when(request.exchange()).thenReturn(exchange);

        var endpoint = new GoodnightPublicEndpoint(
            mock(run.halo.app.extension.ReactiveExtensionClient.class), mock(GoodnightSetting.class),
            mock(VerificationCodeService.class), registry,
            mock(UnsubscribeService.class), mock(IpLocationService.class),
            mock(SignupReceiptMailService.class), mock(GoodnightSecretStore.class));

        // 用反射拿 withRateLimit，注入一个必定放行的 source，限流由 limiter 拒绝
        Method m = GoodnightPublicEndpoint.class.getDeclaredMethod(
            "withRateLimit", ServerRequest.class, Mono.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        Mono<org.springframework.web.reactive.function.server.ServerResponse> result =
            (Mono<org.springframework.web.reactive.function.server.ServerResponse>)
                m.invoke(endpoint, request, Mono.just(org.springframework.web.reactive.function.server.ServerResponse.ok().build()));
        var response = result.block();
        assertNotNull(response);
        assertEquals(429, response.statusCode().value(), "限流必须是 429，不能是 500");
    }
}
