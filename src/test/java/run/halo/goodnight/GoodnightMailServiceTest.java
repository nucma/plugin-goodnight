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
            .thenReturn(Mono.just(true));
        var service = new GoodnightMailService(
            mock(NotificationCenter.class), mock(NotificationReasonEmitter.class), smtp);

        assertTrue(Boolean.TRUE.equals(service.sendTest("x@qq.com", "某大学").block()));
        verify(smtp).sendOne(eq("x@qq.com"), anyString(),
            argThat(html -> html.contains("0%,#6b4a7a")), eq("某大学"));
    }

    @Test
    void 批量发信正文保留百分号() {
        var smtp = mock(SmtpMailService.class);
        when(smtp.sendOne(anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.just(true));
        var service = new GoodnightMailService(
            mock(NotificationCenter.class), mock(NotificationReasonEmitter.class), smtp);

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
}
