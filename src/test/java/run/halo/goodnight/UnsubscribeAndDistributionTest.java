package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/** 退订令牌、退订排除、交换分发规则与占位符替换回归。 */
class UnsubscribeAndDistributionTest {

    @Test
    void 退订令牌正确且篡改邮箱校验失败() {
        var client = mock(ReactiveExtensionClient.class);
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        var service = new UnsubscribeService(client, setting);

        var token = service.token(" Zhang@QQ.com ").block();
        assertNotNull(token);
        assertEquals(64, token.length(), "HMAC-SHA256 应为 64 位十六进制");
        assertTrue(Boolean.TRUE.equals(service.verify("zhang@qq.com", token).block()));
        assertFalse(Boolean.TRUE.equals(service.verify("other@qq.com", token).block()));
        assertFalse(Boolean.TRUE.equals(service.verify("zhang@qq.com", "bad").block()));

        var url = service.unsubscribeUrl("zhang@qq.com", "https://nucma.cn/").block();
        assertNotNull(url);
        var prefix = "https://nucma.cn/apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/unsubscribe?k=";
        assertTrue(url.startsWith(prefix), "退订链接不应再暴露邮箱");
        assertFalse(url.contains("email="));
        var key = url.substring(prefix.length());
        assertEquals("zhang@qq.com", service.resolveEmail(key).block());
    }

    @Test
    void 邮件正文替换退订链接与文案() {
        var spec = new Signup.SignupSpec();
        spec.setEmail("a@qq.com");
        spec.setNickname("阿舟");
        var body = "<p>{{NAME}}，晚安</p><a href=\"{{UNSUB_URL}}\">{{UNSUB_TEXT}}</a>";
        var out = GoodnightMailService.personalize(body, spec,
            "https://nucma.cn/unsub?email=a@qq.com&token=x", "不想收到？退订");
        assertTrue(out.contains("https://nucma.cn/unsub?email=a@qq.com&token=x"));
        assertTrue(out.contains("不想收到？退订"));
        assertTrue(out.contains("阿舟"));
    }

    @Test
    void 分发定向邮箱优先于学校其余自动轮轮询() {
        // 一条任务里写三封信：定向者保留指定，其余按顺序轮流分配
        var spec = new GoodnightLetter.Spec();
        spec.setMailSubject("今晚，也祝你晚安");
        spec.setLetters(java.util.List.of(
            taskLetter("第一封", "甲"), taskLetter("第二封", "乙"), taskLetter("第三封", "丙")));
        spec.setAssignByEmail(Map.of("fix@qq.com", 0));
        spec.setAssignBySchool(Map.of("某大学", 2));

        var signups = List.of(
            signup("s1", "fix@qq.com", "某大学"),       // 邮箱定向 → 第1封(甲)
            signup("s2", "auto1@qq.com", "某大学"),     // 学校定向 → 第3封(丙)
            signup("s3", "auto2@qq.com", "其他大学"),   // 自动 → 第1封(甲)
            signup("s4", "auto3@qq.com", "其他大学"));  // 自动 → 第2封(乙)

        var service = new ExchangeDistributionService();
        var plan = service.build(signups, spec).block();
        assertNotNull(plan);
        assertTrue(plan.byEmail().get("fix@qq.com").body().contains("甲"));
        assertTrue(plan.byEmail().get("auto1@qq.com").body().contains("丙"));
        assertTrue(plan.byEmail().get("auto2@qq.com").body().contains("甲"));
        assertTrue(plan.byEmail().get("auto3@qq.com").body().contains("乙"));
        assertEquals(4, plan.byEmail().size(), "每位收件人恰好一封");
    }

    @Test
    void 发信前排除退订邮箱且回写状态() {
        var ok = signup("s1", "keep@qq.com");
        var gone = signup("s2", "gone@qq.com");
        var reactive = mock(ReactiveExtensionClient.class);
        when(reactive.listAll(eq(Signup.class), isNull(), isNull()))
            .thenReturn(Flux.just(ok, gone));
        var client = mock(run.halo.app.extension.ExtensionClient.class);
        when(client.fetch(Signup.class, "s1")).thenReturn(java.util.Optional.of(ok));
        var mail = mock(GoodnightMailService.class);
        when(mail.sendBatch(anyList(), any(), any(), anyBoolean(), anyBoolean())).thenReturn(Mono.just(
            new GoodnightMailService.SendResult(1, 0, Map.of("keep@qq.com", true))));
        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.unsubscribedEmails()).thenReturn(Mono.just(Set.of("gone@qq.com")));

        var executor = new GoodnightSendExecutor(reactive, client, mail, unsubscribe,
            mock(ExchangeDistributionService.class), mock(GoodnightSetting.class));
        var result = executor.sendToAll("主题", "正文").block();

        assertNotNull(result);
        assertEquals(1, result.total(), "退订者不应进入发信名单");
        assertEquals(1, result.sent());
        verify(mail).sendBatch(argThat(list -> list.size() == 1
            && "keep@qq.com".equals(list.get(0).getSpec().getEmail())), any(), any(),
            anyBoolean(), anyBoolean());
    }

    private static GoodnightLetter.Letter taskLetter(String title, String nickname) {
        var l = new GoodnightLetter.Letter();
        l.setTitle(title);
        l.setBody("<p>" + nickname + "</p>");
        l.setSourceProvince("北京市");
        l.setEnabled(true);
        return l;
    }

    private static Signup signup(String name, String email, String school) {
        var s = signup(name, email);
        s.getSpec().setSchool(school);
        return s;
    }

    private static Signup signup(String name, String email) {
        var s = new Signup();
        var md = new Metadata();
        md.setName(name);
        s.setMetadata(md);
        var spec = new Signup.SignupSpec();
        spec.setEmail(email);
        spec.setStatus("PENDING");
        s.setSpec(spec);
        return s;
    }
}
