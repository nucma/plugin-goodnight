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
            .thenReturn(Mono.just(true));
        when(haloMail.send(anyString(), anyString(), anyString())).thenReturn(Mono.just(false));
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
            .thenReturn(Mono.just(true));
        var service = service(smtp);

        assertEquals(VerificationCodeService.SendOutcome.SENT,
            service.sendCode("subject-code@qq.com", "某大学", "某大学校墙联盟").block());

        var subject = ArgumentCaptor.forClass(String.class);
        verify(smtp).sendOne(eq("subject-code@qq.com"), subject.capture(), anyString(), any());
        assertTrue(subject.getValue().matches(".*\\d{6}$"),
            "独立 SMTP 的标题也要带 6 位验证码，收件通知里直接可见");
    }

    @Test
    void SMTP未配置时复用Halo邮箱发原样HTML不走通知中心() {
        // 回归防护：0.0.35 曾误删 HaloMailService 中间层，导致未配独立 SMTP 时
        // 直接掉到通知中心模板，邮件带模板尾巴、正文被改写。
        var smtp = mock(SmtpMailService.class);
        var haloMail = mock(HaloMailService.class);
        var center = mock(NotificationCenter.class);
        var emitter = mock(NotificationReasonEmitter.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(false));
        when(haloMail.send(anyString(), anyString(), anyString())).thenReturn(Mono.just(true));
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
            .thenReturn(Mono.just(true));
        var service = service(smtp);
        assertEquals(VerificationCodeService.SendOutcome.SENT, service.sendCode("x@qq.com").block());
        assertEquals(VerificationCodeService.SendOutcome.THROTTLED,
            service.sendCode("x@qq.com").block(), "60 秒内重发应返回 THROTTLED");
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
        when(smtp.sendOne(anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(true));
        var service = service(smtp);
        var email = "check-then-update@qq.com";
        assertEquals(VerificationCodeService.SendOutcome.SENT, service.sendCode(email).block());

        var subject = ArgumentCaptor.forClass(String.class);
        verify(smtp).sendOne(eq(email), subject.capture(), anyString(), any());
        var m = java.util.regex.Pattern.compile("(\\d{6})").matcher(subject.getValue());
        assertTrue(m.find(), "邮件标题应含 6 位验证码");
        var code = m.group(1);

        // 查询不消费：连续两次 check 都应通过（先查后改的同码场景）
        assertTrue(service.check(email, code), "第一次查询应通过");
        assertTrue(service.check(email, code), "第二次查询仍应通过（不消费）");
        // 修改消费：verify 通过后码失效
        assertTrue(service.verify(email, code), "修改校验应通过");
        assertFalse(service.check(email, code), "修改后验证码应失效");
    }
}
