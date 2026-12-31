package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import org.springframework.data.domain.Sort;

/** 发信失败补发：间隔、去重退订口径、熔断、取消、防重入单测（全程 Mock，不触网）。 */
class GoodnightResendServiceTest {

    private final ReactiveExtensionClient reactive = mock(ReactiveExtensionClient.class);
    private final ExtensionClient client = mock(ExtensionClient.class);
    private final GoodnightMailService mail = mock(GoodnightMailService.class);
    private final UnsubscribeService unsubscribe = mock(UnsubscribeService.class);
    private final ExchangeDistributionService distribution = mock(ExchangeDistributionService.class);
    private final GoodnightSetting setting = mock(GoodnightSetting.class);
    private final GoodnightSendLock sendLock = new GoodnightSendLock();

    private GoodnightResendService service() {
        lenient().when(reactive.listAll(eq(GoodnightLetter.class), isNull(), eq(Sort.unsorted())))
            .thenReturn(Flux.empty());
        return new GoodnightResendService(reactive, client, mail, unsubscribe,
            distribution, setting, sendLock, bodyStore());
    }

    private static GoodnightResendService.ResendItem item(int i) {
        var s = new Signup();
        var md = new Metadata();
        md.setName("s-" + i);
        s.setMetadata(md);
        var spec = new Signup.SignupSpec();
        spec.setEmail("user" + i + "@qq.com");
        s.setSpec(spec);
        return new GoodnightResendService.ResendItem(s, "user" + i + "@qq.com",
            "主题" + i, "<p>正文</p>", "主题" + i, false, "补发·测试");
    }

    private static List<GoodnightResendService.ResendItem> items(int n) {
        var list = new ArrayList<GoodnightResendService.ResendItem>();
        for (int i = 0; i < n; i++) list.add(item(i));
        return list;
    }

    @Test
    void 每封间隔在3到5秒之间且最后一封后不等待() {
        var service = service();
        for (int i = 0; i < 1000; i++) {
            long gap = GoodnightResendService.nextGapMs();
            assertTrue(gap >= 3000 && gap <= 5000, "随机间隔必须在 3000～5000ms，实际 " + gap);
        }

        var sendOrder = new ArrayList<Integer>();
        var persisted = new ArrayList<String>();
        var delays = new ArrayList<Long>();
        var signals = new GoodnightResendService.RunSignals();

        var views = service.buildSendFlux(items(4), signals,
                it -> Mono.fromCallable(() -> {
                    sendOrder.add(Integer.parseInt(it.email().replaceAll("\\D", "")));
                    return new SmtpMailService.DeliveryResult(true, "");
                }),
                (it, result) -> Mono.<Void>fromRunnable(() -> persisted.add(it.email())),
                GoodnightResendService::nextGapMs,
                ms -> {
                    delays.add(ms);
                    return Mono.just(0L);
                },
                email -> {})
            .collectList().block();

        assertNotNull(views);
        assertEquals(4, views.size());
        assertEquals(List.of(0, 1, 2, 3), sendOrder, "必须严格串行按顺序逐封发送");
        assertEquals(4, persisted.size());
        assertEquals(3, delays.size(), "4 封只应有 3 个发送间隙，最后一封后不得等待");
        for (long d : delays) assertTrue(d >= 3000 && d <= 5000);
    }

    @Test
    void 连续三封失败自动熔断且未发的人不再调用发送器() {
        var service = service();
        var attempts = new AtomicInteger(0);
        var persisted = new ArrayList<Boolean>();
        var delays = new ArrayList<Long>();
        var signals = new GoodnightResendService.RunSignals();

        var views = service.buildSendFlux(items(8), signals,
                it -> {
                    attempts.incrementAndGet();
                    return Mono.just(new SmtpMailService.DeliveryResult(false, "552 Mailbox full"));
                },
                (it, result) -> Mono.<Void>fromRunnable(() -> persisted.add(result.success())),
                () -> 3000L,
                ms -> {
                    delays.add(ms);
                    return Mono.just(0L);
                },
                email -> {})
            .collectList().block();

        assertNotNull(views);
        assertEquals(3, views.size(), "第 3 封连续失败后应立即停止");
        assertEquals(3, attempts.get(), "熔断后未发的人不应再调用发送器");
        assertEquals(3, persisted.size());
        assertTrue(persisted.stream().noneMatch(Boolean::booleanValue));
        assertEquals(2, delays.size(), "触发熔断后不得再插入下一次发送间隔");
        assertNotNull(signals.abortReason.get());
        assertTrue(signals.abortReason.get().contains("连续"));
    }

    @Test
    void 中途取消后当前封落库完成即停止不再等待() {
        var service = service();
        var signals = new GoodnightResendService.RunSignals();
        var sent = new ArrayList<String>();
        var delays = new ArrayList<Long>();

        var views = service.buildSendFlux(items(5), signals,
                it -> {
                    sent.add(it.email());
                    return Mono.just(new SmtpMailService.DeliveryResult(true, ""));
                },
                (it, result) -> Mono.<Void>fromRunnable(() -> signals.cancel.set(true)),
                () -> 4000L,
                ms -> {
                    delays.add(ms);
                    return Mono.just(0L);
                },
                email -> {})
            .collectList().block();

        assertNotNull(views);
        assertEquals(1, sent.size());
        assertEquals(0, delays.size());
    }

    private static Signup signup(String name, String email, String status) {
        var s = new Signup();
        var md = new Metadata();
        md.setName(name);
        s.setMetadata(md);
        var spec = new Signup.SignupSpec();
        spec.setEmail(email);
        spec.setStatus(status);
        spec.setNickname(name);
        spec.setSchool("某校");
        if ("FAILED".equals(status)) spec.setFailReason("SMTP 552 容量满");
        s.setSpec(spec);
        return s;
    }

    private static SendRecord record(String email, boolean success, String sentAt, String subject) {
        var r = new SendRecord();
        var md = new Metadata();
        md.setName("r-" + email + "-" + sentAt);
        md.setCreationTimestamp(Instant.parse(sentAt));
        r.setMetadata(md);
        var spec = new SendRecord.Spec();
        spec.setEmail(email);
        spec.setSuccess(success);
        spec.setSentAt(sentAt);
        spec.setSubject(subject);
        r.setSpec(spec);
        return r;
    }

    @Test
    void 失败名单按邮箱去重排除退订与后续已成功投递者() {
        when(reactive.listAll(eq(Signup.class), isNull(), eq(Sort.unsorted()))).thenReturn(Flux.just(
            signup("a", "A@qq.com", "FAILED"),          // FAILED → 入选（小写归一）
            signup("b", "b@qq.com", "SENT"),            // 状态虽被后续覆盖但最新投递失败 → 入选
            signup("c", "c@qq.com", "FAILED"),          // 失败后又有更晚成功记录 → 排除
            signup("d", "d@qq.com", "SENT"),            // 最新成功 → 排除
            signup("u", "u@qq.com", "FAILED")           // 已退订 → 排除
        ));
        when(reactive.listAll(eq(SendRecord.class), isNull(), eq(Sort.unsorted()))).thenReturn(Flux.just(
            record("b@qq.com", false, "2026-12-26T12:00:00Z", "第二晚"),
            record("c@qq.com", false, "2026-12-26T12:00:00Z", ""),
            record("c@qq.com", true, "2026-12-26T13:00:00Z", ""),
            record("d@qq.com", true, "2026-12-26T14:00:00Z", "")
        ));
        when(unsubscribe.unsubscribedEmails()).thenReturn(Mono.just(Set.of("u@qq.com")));

        var view = service().listFailures(null, null).block();
        assertNotNull(view);
        assertEquals(2, view.total());
        assertEquals(1, view.unsubscribedExcluded());
        assertEquals(Set.of("a@qq.com", "b@qq.com"),
            Set.copyOf(view.items().stream().map(GoodnightResendService.FailurePerson::email).toList()));
        assertEquals("第二晚", view.items().stream()
            .filter(p -> p.email().equals("b@qq.com")).findFirst().orElseThrow().lastSubject());
    }

    @Test
    void start异步补发全流程真实间隔且成功回写状态与主题记录() throws Exception {
        var s1 = signup("s-1", "u1@qq.com", "FAILED");
        var s2 = signup("s-2", "u2@qq.com", "FAILED");
        when(reactive.listAll(eq(Signup.class), isNull(), eq(Sort.unsorted()))).thenReturn(Flux.just(s1, s2));
        when(reactive.listAll(eq(SendRecord.class), isNull(), eq(Sort.unsorted()))).thenReturn(Flux.empty());
        when(unsubscribe.unsubscribedEmails()).thenReturn(Mono.just(Set.of()));
        when(mail.hasDirectMailChannel()).thenReturn(Mono.just(true));
        when(client.fetch(Signup.class, "s-1")).thenReturn(java.util.Optional.of(s1));
        when(client.fetch(Signup.class, "s-2")).thenReturn(java.util.Optional.of(s2));
        when(mail.sendOneForResend(any(), anyString(), anyString(), anyBoolean()))
            .thenReturn(Mono.just(new SmtpMailService.DeliveryResult(true, "")));

        var service = service();
        var req = new GoodnightResendService.ResendRequest("custom", null, "补发主题X", "<p>正文</p>", true, null);
        long begin = System.nanoTime();
        var started = service.start(req).block();
        assertNotNull(started);
        assertTrue(started.running());

        long deadline = System.currentTimeMillis() + 25000;
        GoodnightResendService.ResendProgress p;
        while ((p = service.progress()).running()) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("补发未在预期时间内完成");
            Thread.sleep(80);
        }
        long elapsedMs = (System.nanoTime() - begin) / 1_000_000;

        assertEquals("COMPLETED", p.state());
        assertEquals(2, p.sent());
        assertTrue(elapsedMs >= 2800, "2 封之间必须真实等待 3～5 秒，实际耗时 " + elapsedMs + "ms");
        assertEquals("SENT", s1.getSpec().getStatus());
        assertEquals("SENT", s2.getSpec().getStatus());
        assertNull(s1.getSpec().getFailReason());
        var captor = org.mockito.ArgumentCaptor.forClass(SendRecord.class);
        verify(client, times(2)).create(captor.capture());
        for (var r : captor.getAllValues()) {
            assertEquals("补发主题X", r.getSpec().getSubject());
            assertTrue(r.getSpec().getTaskName().startsWith("补发·"));
            assertTrue(r.getSpec().isSuccess());
        }
    }

    @Test
    void 多封轮询任务补发子集保持原全量轮询分配与主题正文排版() {
        var s1 = signup("r1", "r1@qq.com", "SENT");
        var s2 = signup("r2", "r2@qq.com", "FAILED");
        var s3 = signup("r3", "r3@qq.com", "SENT");
        var s4 = signup("r4", "r4@qq.com", "FAILED");
        when(reactive.listAll(eq(Signup.class), isNull(), eq(Sort.unsorted()))).thenReturn(Flux.just(s1, s2, s3, s4));
        when(reactive.listAll(eq(SendRecord.class), isNull(), eq(Sort.unsorted()))).thenReturn(Flux.just(
            record("r2@qq.com", false, "2026-12-26T12:00:00Z", "信B"),
            record("r4@qq.com", false, "2026-12-26T12:00:01Z", "信B")
        ));
        when(unsubscribe.unsubscribedEmails()).thenReturn(Mono.just(Set.of()));
        var cfg = new GoodnightSetting.BasicConfig();
        cfg.setShuffleLetters(false);
        when(setting.get()).thenReturn(Mono.just(cfg));

        var letter = new GoodnightLetter();
        var md = new Metadata();
        md.setName("letter-round");
        letter.setMetadata(md);
        var spec = new GoodnightLetter.Spec();
        spec.setMailSubject("默认主题");
        spec.setHtml(true);
        var la = new GoodnightLetter.Letter();
        la.setTitle("信A"); la.setBody("<h1>A排版</h1>"); la.setEnabled(true);
        var lb = new GoodnightLetter.Letter();
        lb.setTitle("信B"); lb.setBody("<h1>B排版</h1>"); lb.setEnabled(true);
        spec.setLetters(List.of(la, lb));
        letter.setSpec(spec);

        when(reactive.listAll(eq(GoodnightLetter.class), isNull(), eq(Sort.unsorted()))).thenReturn(Flux.just(letter));
        when(client.fetch(GoodnightLetter.class, "letter-round")).thenReturn(java.util.Optional.of(letter));
        var dist = new ExchangeDistributionService();
        when(distribution.build(anyList(), any())).thenAnswer(inv -> dist.build(inv.getArgument(0), inv.getArgument(1)));

        var view = service().listFailures("letter", "letter-round").block();
        assertNotNull(view);
        assertEquals(2, view.total());
        // 全体顺序为 r1(A)、r2(B)、r3(A)、r4(B)，失败子集 r2、r4 仍应都拿 B，而不是重新轮询成 A
        for (var p : view.items()) {
            assertEquals("信B", p.resendSubject(), "补发轮询必须与原始全量分配一致");
        }
    }

    @Test
    void SMTP未就绪时拒绝启动且不残留占用锁() {
        when(mail.hasDirectMailChannel()).thenReturn(Mono.just(false));
        var req = new GoodnightResendService.ResendRequest("custom", null, "主题", "<p>hi</p>", true, null);
        var service = service();
        var error = assertThrows(IllegalArgumentException.class, () -> service.start(req).block());
        assertTrue(error.getMessage().contains("独立 SMTP"));
        assertFalse(service.isRunning(), "校验失败后必须释放防重入锁");
        assertFalse(sendLock.isBusy(), "校验失败后必须释放全局发信锁");
    }

    @Test
    void 全局发信锁被占用时补发拒绝且释放后可继续() {
        var holderToken = sendLock.acquire();
        try {
            when(mail.hasDirectMailChannel()).thenReturn(Mono.just(false));
            var req = new GoodnightResendService.ResendRequest("custom", null, "主题", "<p>hi</p>", true, null);
            var service = service();
            var error = assertThrows(IllegalStateException.class, () -> service.start(req).block());
            assertTrue(error.getMessage().contains("已有发信任务"));
            assertFalse(service.isRunning(), "全局锁冲突后不能残留 running 标记");
            assertTrue(sendLock.isBusy(), "被拒绝的补发绝不能释放别人持有的全局发信锁");
            assertEquals(holderToken, sendLock.currentToken(), "锁仍由原持有者持有");
        } finally {
            assertTrue(sendLock.release(holderToken));
        }
        // 释放全局锁后再试：应能拿到锁、进入 SMTP 校验（这里报 SMTP 未配置而非锁占用）
        var req = new GoodnightResendService.ResendRequest("custom", null, "主题", "<p>hi</p>", true, null);
        var error2 = assertThrows(IllegalArgumentException.class,
            () -> service().start(req).block());
        assertTrue(error2.getMessage().contains("独立 SMTP"));
        assertFalse(sendLock.isBusy());
    }

    private static run.halo.goodnight.GoodnightLetterBodyStore bodyStore() {
        return new run.halo.goodnight.GoodnightLetterBodyStore(
            java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "gn-test-bodies"));
    }
}
