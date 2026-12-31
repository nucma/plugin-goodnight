package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import org.springframework.data.domain.Sort;

/** 0.0.49 线上故障修复回归测试：大正文外置防 OOM、错时防重、OOM 不抛框架、手动勾选全部池补发。 */
class GoodnightBodyStoreAndRecoveryTest {

    @TempDir
    Path tempDir;

    private GoodnightLetterBodyStore store() {
        return new GoodnightLetterBodyStore(tempDir.resolve("bodies"));
    }

    private static String bigHtml() {
        return "<html><body>" + "晚安计划正文<div>内容</div>".repeat(20_000) + "</body></html>";
    }

    private static GoodnightLetter letter(String name, String sendAt) {
        var l = new GoodnightLetter();
        var md = new Metadata();
        md.setName(name);
        l.setMetadata(md);
        var spec = new GoodnightLetter.Spec();
        spec.setTitle("第 1 封信");
        spec.setEnabled(true);
        spec.setSendAt(sendAt);
        spec.setMailSubject("晚安");
        spec.setHtml(true);
        l.setSpec(spec);
        l.setStatus(new GoodnightLetter.Status());
        return l;
    }

    private static Signup signup(String name, String email, String status) {
        var s = new Signup();
        var md = new Metadata();
        md.setName(name);
        s.setMetadata(md);
        var spec = new Signup.SignupSpec();
        spec.setEmail(email);
        spec.setStatus(status);
        spec.setSchool("测试大学");
        s.setSpec(spec);
        return s;
    }

    @Test
    void Spring容器能通过Autowired构造函数正常实例化BodyStore() {
        var ctx = new org.springframework.context.support.GenericApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(
            new org.springframework.core.env.MapPropertySource("test",
                java.util.Map.of("halo.work-dir", tempDir.toString())));
        ctx.registerBean(GoodnightLetterBodyStore.class);
        ctx.refresh();
        try {
            var bean = ctx.getBean(GoodnightLetterBodyStore.class);
            assertNotNull(bean);
            assertTrue(bean.directory().startsWith(tempDir));
        } finally {
            ctx.close();
        }
    }

    @Test
    void 大正文外置哈希去重且还原一致小正文与缺失文件安全处理() throws Exception {
        var store = store();
        String big = bigHtml();
        var l = letter("l1", "2026-12-27T20:00");
        l.getSpec().setMailBody(big);
        var child = new GoodnightLetter.Letter();
        child.setBody(big);
        l.getSpec().setLetters(List.of(child));
        var smallChild = new GoodnightLetter.Letter();
        smallChild.setBody("<p>小正文</p>");
        l.getSpec().setLetters(List.of(child, smallChild));

        assertTrue(store.offload(l));
        assertTrue(GoodnightLetterBodyStore.isRef(l.getSpec().getMailBody()));
        assertEquals(l.getSpec().getMailBody(), child.getBody(), "相同大正文哈希相同，应共用同一引用");
        assertEquals("<p>小正文</p>", smallChild.getBody(), "小正文保持内联不外置");
        try (var stream = Files.list(store.directory())) {
            assertEquals(1, stream.filter(p -> p.toString().endsWith(".txt")).count(),
                "mailBody 与 letters[0].body 同内容只落盘 1 个文件");
        }
        // CRD 序列化体积从 MB 级降到 KB 级
        String ref = l.getSpec().getMailBody();
        assertTrue(ref.length() < 80);
        assertFalse(store.offload(l), "外置幂等，第二次不再变更");

        // 引用不还原时绝不能当正文用；hydrate 后完整恢复
        assertTrue(store.hydrate(l).getSpec().getMailBody().equals(big));
        assertEquals(big, child.getBody());
        assertEquals("<p>小正文</p>", smallChild.getBody());

        // 引用指向不存在文件：还原为空串而非 gnbody: 字面量
        l.getSpec().setMailBody("gnbody:" + "a".repeat(64));
        store.hydrate(l);
        assertEquals("", l.getSpec().getMailBody());
    }

    @Test
    void Executor发送前自动还原外置正文不发出gnbody引用字面量() {
        String big = bigHtml();
        var store = store();
        var l = letter("l-exec", LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        l.getSpec().setMailBody(big);
        store.offload(l);
        assertTrue(l.getSpec().getMailBody().startsWith("gnbody:"));

        var reactive = mock(ReactiveExtensionClient.class);
        when(reactive.listAll(eq(Signup.class), isNull(), eq(Sort.unsorted())))
            .thenReturn(Flux.just(signup("s1", "a@qq.com", "PENDING")));
        when(reactive.listAll(eq(GoodnightLetter.class), isNull(), eq(Sort.unsorted()))).thenReturn(Flux.empty());
        var client = mock(ExtensionClient.class);
        var signup = signup("s1", "a@qq.com", "PENDING");
        when(client.fetch(eq(Signup.class), eq("s1"))).thenReturn(Optional.of(signup));
        var mail = mock(GoodnightMailService.class);
        AtomicReference<String> sentBody = new AtomicReference<>();
        when(mail.sendBatch(anyList(), anyString(), anyString(), anyBoolean(), anyBoolean(), any()))
            .thenAnswer(inv -> {
                sentBody.set(inv.getArgument(2));
                return Mono.just(new GoodnightMailService.SendResult(1, 0, Map.of("a@qq.com", true)));
            });
        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.unsubscribedEmails()).thenReturn(Mono.just(Set.of()));

        var setting = mock(GoodnightSetting.class);
        when(setting.get()).thenReturn(Mono.just(new GoodnightSetting.BasicConfig()));
        var executor = new GoodnightSendExecutor(reactive, client, mail, unsubscribe,
            new ExchangeDistributionService(), setting, new GoodnightSendLock(), store);
        var result = executor.sendLetter(l).block();
        assertNotNull(result);
        assertEquals(1, result.sent());
        assertEquals(big, sentBody.get(), "实际投递给邮件通道的正文必须是完整 HTML，不能是引用字符串");
    }

    @Test
    void 错过发送时间超10分钟不自动补跑且更新时顺带瘦身旧大正文() {
        var store = store();
        var l = letter("missed-1", LocalDateTime.now(GoodnightLetterReconciler.ZONE_ID)
            .minusHours(4).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        l.getSpec().setMailBody(bigHtml());
        var client = mock(ExtensionClient.class);
        when(client.fetch(GoodnightLetter.class, "missed-1")).thenReturn(Optional.of(l));
        var executor = mock(GoodnightSendExecutor.class);

        var reconciler = new GoodnightLetterReconciler(client, executor, store);
        var result = reconciler.reconcile(new run.halo.app.extension.controller.Reconciler.Request("missed-1"));

        assertFalse(result.reEnqueue());
        verify(executor, never()).sendLetter(any());
        assertFalse(l.getSpec().isEnabled(), "错过超 10 分钟应自动停用防止升级后补跑");
        assertFalse(l.getStatus().isSent(), "未真正发送不应谎报已发送，保留手动立即发送能力");
        assertTrue(l.getStatus().getMessage().contains("10 分钟"));
        verify(client, times(1)).update(argThat((GoodnightLetter updated) ->
            GoodnightLetterBodyStore.isRef(updated.getSpec().getMailBody())
                && updated.getSpec().getMailBody().length() < 80));
    }

    @Test
    void OOM与控制器读取OOM均被拦截不抛给框架且停用任务() {
        var store = store();
        var l = letter("oom-1", LocalDateTime.now(GoodnightLetterReconciler.ZONE_ID)
            .minusMinutes(2).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        var client = mock(ExtensionClient.class);
        when(client.fetch(GoodnightLetter.class, "oom-1")).thenReturn(Optional.of(l));
        var executor = mock(GoodnightSendExecutor.class);
        when(executor.sendLetter(any())).thenReturn(Mono.error(new OutOfMemoryError("Java heap space")));

        var reconciler = new GoodnightLetterReconciler(client, executor, store);
        var result = reconciler.reconcile(new run.halo.app.extension.controller.Reconciler.Request("oom-1"));
        assertFalse(result.reEnqueue(), "OOM 绝不能 re-enqueue 让 Halo 立即重跑");
        assertFalse(l.getStatus().isSending());
        assertFalse(l.getSpec().isEnabled());
        assertTrue(l.getStatus().getMessage().contains("失败补发"));

        // 连 fetch 本身都抛 OOM 时 reconcile 也不向外抛异常
        var client2 = mock(ExtensionClient.class);
        when(client2.fetch(GoodnightLetter.class, "oom-2")).thenThrow(new OutOfMemoryError("Java heap space"));
        var reconciler2 = new GoodnightLetterReconciler(client2, executor, store);
        var result2 = assertDoesNotThrow(() ->
            reconciler2.reconcile(new run.halo.app.extension.controller.Reconciler.Request("oom-2")));
        assertFalse(result2.reEnqueue());
    }

    @Test
    void 卡死sending超过8小时自动恢复并停用() {
        var l = letter("stuck-1", "2026-12-27T20:00");
        l.getStatus().setSending(true);
        l.getStatus().setSendingSince(Instant.now().minusSeconds(9 * 3600).toString());
        var client = mock(ExtensionClient.class);
        when(client.fetch(GoodnightLetter.class, "stuck-1")).thenReturn(Optional.of(l));
        var executor = mock(GoodnightSendExecutor.class);

        var result = new GoodnightLetterReconciler(client, executor, store())
            .reconcile(new run.halo.app.extension.controller.Reconciler.Request("stuck-1"));
        assertFalse(result.reEnqueue());
        assertFalse(l.getStatus().isSending());
        assertTrue(l.getStatus().isSent());
        assertFalse(l.getSpec().isEnabled());
        verifyNoInteractions(executor);
    }

    @Test
    void 状态全被覆盖成SENT时手动勾选仍可按勾选补发且自动排除退订() {
        var store = store();
        String big = bigHtml();
        var a = signup("s-a", "a@qq.com", "SENT");
        var b = signup("s-b", "b@qq.com", "SENT");
        var unsub = signup("s-u", "unsub@qq.com", "SENT");
        var okRecord = new SendRecord();
        var rmd = new Metadata();
        rmd.setName("r1");
        okRecord.setMetadata(rmd);
        var rs = new SendRecord.Spec();
        rs.setEmail("a@qq.com");
        rs.setSubject("晚安");
        rs.setSuccess(true);
        rs.setSentAt(Instant.now().toString());
        okRecord.setSpec(rs);

        var reactive = mock(ReactiveExtensionClient.class);
        when(reactive.listAll(eq(Signup.class), isNull(), eq(Sort.unsorted()))).thenReturn(Flux.just(a, b, unsub));
        when(reactive.listAll(eq(SendRecord.class), isNull(), eq(Sort.unsorted()))).thenReturn(Flux.just(okRecord));
        when(reactive.listAll(eq(GoodnightLetter.class), isNull(), eq(Sort.unsorted()))).thenReturn(Flux.empty());
        var client = mock(ExtensionClient.class);
        when(client.fetch(Signup.class, "s-a")).thenReturn(Optional.of(a));

        var l = letter("letter-1", "2026-12-27T20:00");
        l.getSpec().setMailBody(big);
        store.offload(l); // CRD 中只存引用
        when(client.fetch(GoodnightLetter.class, "letter-1")).thenReturn(Optional.of(l));

        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.unsubscribedEmails()).thenReturn(Mono.just(Set.of("unsub@qq.com")));
        var mail = mock(GoodnightMailService.class);
        when(mail.hasDirectMailChannel()).thenReturn(Mono.just(true));
        AtomicReference<String> deliveredBody = new AtomicReference<>();
        when(mail.sendOneForResend(any(), anyString(), anyString(), anyBoolean()))
            .thenAnswer(inv -> {
                deliveredBody.set(inv.getArgument(2));
                return Mono.just(new SmtpMailService.DeliveryResult(true, ""));
            });

        var service = new GoodnightResendService(reactive, client, mail, unsubscribe,
            new ExchangeDistributionService(), mock(GoodnightSetting.class), new GoodnightSendLock(), store);

        var strict = service.listFailures("letter", "letter-1", false).block();
        assertNotNull(strict);
        assertEquals(0, strict.total(), "最新记录全成功时严格失败候选为 0（线上真实现状）");

        var allView = service.listFailures("letter", "letter-1", true).block();
        assertNotNull(allView);
        assertEquals(2, allView.total(), "手动全池应包含 2 位未退订报名者并排除 1 位退订者");
        assertEquals(1, allView.unsubscribedExcluded());

        // 手动提交勾选 a 与已退订的 unsub：只允许 a 被补发，且正文为还原后的完整 HTML
        var req = new GoodnightResendService.ResendRequest("letter", "letter-1", null, null, null,
            List.of("a@qq.com", "unsub@qq.com"));
        service.start(req).block();
        long deadline = System.currentTimeMillis() + 10_000;
        while (service.progress().running() && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(50); } catch (InterruptedException ignored) { }
        }
        var finalP = service.progress();
        assertEquals("COMPLETED", finalP.state());
        assertEquals(1, finalP.total());
        assertEquals(1, finalP.sent());
        assertEquals(big, deliveredBody.get(), "补发规划正文必须还原引用，发出完整 HTML");
        verify(mail, times(1)).sendOneForResend(any(), anyString(), anyString(), anyBoolean());
    }
}
