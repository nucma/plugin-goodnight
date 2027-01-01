package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;

/** 发码三态与失败回滚单测。 */
class VerificationCodeServiceTest {

    private VerificationCodeService service(SmtpMailService smtp, HaloMailService haloMail) {
        return new VerificationCodeService(
            mock(NotificationCenter.class),
            mock(NotificationReasonEmitter.class),
            smtp,
            haloMail);
    }

    private VerificationCodeService service(SmtpMailService smtp) {
        return service(smtp, mock(HaloMailService.class));
    }

    @Test
    void 投递失败返回FAILED且可立即重试() {
        var smtp = mock(SmtpMailService.class);
        var haloMail = mock(HaloMailService.class);
        // 独立 SMTP 第一次抛错、第二次成功；Halo 邮箱配置层不可用
        when(smtp.sendOne(anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.error(new RuntimeException("SMTP down")))
            .thenReturn(Mono.just(MailOutcome.SENT));
        when(haloMail.send(anyString(), anyString(), anyString())).thenReturn(Mono.just(MailOutcome.NOT_CONFIGURED));
        var service = service(smtp, haloMail);

        assertEquals(VerificationCodeService.SendOutcome.FAILED,
            service.sendCode("AA@QQ.com", "某大学", "某大学校墙联盟").block(), "投递失败应返回 FAILED，不是「太频繁」");
        // 失败回滚后再次发码不应被 60 秒限流挡住
        assertEquals(VerificationCodeService.SendOutcome.SENT,
            service.sendCode("aa@qq.com", "某大学", "某大学校墙联盟").block(), "大小写不同的同邮箱应立即可重试");
    }

    @Test
    void 验证码写进邮件标题() {
        var smtp = mock(SmtpMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.just(MailOutcome.SENT));
        var service = service(smtp);

        assertEquals(VerificationCodeService.SendOutcome.SENT,
            service.sendCode("subject-code@qq.com", "某大学", "某大学校墙联盟").block());

        var subject = ArgumentCaptor.forClass(String.class);
        var body = ArgumentCaptor.forClass(String.class);
        verify(smtp).sendOne(eq("subject-code@qq.com"), subject.capture(), body.capture(), any());
        assertFalse(subject.getValue().matches(".*\\d{6}.*"),
            "验证码不进标题（HALO-176）：通知栏预览不应暴露验证码");
        assertTrue(body.getValue().matches("(?s).*\\d{6}.*"), "正文应含 6 位验证码");
    }

    @Test
    void SMTP未配置时复用Halo邮箱发原样HTML不走通知中心() {
        // 回归防护：0.0.35 曾误删 HaloMailService 中间层，导致未配独立 SMTP 时
        // 直接掉到通知中心模板，邮件带模板尾巴、正文被改写。
        var smtp = mock(SmtpMailService.class);
        var haloMail = mock(HaloMailService.class);
        var center = mock(NotificationCenter.class);
        var emitter = mock(NotificationReasonEmitter.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(MailOutcome.NOT_CONFIGURED));
        when(haloMail.send(anyString(), anyString(), anyString())).thenReturn(Mono.just(MailOutcome.SENT));
        var service = new VerificationCodeService(center, emitter, smtp, haloMail);

        assertEquals(VerificationCodeService.SendOutcome.SENT,
            service.sendCode("halo@qq.com", "某大学", "某校墙联盟").block());
        // 走到了 Halo 邮箱配置层
        var html = ArgumentCaptor.forClass(String.class);
        verify(haloMail).send(eq("halo@qq.com"), anyString(), html.capture());
        assertTrue(html.getValue().contains("某校墙联盟"), "原样 HTML 应带校墙名署名");
        // 没有惊动通知中心（通知中心模板会改写正文、带尾巴）
        verifyNoInteractions(center, emitter);
    }

    @Test
    void 限流内重复发码返回THROTTLED() {
        var smtp = mock(SmtpMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.just(MailOutcome.SENT));
        var service = service(smtp);
        assertEquals(VerificationCodeService.SendOutcome.SENT, service.sendCode("x@qq.com").block());
        assertEquals(VerificationCodeService.SendOutcome.THROTTLED,
            service.sendCode("x@qq.com").block(), "60 秒内重发应返回 THROTTLED");
    }

    @Test
    void 快速发码在邮件投递未结束时先返回SENT() {
        var smtp = mock(SmtpMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.never());
        var service = service(smtp, mock(HaloMailService.class));
        var started = System.nanoTime();
        var outcome = assertTimeoutPreemptively(java.time.Duration.ofSeconds(6),
            () -> service.sendCodeFast("slow@qq.com", "某大学", "某校墙").block());
        assertEquals(VerificationCodeService.SendOutcome.SENT, outcome);
        var elapsedMs = (System.nanoTime() - started) / 1_000_000;
        assertTrue(elapsedMs < 4000, "弹窗发码最多等待约 2 秒，实际 " + elapsedMs + "ms");
    }

    @Test
    void 快速发码立即返回限流与明确失败() {
        var smtp = mock(SmtpMailService.class);
        var halo = mock(HaloMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(MailOutcome.SENT));
        var service = service(smtp, halo);
        assertEquals(VerificationCodeService.SendOutcome.SENT,
            service.sendCodeFast("fast@qq.com", null, null).block());
        assertEquals(VerificationCodeService.SendOutcome.THROTTLED,
            service.sendCodeFast("fast@qq.com", null, null).block(), "60 秒内冷却应立即返回限流");

        when(smtp.sendOne(anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.error(new RuntimeException("smtp down")));
        when(halo.send(anyString(), anyString(), anyString())).thenReturn(Mono.just(MailOutcome.NOT_CONFIGURED));
        assertEquals(VerificationCodeService.SendOutcome.FAILED,
            service.sendCodeFast("bad@qq.com", null, null).block(), "投递明确失败应快速返回 FAILED");
    }
    @Test
    void 模板按位灌入验证码且无残留占位符() {
        var html = VerificationCodeService.renderCodeHtml("172664", "重庆市第八中学校");
        assertFalse(html.contains("{{"), "占位符应全部替换干净");
        assertTrue(html.contains("重庆市第八中学校"), "署名应带上所属校墙");
        assertTrue(html.contains("172664"), "预文本应含完整验证码");
        for (var d : "172664".toCharArray()) {
            assertTrue(html.contains(">" + d + "</td>"), "六格应逐位渲染: " + d);
        }
    }

    @Test
    void 只读查询不消费验证码而修改会消费() {
        var smtp = mock(SmtpMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(MailOutcome.SENT));
        var service = service(smtp);
        var email = "check-then-update@qq.com";
        assertEquals(VerificationCodeService.SendOutcome.SENT, service.sendCode(email).block());

        var subject = ArgumentCaptor.forClass(String.class);
        var body = ArgumentCaptor.forClass(String.class);
        verify(smtp).sendOne(eq(email), subject.capture(), body.capture(), any());
        // 验证码不再进标题（HALO-176），改从正文取
        assertFalse(subject.getValue().matches(".*\\d{6}.*"), "邮件标题不应包含验证码");
        var m = java.util.regex.Pattern.compile("(\\d{6})").matcher(body.getValue());
        assertTrue(m.find(), "邮件正文应含 6 位验证码");
        var code = m.group(1);

        // 查询不消费：连续两次 check 都应通过（先查后改的同码场景）
        assertTrue(service.check(email, code), "第一次查询应通过");
        assertTrue(service.check(email, code), "第二次查询仍应通过（不消费）");
        // 修改消费：verify 通过后码失效
        assertTrue(service.verify(email, code), "修改校验应通过");
        assertFalse(service.check(email, code), "修改后验证码应失效");
    }

    @Test
    void verify失败不消费且成功清空该邮箱全部码() {
        var service = service(mock(SmtpMailService.class));
        var email = "atomic@qq.com";
        var expiresAt = java.time.Instant.now().plusSeconds(600);
        service.putCode(email, "111111", expiresAt);
        service.putCode(email, "222222", expiresAt);

        assertFalse(service.verify(email, "000000"), "码不匹配不得消费任何码");
        assertTrue(service.check(email, "111111"), "失败的 verify 不得清掉已有码");
        assertTrue(service.verify(email, "222222"), "同邮箱任一有效码均可通过");
        assertFalse(service.check(email, "111111"), "验证成功后应一次性清空该邮箱全部码");
    }

    @Test
    void 发送失败只回滚本次新码且保留旧码() {
        var smtp = mock(SmtpMailService.class);
        var haloMail = mock(HaloMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.error(new RuntimeException("SMTP down")));
        when(haloMail.send(anyString(), anyString(), anyString())).thenReturn(Mono.just(MailOutcome.NOT_CONFIGURED));
        var service = service(smtp, haloMail);
        var email = "keep-old@qq.com";
        // 之前已发出、仍在有效期内的旧码
        service.putCode(email, "135790", java.time.Instant.now().plusSeconds(600));

        assertEquals(VerificationCodeService.SendOutcome.FAILED, service.sendCode(email).block());

        var subject = ArgumentCaptor.forClass(String.class);
        var body = ArgumentCaptor.forClass(String.class);
        verify(smtp).sendOne(eq(email), subject.capture(), body.capture(), any());
        var m = java.util.regex.Pattern.compile("(\\d{6})").matcher(body.getValue());
        assertTrue(m.find(), "正文应含本次尝试发出的 6 位码");
        assertFalse(service.check(email, m.group(1)), "发送失败的新码应被回滚");
        assertTrue(service.check(email, "135790"), "此前已发出的旧码不得被回滚");
    }

    @Test
    void 多码并存时旧码同样可以校验通过() {
        var service = service(mock(SmtpMailService.class));
        var email = "multi-code@qq.com";
        var expires = java.time.Instant.now().plusSeconds(600);
        service.putCode("Multi-Code@QQ.com", "111111", expires);
        service.putCode(email, "222222", expires);

        assertTrue(service.check(email, "111111"), "旧码在有效期内仍可用");
        assertTrue(service.check(email, "222222"), "新码也可用");
        assertTrue(service.verify(email, "111111"), "本次用旧码校验也应通过（邮箱大小写归一）");
        assertFalse(service.check(email, "222222"), "验证成功后同邮箱全部码一次性清空");
        assertFalse(service.check(email, "111111"));
    }

    @Test
    void 同一邮箱最多保留最近两个有效码() {
        var service = service(mock(SmtpMailService.class));
        var email = "cap-code@qq.com";
        var expires = java.time.Instant.now().plusSeconds(600);
        for (var i = 1; i <= 3; i++) {
            service.putCode(email, String.format("%06d", i), expires);
        }

        assertFalse(service.check(email, "000001"), "写入第 3 个码时应淘汰最旧的");
        assertTrue(service.check(email, "000002"), "最近 2 个码应保留");
        assertTrue(service.check(email, "000003"), "最近 2 个码应保留");
        assertTrue(service.verify(email, "000003"));
        assertFalse(service.check(email, "000002"), "verify 成功后旧码应清空");
    }

    @Test
    void 过期码不可用且在校验时被清理() throws Exception {
        var service = service(mock(SmtpMailService.class));
        var email = "expired-code@qq.com";
        var now = java.time.Instant.now();
        // 先写有效码再写已过期码：putCode 只过滤既有过期项，新写入的过期条目会先留在列表中
        service.putCode(email, "000002", now.plusSeconds(600));
        service.putCode(email, "000001", now.minusSeconds(1));

        assertFalse(service.verify(email, "000001"), "过期码校验不得通过");
        assertTrue(service.check(email, "000002"), "过期码不得影响有效码");
        var entries = entries(service, email);
        assertEquals(1, entries.size(), "过期条目应在校验时被清理");
        assertEquals("000002", entries.get(0).code());
    }

    @Test
    void 同一邮箱并发发码只有一个请求抢到占位() throws Exception {
        var smtp = mock(SmtpMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(MailOutcome.SENT));
        var service = service(smtp);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            for (var round = 0; round < 20; round++) {
                var email = "race-send-" + round + "@qq.com";
                var start = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.Callable<VerificationCodeService.SendOutcome> attempt = () -> {
                    start.await();
                    return service.sendCode(email).block();
                };
                var futures = new java.util.ArrayList<
                    java.util.concurrent.Future<VerificationCodeService.SendOutcome>>();
                for (var i = 0; i < 4; i++) {
                    futures.add(pool.submit(attempt));
                }
                start.countDown();
                int sent = 0;
                int throttled = 0;
                for (var f : futures) {
                    var outcome = f.get();
                    if (outcome == VerificationCodeService.SendOutcome.SENT) {
                        sent++;
                    } else if (outcome == VerificationCodeService.SendOutcome.THROTTLED) {
                        throttled++;
                    }
                }
                assertEquals(1, sent, "同一邮箱并发发码只允许一个请求通过 60 秒限流: round " + round);
                assertEquals(3, throttled, "其余并发请求应返回 THROTTLED: round " + round);
            }
            verify(smtp, times(20)).sendOne(anyString(), anyString(), anyString(), any());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void 被限流的请求不顺延冷却时间戳() throws Exception {
        var smtp = mock(SmtpMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(MailOutcome.SENT));
        var service = service(smtp);
        var email = "keep-slot@qq.com";

        assertEquals(VerificationCodeService.SendOutcome.SENT, service.sendCode(email).block());
        var first = lastSent(service, email);
        assertNotNull(first, "发码成功应写入限流时间戳");

        assertEquals(VerificationCodeService.SendOutcome.THROTTLED, service.sendCode(email).block());
        assertEquals(first, lastSent(service, email), "THROTTLED 的请求应保留原时间戳，不顺延冷却期");
    }

    @SuppressWarnings("unchecked")
    private static java.time.Instant lastSent(VerificationCodeService service, String email)
        throws Exception {
        var field = VerificationCodeService.class.getDeclaredField("lastSent");
        field.setAccessible(true);
        var map = (java.util.Map<String, java.time.Instant>) field.get(service);
        return map.get(email);
    }

    @Test
    void 并发校验同一验证码只有一次成功() throws Exception {
        var service = service(mock(SmtpMailService.class));
        var email = "race-code@qq.com";
        service.putCode(email, "123456", java.time.Instant.now().plusSeconds(600));
        var start = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Boolean> attempt = () -> {
                start.await();
                return service.verify(email, "123456");
            };
            var first = pool.submit(attempt);
            var second = pool.submit(attempt);
            start.countDown();
            int success = (Boolean.TRUE.equals(first.get()) ? 1 : 0)
                + (Boolean.TRUE.equals(second.get()) ? 1 : 0);

            assertEquals(1, success, "同一验证码只能被消费一次，并发下不得双双通过");
            assertFalse(service.check(email, "123456"), "消费后验证码应失效");
        } finally {
            pool.shutdownNow();
        }
    }

    @SuppressWarnings("unchecked")
    private static java.util.List<VerificationCodeService.CodeEntry> entries(
        VerificationCodeService service, String email) throws Exception {
        var field = VerificationCodeService.class.getDeclaredField("codes");
        field.setAccessible(true);
        var map = (java.util.Map<String, java.util.List<VerificationCodeService.CodeEntry>>) field.get(service);
        return map.getOrDefault(email, java.util.List.of());
    }
}
