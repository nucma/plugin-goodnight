package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;

/** 邮件模板回归：CSS 百分号不得被当成 Formatter 格式符，正文 HTML 原样保留。 */
class GoodnightMailServiceTest {

    /** 构造邮件服务：退订链接与文案在测试里走默认空值，不影响既有断言。 */
    private static GoodnightMailService serviceWith(SmtpMailService smtp) {
        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.unsubscribeUrl(anyString(), any()))
            .thenReturn(Mono.just("https://nucma.cn/unsubscribe?token=x"));
        var setting = mock(GoodnightSetting.class);
        var cfg = GoodnightSetting.defaults();
        when(setting.get()).thenReturn(Mono.just(cfg));
        return serviceWith(smtp, mock(HaloMailService.class));
    }

    /** 可指定 Halo 邮箱配置发信结果，验证独立 SMTP 不可用时的回落链路。 */
    private static GoodnightMailService serviceWith(SmtpMailService smtp, HaloMailService haloMail) {
        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.unsubscribeUrl(anyString(), any()))
            .thenReturn(Mono.just("https://nucma.cn/unsubscribe?token=x"));
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        return new GoodnightMailService(
            mock(NotificationCenter.class), mock(NotificationReasonEmitter.class),
            smtp, haloMail, unsubscribe, setting);
    }

    @Test
    void 专用发信任务在独立SMTP不可用时改走Halo邮箱配置() {
        // dedicated=true 的上传正文任务：独立 SMTP 未配置（返回 false），
        // 但后台配了 Halo 系统邮件时应由插件原样发出，不应再判失败。
        var smtp = mock(SmtpMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.just(MailOutcome.NOT_CONFIGURED));
        var haloMail = mock(HaloMailService.class);
        when(haloMail.send(anyString(), anyString(), anyString()))
            .thenReturn(Mono.just(MailOutcome.SENT));
        var service = serviceWith(smtp, haloMail);

        var signup = new Signup();
        var spec = new Signup.SignupSpec();
        spec.setEmail("dedicated@qq.com");
        spec.setSchool("某大学");
        signup.setSpec(spec);

        var raw = "<!doctype html><html><body>完整邮件原文</body></html>";
        var result = service.sendBatch(List.of(signup), "主题", raw, true, true).block();

        assertNotNull(result);
        assertEquals(1, result.sent(), "独立 SMTP 不可用时必须改走 Halo 邮箱配置成功");
        assertEquals(0, result.failed());
        verify(haloMail).send(eq("dedicated@qq.com"), eq("主题"), eq(raw));
    }

    @Test
    void CSS百分号与正文占位符都原样保留() {
        var html = GoodnightMailService.wrapHtml(
            "测试<b>标题", "<p>96% 通过 {{TITLE}}，& 保持原样</p>");

        assertTrue(html.contains("linear-gradient(180deg,#2b2a5e 0%,#6b4a7a 55%,#c8786a 100%)"),
            "CSS 渐变百分号不能被吞掉或触发格式化异常");
        assertTrue(html.contains("测试&lt;b&gt;标题"), "标题必须转义");
        assertTrue(html.contains("<p>96% 通过 {{TITLE}}，& 保持原样</p>"),
            "正文是运营填写的 HTML，必须原样保留且不被二次替换");
    }

    @Test
    void 测试邮件链路不再因模板抛异常() {
        var smtp = mock(SmtpMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.just(MailOutcome.SENT));
        var service = serviceWith(smtp);

        assertTrue(Boolean.TRUE.equals(service.sendTest("x@qq.com", "某大学").block()));
        verify(smtp).sendOne(eq("x@qq.com"), anyString(),
            argThat(html -> html.contains("0%,#6b4a7a")), eq("某大学"));
    }

    @Test
    void HTML模式原样发送不套信封() {
        var smtp = mock(SmtpMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.just(MailOutcome.SENT));
        var service = serviceWith(smtp);

        var signup = new Signup();
        var spec = new Signup.SignupSpec();
        spec.setEmail("raw@qq.com");
        spec.setSchool("某大学");
        signup.setSpec(spec);

        var raw = "<!doctype html><html><body style='background:#f3ede3'>完整邮件</body></html>";
        var result = service.sendBatch(List.of(signup), "主题", raw, true).block();

        assertNotNull(result);
        assertEquals(1, result.sent());
        verify(smtp).sendOne(eq("raw@qq.com"), eq("主题"), eq(raw), eq("某大学"));
    }

    @Test
    void 批量发信按报名称呼替换抬头占位符() {
        var smtp = mock(SmtpMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.just(MailOutcome.SENT));
        var service = serviceWith(smtp);

        var signup = new Signup();
        var spec = new Signup.SignupSpec();
        spec.setEmail("name@qq.com");
        spec.setNickname("阿舟<b>");
        spec.setSchool("某大学");
        signup.setSpec(spec);

        var result = service.sendBatch(List.of(signup), "主题",
            "<p>亲爱的 {{NAME}}，晚安。</p>", true).block();

        assertNotNull(result);
        assertEquals(1, result.sent());
        verify(smtp).sendOne(eq("name@qq.com"), eq("主题"),
            eq("<p>亲爱的 阿舟&lt;b&gt;，晚安。</p>"), eq("某大学"));
    }

    @Test
    void 批量发信正文保留百分号() {
        var smtp = mock(SmtpMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.just(MailOutcome.SENT));
        var service = serviceWith(smtp);

        var signup = new Signup();
        var spec = new Signup.SignupSpec();
        spec.setEmail(" Batch@QQ.com ");
        spec.setSchool("某大学");
        signup.setSpec(spec);

        var result = service.sendBatch(List.of(signup), "100% 晚安", "<p>96% 通过</p>").block();

        assertNotNull(result);
        assertEquals(1, result.sent());
        assertEquals(0, result.failed());
        verify(smtp).sendOne(eq("batch@qq.com"), eq("100% 晚安"),
            argThat(html -> html.contains("0%,#6b4a7a") && html.contains("<p>96% 通过</p>")),
            eq("某大学"));
    }
    @Test
    void 标题净化后为空时回退默认主题且正文标题原样保留() {
        var smtp = mock(SmtpMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.just(MailOutcome.SENT));
        var service = serviceWith(smtp);

        var signup = new Signup();
        var spec = new Signup.SignupSpec();
        spec.setEmail("deco@qq.com");
        spec.setSchool("某大学");
        signup.setSpec(spec);

        // 只含 emoji/装饰符的标题：净化后为空串，邮件主题必须回退默认而不是发空主题
        var result = service.sendBatch(List.of(signup), "✨", "<p>晚安</p>").block();

        assertNotNull(result);
        assertEquals(1, result.sent());
        verify(smtp).sendOne(eq("deco@qq.com"), eq(GoodnightMailService.DEFAULT_SUBJECT),
            argThat(html -> html.contains("✨") && html.contains("<p>晚安</p>")), eq("某大学"));
    }

    @Test
    void MailSubject净化后为空回退默认主题() {
        assertEquals(GoodnightMailService.DEFAULT_SUBJECT, MailSubject.sanitizeOrDefault("✨"));
        assertEquals(GoodnightMailService.DEFAULT_SUBJECT, MailSubject.sanitizeOrDefault(null));
        assertEquals(GoodnightMailService.DEFAULT_SUBJECT, MailSubject.sanitizeOrDefault("   "));
        assertEquals("晚安", MailSubject.sanitizeOrDefault("晚安"), "正常标题不被改动");
    }

    @Test
    void 独立SMTP与Halo邮箱均配置但投递失败时不继续换通道重发() {
        var smtp = mock(SmtpMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(MailOutcome.NOT_CONFIGURED));
        var haloMail = mock(HaloMailService.class);
        when(haloMail.isConfigured()).thenReturn(Mono.just(true));
        when(haloMail.send(anyString(), anyString(), anyString())).thenReturn(Mono.just(MailOutcome.NOT_CONFIGURED));
        var notificationCenter = mock(NotificationCenter.class);
        var reasonEmitter = mock(NotificationReasonEmitter.class);
        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.unsubscribeUrl(anyString(), any())).thenReturn(Mono.just(""));
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        var service = new GoodnightMailService(
            notificationCenter, reasonEmitter, smtp, haloMail, unsubscribe, setting);

        var signup = new Signup();
        var spec = new Signup.SignupSpec();
        spec.setEmail("full@qq.com");
        signup.setSpec(spec);

        var outcomes = new java.util.ArrayList<String>();
        // dedicated=false：即便非上传正文任务，Halo 邮箱已配置但投递失败也绝不回落通知中心再发
        var result = service.sendBatch(List.of(signup), "主题", "<p>正文</p>", false, false,
            (email, ok) -> outcomes.add(email + "=" + ok)).block();

        assertNotNull(result);
        assertEquals(0, result.sent());
        assertEquals(1, result.failed());
        assertEquals(List.of("full@qq.com=false"), outcomes, "逐封回调必须拿到真实失败结果");
        verify(smtp, times(1)).sendOne(eq("full@qq.com"), anyString(), anyString(), any());
        verify(haloMail, times(1)).send(eq("full@qq.com"), anyString(), anyString());
        verifyNoInteractions(notificationCenter);
        verifyNoInteractions(reasonEmitter);
    }

    @Test
    void 补发投递只走SMTP原样通道且未配置通道时明确报错() {
        var smtp = mock(SmtpMailService.class);
        when(smtp.isAvailable()).thenReturn(Mono.just(true));
        when(smtp.sendOne(anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(MailOutcome.FAILED));
        var haloMail = mock(HaloMailService.class);
        when(haloMail.send(anyString(), anyString(), anyString())).thenReturn(Mono.just(MailOutcome.NOT_CONFIGURED));
        var service = serviceWith(smtp, haloMail);

        var signup = new Signup();
        var spec = new Signup.SignupSpec();
        spec.setEmail("r@qq.com");
        spec.setNickname("小R");
        signup.setSpec(spec);

        var failed = service.sendOneForResend(signup, "主题", "<p>你好 {{NAME}}</p>", false).block();
        assertNotNull(failed);
        assertFalse(failed.success());
        assertTrue(failed.error().contains("独立 SMTP"));
        clearInvocations(haloMail);

        // 独立 SMTP 关闭但 Halo 系统邮箱可用时走 Halo 系统邮箱成功
        when(smtp.isAvailable()).thenReturn(Mono.just(false));
        when(haloMail.isConfigured()).thenReturn(Mono.just(true));
        when(haloMail.send(eq("r@qq.com"), anyString(), anyString())).thenReturn(Mono.just(MailOutcome.SENT));
        var ok = service.sendOneForResend(signup, "主题", "<p>你好 {{NAME}}</p>", false).block();
        assertNotNull(ok);
        assertTrue(ok.success());
        verify(haloMail, times(1)).send(eq("r@qq.com"), anyString(), argThat(h -> h.contains("小R")));
    }

    @Test
    void 动态分批按实际人数计算() {
        var p120 = GoodnightMailService.batchPlan(120);
        assertEquals(2, p120.batches());
        assertEquals(60, p120.perBatch());
        assertEquals(600_000, p120.gapMs());

        var p300 = GoodnightMailService.batchPlan(300);
        assertEquals(3, p300.batches());
        assertEquals(100, p300.perBatch());
        assertEquals(600_000, p300.gapMs());

        var p480 = GoodnightMailService.batchPlan(480);
        assertEquals(5, p480.batches());
        assertEquals(96, p480.perBatch());
        assertEquals(420_000, p480.gapMs());

        var p1 = GoodnightMailService.batchPlan(1);
        assertEquals(1, p1.batches());
        assertEquals(0, p1.gapMs());
    }

}
