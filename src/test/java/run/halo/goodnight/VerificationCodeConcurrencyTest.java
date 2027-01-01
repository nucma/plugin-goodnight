package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;

/**
 * 验证码发码的并发占位与失败回滚回归（独立于实现的验收用例）：
 * 1) 同一邮箱并发抢位只允许一个请求进入投递，其余必须 THROTTLED，且被限流者不得改写时间戳；
 * 2) 不同邮箱互不影响，大小写归一后共享同一限流槽；
 * 3) 冷却边界：59 秒内拒绝、61 秒后放行（方向写反会红）；
 * 4) 投递失败只回滚本次码与本次时间戳，不误删后来者占位、不误删此前已发出的旧码。
 */
class VerificationCodeConcurrencyTest {

    private static VerificationCodeService service(SmtpMailService smtp, HaloMailService haloMail) {
        return new VerificationCodeService(
            mock(NotificationCenter.class),
            mock(NotificationReasonEmitter.class),
            smtp,
            haloMail);
    }

    private static VerificationCodeService service(SmtpMailService smtp) {
        return service(smtp, mock(HaloMailService.class));
    }

    private static SmtpMailService alwaysSentSmtp() {
        var smtp = mock(SmtpMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(MailOutcome.SENT));
        return smtp;
    }

    @Test
    void 同一邮箱八路并发发码仅一个请求成功且其余全部THROTTLED() throws Exception {
        var smtp = alwaysSentSmtp();
        var service = service(smtp);
        var threads = 8;
        var pool = Executors.newFixedThreadPool(threads);
        try {
            for (var round = 0; round < 6; round++) {
                var email = "barrier-race-" + round + "@qq.com";
                // CyclicBarrier：所有线程都就绪后才同时放行，确保真的并发抢同一个 key
                var barrier = new CyclicBarrier(threads);
                var futures = new ArrayList<Future<VerificationCodeService.SendOutcome>>();
                for (var i = 0; i < threads; i++) {
                    Callable<VerificationCodeService.SendOutcome> attempt = () -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        return service.sendCode(email).block();
                    };
                    futures.add(pool.submit(attempt));
                }
                int sent = 0;
                int throttled = 0;
                for (var f : futures) {
                    var outcome = f.get(10, TimeUnit.SECONDS);
                    if (outcome == VerificationCodeService.SendOutcome.SENT) {
                        sent++;
                    } else if (outcome == VerificationCodeService.SendOutcome.THROTTLED) {
                        throttled++;
                    }
                }
                assertEquals(1, sent, "同邮箱并发只允许一个请求占位成功: round " + round);
                assertEquals(threads - 1, throttled, "其余并发请求应全部 THROTTLED: round " + round);
                assertNotNull(lastSent(service, email), "占位成功应写入限流时间戳: round " + round);
            }
            verify(smtp, times(6)).sendOne(anyString(), anyString(), anyString(), any());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void 限流冷却期内的并发请求不得改写已占位的时间戳() throws Exception {
        var smtp = alwaysSentSmtp();
        var service = service(smtp);
        var email = "frozen-slot@qq.com";
        assertEquals(VerificationCodeService.SendOutcome.SENT, service.sendCode(email).block());
        var first = lastSent(service, email);
        assertNotNull(first, "首次成功应写入时间戳");

        var threads = 8;
        var pool = Executors.newFixedThreadPool(threads);
        try {
            var barrier = new CyclicBarrier(threads);
            var futures = new ArrayList<Future<VerificationCodeService.SendOutcome>>();
            for (var i = 0; i < threads; i++) {
                Callable<VerificationCodeService.SendOutcome> attempt = () -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return service.sendCode(email).block();
                };
                futures.add(pool.submit(attempt));
            }
            for (var f : futures) {
                assertEquals(VerificationCodeService.SendOutcome.THROTTLED,
                    f.get(10, TimeUnit.SECONDS), "冷却期内并发请求应全部被限流");
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(first, lastSent(service, email), "被限流的并发请求不得顺延冷却期");
        verify(smtp, times(1)).sendOne(anyString(), anyString(), anyString(), any());
    }

    @Test
    void 不同邮箱并发发码互不影响() throws Exception {
        var smtp = alwaysSentSmtp();
        var service = service(smtp);
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<VerificationCodeService.SendOutcome> a = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return service.sendCode("alpha@qq.com").block();
            };
            Callable<VerificationCodeService.SendOutcome> b = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return service.sendCode("beta@qq.com").block();
            };
            var fa = pool.submit(a);
            var fb = pool.submit(b);
            assertEquals(VerificationCodeService.SendOutcome.SENT, fa.get(10, TimeUnit.SECONDS),
                "邮箱 A 不应被邮箱 B 的并发请求影响");
            assertEquals(VerificationCodeService.SendOutcome.SENT, fb.get(10, TimeUnit.SECONDS),
                "邮箱 B 不应被邮箱 A 的并发请求影响");
        } finally {
            pool.shutdownNow();
        }
        verify(smtp, times(2)).sendOne(anyString(), anyString(), anyString(), any());
    }

    @Test
    void 邮箱大小写归一后共享同一限流槽() {
        var smtp = alwaysSentSmtp();
        var service = service(smtp);
        assertEquals(VerificationCodeService.SendOutcome.SENT,
            service.sendCode("Mixed.Case@QQ.com").block());
        assertEquals(VerificationCodeService.SendOutcome.THROTTLED,
            service.sendCode("  mixed.case@qq.com ").block(),
            "大写/空格归一后应命中同一限流占位");
        verify(smtp, times(1)).sendOne(anyString(), anyString(), anyString(), any());
    }

    @Test
    void 冷却边界内59秒仍限流而61秒后放行() throws Exception {
        var smtp = alwaysSentSmtp();
        var service = service(smtp);
        var email = "cooldown-edge@qq.com";

        setLastSent(service, email, Instant.now().minusSeconds(59));
        assertEquals(VerificationCodeService.SendOutcome.THROTTLED,
            service.sendCode(email).block(), "59 秒（冷却期内）应拒绝");

        setLastSent(service, email, Instant.now().minusSeconds(61));
        assertEquals(VerificationCodeService.SendOutcome.SENT,
            service.sendCode(email).block(), "61 秒（冷却期外）应放行");
        verify(smtp, times(1)).sendOne(anyString(), anyString(), anyString(), any());
    }

    @Test
    void 投递失败回滚后可立即重发且重发占位生效() throws Exception {
        var smtp = mock(SmtpMailService.class);
        var haloMail = mock(HaloMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.error(new RuntimeException("SMTP down")))
            .thenReturn(Mono.just(MailOutcome.SENT));
        when(haloMail.send(anyString(), anyString(), anyString())).thenReturn(Mono.just(MailOutcome.NOT_CONFIGURED));
        var service = service(smtp, haloMail);
        var email = "retry-after-fail@qq.com";

        assertEquals(VerificationCodeService.SendOutcome.FAILED, service.sendCode(email).block());
        assertNull(lastSent(service, email), "失败回滚应移除本次占位，不能留下无效冷却");
        assertTrue(entries(service, email).isEmpty(), "失败回滚应移除本次生成的码");

        assertEquals(VerificationCodeService.SendOutcome.SENT, service.sendCode(email).block(),
            "回滚后同邮箱应可立即重发");
        var afterRetry = lastSent(service, email);
        assertNotNull(afterRetry, "重发成功应重新占位");

        assertEquals(VerificationCodeService.SendOutcome.THROTTLED, service.sendCode(email).block(),
            "第一次失败的回滚不得连带破坏第二次的占位");
        assertEquals(afterRetry, lastSent(service, email), "被限流请求不得改写重发写入的时间戳");
        verify(smtp, times(2)).sendOne(anyString(), anyString(), anyString(), any());
    }

    @Test
    void 投递失败不误删后来者写入的新占位且只回滚本次新码() throws Exception {
        var smtp = mock(SmtpMailService.class);
        var haloMail = mock(HaloMailService.class);
        var sink = Sinks.<MailOutcome>one();
        var entered = new CountDownLatch(1);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any()))
            .thenReturn(sink.asMono().doOnSubscribe(s -> entered.countDown()));
        when(haloMail.send(anyString(), anyString(), anyString())).thenReturn(Mono.just(MailOutcome.NOT_CONFIGURED));
        var service = service(smtp, haloMail);
        var email = "late-rollback@qq.com";
        // 此前已发出、仍在有效期内的旧码：失败回滚不得误删
        service.putCode(email, "135790", Instant.now().plusSeconds(600));

        var future = service.sendCode(email)
            .subscribeOn(Schedulers.boundedElastic())
            .toFuture();
        assertTrue(entered.await(5, TimeUnit.SECONDS), "应进入投递阶段");

        // 模拟：本次投递耗时超过 60 秒，期间另一请求已写入更新的时间戳
        var newer = Instant.now().plusSeconds(120);
        setLastSent(service, email, newer);
        sink.tryEmitError(new RuntimeException("SMTP timeout"));

        assertEquals(VerificationCodeService.SendOutcome.FAILED,
            future.get(10, TimeUnit.SECONDS), "投递异常应返回 FAILED");
        assertEquals(newer, lastSent(service, email),
            "两参 remove(key, now) 不得误删后来者写入的新占位");

        var subject = ArgumentCaptor.forClass(String.class);
        var body = ArgumentCaptor.forClass(String.class);
        verify(smtp).sendOne(eq(email), subject.capture(), body.capture(), any());
        var matcher = Pattern.compile("(\\d{6})").matcher(body.getValue());
        assertTrue(matcher.find(), "正文应含本次生成的 6 位码");
        var failedCode = matcher.group(1);

        var remaining = entries(service, email);
        assertEquals(1, remaining.size(), "应只移除本次新建的条目，旧条目保留");
        assertEquals("135790", remaining.get(0).code(), "此前已发出的旧码不得被回滚");
        assertTrue(service.check(email, "135790"), "旧码仍应可校验");
        if (!"135790".equals(failedCode)) {
            assertFalse(service.check(email, failedCode), "本次失败的码应被回滚");
        }
    }

    @SuppressWarnings("unchecked")
    private static Instant lastSent(VerificationCodeService service, String email) throws Exception {
        var field = VerificationCodeService.class.getDeclaredField("lastSent");
        field.setAccessible(true);
        var map = (java.util.Map<String, Instant>) field.get(service);
        return map.get(email);
    }

    @SuppressWarnings("unchecked")
    private static void setLastSent(VerificationCodeService service, String email, Instant value)
        throws Exception {
        var field = VerificationCodeService.class.getDeclaredField("lastSent");
        field.setAccessible(true);
        ((java.util.Map<String, Instant>) field.get(service)).put(email, value);
    }

    @SuppressWarnings("unchecked")
    private static java.util.List<VerificationCodeService.CodeEntry> entries(
            VerificationCodeService service, String email) throws Exception {
        var field = VerificationCodeService.class.getDeclaredField("codes");
        field.setAccessible(true);
        var map = (java.util.Map<String,
            java.util.List<VerificationCodeService.CodeEntry>>) field.get(service);
        return map.getOrDefault(email, java.util.List.of());
    }
}
