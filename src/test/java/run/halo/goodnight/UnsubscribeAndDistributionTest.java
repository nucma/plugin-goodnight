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
import org.springframework.data.domain.Sort;

/** 退订令牌、退订排除、交换分发规则与占位符替换回归。 */
class UnsubscribeAndDistributionTest {

    @Test
    void 退订令牌正确且篡改邮箱校验失败() {
        var client = mock(ReactiveExtensionClient.class);
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        var secretStore = mock(GoodnightSecretStore.class);
        when(secretStore.get()).thenReturn(Mono.just("test-secret-for-unsubscribe-32bytes-minimum"));
        var service = new UnsubscribeService(client, setting, secretStore);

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
    void 退订状态查询按归一邮箱判断() {
        var client = mock(ReactiveExtensionClient.class);
        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(GoodnightSetting.defaults()));
        var record = new Unsubscribe();
        var spec = new Unsubscribe.UnsubscribeSpec();
        spec.setEmail(" Gone@QQ.com ");
        record.setSpec(spec);
        when(client.listAll(eq(Unsubscribe.class), isNull(), eq(Sort.unsorted()))).thenReturn(Flux.just(record));
        var secretStore = mock(GoodnightSecretStore.class);
        when(secretStore.get()).thenReturn(Mono.just("test-secret-for-unsubscribe-32bytes-minimum"));
        var service = new UnsubscribeService(client, setting, secretStore);
        assertTrue(Boolean.TRUE.equals(service.isUnsubscribed("gone@qq.com").block()));
        assertFalse(Boolean.TRUE.equals(service.isUnsubscribed("other@qq.com").block()));
        assertFalse(Boolean.TRUE.equals(service.isUnsubscribed(" ").block()));
    }

    @Test
    void 发信前排除退订邮箱且回写状态() {
        var ok = signup("s1", "keep@qq.com");
        var gone = signup("s2", "gone@qq.com");
        var reactive = mock(ReactiveExtensionClient.class);
        when(reactive.listAll(eq(Signup.class), isNull(), eq(Sort.unsorted())))
            .thenReturn(Flux.just(ok, gone));
        var client = mock(run.halo.app.extension.ExtensionClient.class);
        when(client.fetch(Signup.class, "s1")).thenReturn(java.util.Optional.of(ok));
        var mail = mock(GoodnightMailService.class);
        when(mail.sendBatch(anyList(), any(), any(), anyBoolean(), anyBoolean(), any())).thenReturn(Mono.just(
            new GoodnightMailService.SendResult(1, 0, Map.of("keep@qq.com", true))));
        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.unsubscribedEmails()).thenReturn(Mono.just(Set.of("gone@qq.com")));

        var executor = new GoodnightSendExecutor(reactive, client, mail, unsubscribe,
            mock(ExchangeDistributionService.class), mock(GoodnightSetting.class), new GoodnightSendLock(), bodyStore());
        var result = executor.sendToAll("主题", "正文").block();

        assertNotNull(result);
        assertEquals(1, result.total(), "退订者不应进入发信名单");
        assertEquals(1, result.sent());
        verify(mail).sendBatch(argThat(list -> list.size() == 1
            && "keep@qq.com".equals(list.get(0).getSpec().getEmail())), any(), any(),
            anyBoolean(), anyBoolean(), any());
    }

    @Test
    void 五晚随机打乱不重复且不发送本人寄语() {
        var wish = "这是我报名时写下的晚安寄语不要发回来";
        var me = signup("mine", "mine@qq.com");
        me.getSpec().setWish(wish);
        var tasks = List.of(
            letterTask("n1", "2026-12-27T20:00", "<p>甲</p>"),
            letterTask("n2", "2026-12-28T20:00", "<p>乙</p>"),
            letterTask("n3", "2026-12-29T20:00", "<p>丙</p>"),
            letterTask("n4", "2026-12-30T20:00", "<p>丁</p>"),
            letterTask("n5", "2026-12-31T20:00", "<p>戊</p>"),
            letterTask("n6", "2027-01-01T20:00", "<p>{{WISH}}</p>"));
        var service = new ExchangeDistributionService();
        var bodies = new java.util.ArrayList<String>();
        for (var night = 0; night < 5; night++) {
            var plan = service.buildShuffled(List.of(me), tasks, tasks.get(night), "主题").block();
            assertNotNull(plan);
            var snapshot = plan.byEmail().get("mine@qq.com");
            assertNotNull(snapshot, "第 " + (night + 1) + " 晚应有可用信件");
            bodies.add(snapshot.body());
        }
        assertEquals(5, new java.util.LinkedHashSet<>(bodies).size(), "五晚不能重复同一封");
        assertTrue(bodies.stream().noneMatch(body -> body.contains("WISH") || body.contains(wish)),
            "不能把本人报名寄语或占位符当作信件发回");
        var again = service.buildShuffled(List.of(me), tasks, tasks.get(0), "主题").block();
        assertEquals(bodies.get(0), again.byEmail().get("mine@qq.com").body(), "同一邮箱的排列必须稳定");
    }

    @Test
    void 当前任务不在列表时打乱分发返回空计划() {
        var me = signup("me", "me@qq.com");
        var tasks = List.of(letterTask("n1", "2026-12-27T20:00", "<p>甲</p>"));
        var notInList = letterTask("not-in-list", "2026-12-28T20:00", "<p>乙</p>");

        var plan = new ExchangeDistributionService()
            .buildShuffled(List.of(me), tasks, notInList, "主题").block();

        assertNotNull(plan);
        assertTrue(plan.byEmail().isEmpty(), "nightIndex<0（当前任务不在当晚列表）不应分配任何信");
    }

    @Test
    void 可用信件不足当晚序号时跳过该邮箱() {
        var me = signup("me", "skip@qq.com");
        var blocked = letterTask("n0", "2026-12-27T20:00", "<p>含占位符 {{Wish}}</p>");
        var only = letterTask("n1", "2026-12-28T20:00", "<p>乙</p>");
        var tasks = List.of(blocked, only);
        var service = new ExchangeDistributionService();

        var night0 = service.buildShuffled(List.of(me), tasks, tasks.get(0), "主题").block();
        assertNotNull(night0);
        var snapshot = night0.byEmail().get("skip@qq.com");
        assertNotNull(snapshot, "第 0 晚有 1 封可用，应正常分配");
        assertEquals("<p>乙</p>", snapshot.body(), "{{Wish}} 占位符应大小写不敏感被屏蔽");

        var night1 = service.buildShuffled(List.of(me), tasks, tasks.get(1), "主题").block();
        assertNotNull(night1);
        assertTrue(night1.byEmail().isEmpty(), "第 1 晚可用信数不足序号，应跳过该邮箱而不是重复凑数");
    }

    @Test
    void 空寄语收件人正常分配() {
        for (var wish : new String[]{null, "", "   "}) {
            var me = signup("me", "empty-wish@qq.com");
            me.getSpec().setWish(wish);
            var tasks = List.of(letterTask("n1", "2026-12-27T20:00", "<p>晚安正文</p>"));

            var plan = new ExchangeDistributionService()
                .buildShuffled(List.of(me), tasks, tasks.get(0), "主题").block();

            assertNotNull(plan);
            var snapshot = plan.byEmail().get("empty-wish@qq.com");
            assertNotNull(snapshot, "空寄语（" + wish + "）不应被当成屏蔽条件");
            assertEquals("<p>晚安正文</p>", snapshot.body());
        }
    }

    @Test
    void 含本人寄语的信念被屏蔽且不影响其他收件人() {
        var wishA = "这是我写给自己的专属晚安寄语";
        var a = signup("a", "a@qq.com");
        a.getSpec().setWish(wishA);
        var b = signup("b", "b@qq.com");
        b.getSpec().setWish("另一个人完全不同的报名寄语内容");
        var tasks = List.of(letterTask("n1", "2026-12-27T20:00",
            "<p>开头 " + wishA + " 结尾</p>"));

        var plan = new ExchangeDistributionService()
            .buildShuffled(List.of(a, b), tasks, tasks.get(0), "主题").block();

        assertNotNull(plan);
        assertFalse(plan.byEmail().containsKey("a@qq.com"), "正文含本人寄语的信念应被屏蔽");
        var snapshotB = plan.byEmail().get("b@qq.com");
        assertNotNull(snapshotB, "A 的寄语不应屏蔽掉 B 可以收的信");
        assertTrue(snapshotB.body().contains(wishA), "B 的屏蔽条件只认 B 自己的寄语");
    }

    private static GoodnightLetter letterTask(String name, String sendAt, String body) {
        var letter = new GoodnightLetter();
        var md = new Metadata();
        md.setName(name);
        letter.setMetadata(md);
        var spec = new GoodnightLetter.Spec();
        spec.setEnabled(true);
        spec.setSendAt(sendAt);
        spec.setMailSubject("主题");
        var one = new GoodnightLetter.Letter();
        one.setTitle(name);
        one.setBody(body);
        one.setEnabled(true);
        spec.setLetters(List.of(one));
        letter.setSpec(spec);
        return letter;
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

    private static run.halo.goodnight.GoodnightLetterBodyStore bodyStore() {
        return new run.halo.goodnight.GoodnightLetterBodyStore(
            java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "gn-test-bodies"));
    }
}
