package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import org.springframework.data.domain.Sort;

/** 发信状态逐封即时回写、按邮箱去重与全局互斥锁单测。 */
class GoodnightSendExecutorTest {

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

    private static void stubBatchWithCallback(GoodnightMailService mail, Map<String, Boolean> outcomes) {
        when(mail.sendBatch(anyList(), any(), any(), anyBoolean(), anyBoolean(), any()))
            .thenAnswer(inv -> {
                BiConsumer<String, Boolean> cb = inv.getArgument(5);
                if (cb != null) {
                    for (var e : outcomes.entrySet()) cb.accept(e.getKey(), e.getValue());
                }
                int sent = (int) outcomes.values().stream().filter(Boolean::booleanValue).count();
                return Mono.just(new GoodnightMailService.SendResult(sent, outcomes.size() - sent, outcomes));
            });
    }

    @Test
    void 成功标已发失败标失败并可重试() {
        var ok = signup("ok-1", "AA@QQ.com");   // 大写，验证大小写归一
        var bad = signup("bad-1", "bb@qq.com");
        var reactive = mock(ReactiveExtensionClient.class);
        when(reactive.listAll(eq(Signup.class), isNull(), eq(Sort.unsorted())))
            .thenReturn(Flux.just(ok, bad, signup("dup-ok", "aa@qq.com"))); // 重复报名 CRD 不多写记录
        var client = mock(ExtensionClient.class);
        when(client.fetch(Signup.class, "ok-1")).thenReturn(Optional.of(ok));
        when(client.fetch(Signup.class, "bad-1")).thenReturn(Optional.of(bad));
        var mail = mock(GoodnightMailService.class);
        stubBatchWithCallback(mail, Map.of("aa@qq.com", true, "bb@qq.com", false));

        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.unsubscribedEmails()).thenReturn(Mono.just(Set.of()));
        var executor = new GoodnightSendExecutor(reactive, client, mail, unsubscribe,
            mock(ExchangeDistributionService.class), mock(GoodnightSetting.class), new GoodnightSendLock(), bodyStore());
        var result = executor.sendToAll(null, null).block();

        assertNotNull(result);
        assertEquals(1, result.sent());
        assertEquals(1, result.failed());
        assertEquals(2, result.total(), "按邮箱去重后总数为 2");
        assertEquals("SENT", ok.getSpec().getStatus(), "投递成功应标 SENT");
        assertNotNull(ok.getSpec().getSentAt());
        assertNull(ok.getSpec().getFailReason());
        assertEquals("FAILED", bad.getSpec().getStatus(), "投递失败应标 FAILED，不能误标已发");
        assertNull(bad.getSpec().getSentAt(), "失败者不应有发信时间");
        assertNotNull(bad.getSpec().getFailReason());
        verify(client, times(2)).update(any(Signup.class));
        verify(client, times(2)).create(any(SendRecord.class));
    }

    @Test
    void 整批异常时全部标失败而非已发() {
        var one = signup("x-1", "x@qq.com");
        var reactive = mock(ReactiveExtensionClient.class);
        when(reactive.listAll(eq(Signup.class), isNull(), eq(Sort.unsorted())))
            .thenReturn(Flux.just(one));
        var client = mock(ExtensionClient.class);
        when(client.fetch(Signup.class, "x-1")).thenReturn(Optional.of(one));
        var mail = mock(GoodnightMailService.class);
        stubBatchWithCallback(mail, Map.of("x@qq.com", false));

        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.unsubscribedEmails()).thenReturn(Mono.just(Set.of()));
        var executor = new GoodnightSendExecutor(reactive, client, mail, unsubscribe,
            mock(ExchangeDistributionService.class), mock(GoodnightSetting.class), new GoodnightSendLock(), bodyStore());
        executor.sendToAll(null, null).block();

        assertEquals("FAILED", one.getSpec().getStatus(), "整批失败也不能标 SENT");
        verify(client, times(1)).create(any(SendRecord.class));
    }

    @Test
    void 全局锁被占用时拒绝第二批发送且释放锁后恢复() {
        var one = signup("x-1", "x@qq.com");
        var reactive = mock(ReactiveExtensionClient.class);
        when(reactive.listAll(eq(Signup.class), isNull(), eq(Sort.unsorted())))
            .thenReturn(Flux.just(one));
        var client = mock(ExtensionClient.class);
        when(client.fetch(Signup.class, "x-1")).thenReturn(Optional.of(one));
        var mail = mock(GoodnightMailService.class);
        stubBatchWithCallback(mail, Map.of("x@qq.com", true));

        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.unsubscribedEmails()).thenReturn(Mono.just(Set.of()));
        var lock = new GoodnightSendLock();
        var executor = new GoodnightSendExecutor(reactive, client, mail, unsubscribe,
            mock(ExchangeDistributionService.class), mock(GoodnightSetting.class), lock, bodyStore());

        final var holder = lock.acquire();
        assertNotNull(holder, "模拟已有批次持锁");
        try {
            var error = assertThrows(IllegalStateException.class,
                () -> executor.sendToAll("主题", "正文").block());
            assertTrue(error.getMessage().contains("正在执行"));
            verifyNoInteractions(mail);
            assertEquals("PENDING", one.getSpec().getStatus());
        } finally {
            assertFalse(lock.release("wrong-token"), "非持有者 token 不能释放发信锁");
            assertTrue(lock.release(holder), "原持有者释放发信锁");
        }

        var result = executor.sendToAll("主题", "正文").block();
        assertNotNull(result);
        assertEquals(1, result.sent());
        assertFalse(lock.isBusy(), "发送完成后必须释放全局锁");
    }

    @Test
    void 预览池缓存命中后失效不再命中() {
        var current = multiLetterTask("night-1", "2026-12-27T20:00", "<p>甲</p>");
        var other = letterTask("night-2", "2026-12-28T20:00", "<p>丙</p>");
        var reactive = mock(ReactiveExtensionClient.class);
        when(reactive.listAll(eq(GoodnightLetter.class), isNull(), eq(Sort.unsorted())))
            .thenReturn(Flux.just(current, other));
        when(reactive.listAll(eq(Signup.class), isNull(), eq(Sort.unsorted())))
            .thenReturn(Flux.just(signup("s1", "a@qq.com")));
        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.unsubscribedEmails()).thenReturn(Mono.just(Set.of()));
        var setting = shuffleSetting();
        var executor = new GoodnightSendExecutor(reactive, mock(ExtensionClient.class),
            mock(GoodnightMailService.class), unsubscribe, new ExchangeDistributionService(), setting,
            new GoodnightSendLock(), bodyStore());

        assertNotNull(executor.preview(current).block());
        verify(reactive, times(1)).listAll(eq(GoodnightLetter.class), isNull(), eq(Sort.unsorted()));
        assertNotNull(executor.preview(current).block());
        verify(reactive, times(1)).listAll(eq(GoodnightLetter.class), isNull(), eq(Sort.unsorted()));

        executor.invalidatePreviewCache();
        assertNotNull(executor.preview(current).block());
        verify(reactive, times(2)).listAll(eq(GoodnightLetter.class), isNull(), eq(Sort.unsorted()));
    }

    @Test
    void 实际发送不使用预览缓存() {
        var current = multiLetterTask("night-1", "2026-12-27T20:00", "<p>甲</p>");
        var other = letterTask("night-2", "2026-12-28T20:00", "<p>丙</p>");
        var s1 = signup("s1", "a@qq.com");
        var reactive = mock(ReactiveExtensionClient.class);
        when(reactive.listAll(eq(GoodnightLetter.class), isNull(), eq(Sort.unsorted())))
            .thenReturn(Flux.just(current, other));
        when(reactive.listAll(eq(Signup.class), isNull(), eq(Sort.unsorted()))).thenReturn(Flux.just(s1));
        var client = mock(ExtensionClient.class);
        when(client.fetch(Signup.class, "s1")).thenReturn(Optional.of(s1));
        var mail = mock(GoodnightMailService.class);
        when(mail.sendBatch(anyList(), any(), any(), anyBoolean(), anyBoolean(), any())).thenReturn(Mono.just(
            new GoodnightMailService.SendResult(1, 0, Map.of("a@qq.com", true))));
        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.unsubscribedEmails()).thenReturn(Mono.just(Set.of()));
        var executor = new GoodnightSendExecutor(reactive, client, mail, unsubscribe,
            new ExchangeDistributionService(), shuffleSetting(), new GoodnightSendLock(), bodyStore());

        assertNotNull(executor.preview(current).block());
        verify(reactive, times(1)).listAll(eq(GoodnightLetter.class), isNull(), eq(Sort.unsorted()));

        var result = executor.sendLetter(current).block();
        assertNotNull(result);
        assertEquals(1, result.sent());
        verify(reactive, times(2)).listAll(eq(GoodnightLetter.class), isNull(), eq(Sort.unsorted()));
        verify(mail, times(1)).sendBatch(anyList(), any(), any(), anyBoolean(), anyBoolean(), any());
    }

    @Test
    void 发送记录名确定且符合Halo资源名规范() {
        var a = GoodnightSendExecutor.sendRecordName("signup-1", "第一封", "batch-1");
        var b = GoodnightSendExecutor.sendRecordName("signup-1", "第一封", "batch-1");
        var c = GoodnightSendExecutor.sendRecordName("signup-1", "第一封", "batch-2");
        assertEquals(a, b, "相同报名+信件+批次必须得到同一幂等键");
        assertNotEquals(a, c, "不同批次应生成不同幂等键");
        assertTrue(a.matches("[a-z0-9-]+"), "Halo 资源名只能含小写字母/数字/-");
    }

    @Test
    void 落库重试复用同一SendRecord键不重复落库() {
        var one = signup("retry-1", "r@qq.com");
        var reactive = mock(ReactiveExtensionClient.class);
        when(reactive.listAll(eq(Signup.class), isNull(), eq(Sort.unsorted())))
            .thenReturn(Flux.just(one));
        var client = mock(ExtensionClient.class);
        when(client.fetch(Signup.class, "retry-1")).thenReturn(Optional.of(one));
        var names = new java.util.ArrayList<String>();
        doAnswer(inv -> {
            SendRecord rec = inv.getArgument(0);
            names.add(rec.getMetadata().getName());
            if (names.size() == 1) throw new IllegalStateException("模拟乐观锁冲突");
            return rec;
        }).when(client).create(any(SendRecord.class));
        var mail = mock(GoodnightMailService.class);
        stubBatchWithCallback(mail, Map.of("r@qq.com", true));
        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.unsubscribedEmails()).thenReturn(Mono.just(Set.of()));
        var executor = new GoodnightSendExecutor(reactive, client, mail, unsubscribe,
            mock(ExchangeDistributionService.class), mock(GoodnightSetting.class),
            new GoodnightSendLock(), bodyStore());

        var result = executor.sendToAll(null, null).block();
        assertNotNull(result);
        assertEquals(1, result.sent());
        assertEquals(2, names.size(), "首次冲突后应重试一次");
        assertEquals(names.get(0), names.get(1), "重试必须复用同一 SendRecord 名，不得新建 UUID");
        assertTrue(names.get(0).startsWith("gn-rec-"), "幂等键须为确定性 SendRecord 名");
        assertEquals("SENT", one.getSpec().getStatus());
        verify(client, atLeastOnce()).update(any(Signup.class));
    }

    private static GoodnightSetting shuffleSetting() {
        var setting = mock(GoodnightSetting.class);
        var cfg = GoodnightSetting.defaults();
        cfg.setShuffleLetters(true);
        when(setting.get()).thenReturn(Mono.just(cfg));
        return setting;
    }

    private static GoodnightLetter.Letter enabledLetter(String title, String body) {
        var l = new GoodnightLetter.Letter();
        l.setTitle(title);
        l.setBody(body);
        l.setEnabled(true);
        return l;
    }

    private static GoodnightLetter letterTask(String name, String sendAt, String body) {
        var letter = new GoodnightLetter();
        var md = new Metadata();
        md.setName(name);
        letter.setMetadata(md);
        var spec = new GoodnightLetter.Spec();
        spec.setEnabled(true);
        spec.setSendAt(sendAt);
        spec.setTitle(name);
        spec.setMailSubject("主题");
        spec.setLetters(List.of(enabledLetter(name, body)));
        letter.setSpec(spec);
        return letter;
    }

    private static GoodnightLetter multiLetterTask(String name, String sendAt, String firstBody) {
        var letter = letterTask(name, sendAt, firstBody);
        letter.getSpec().setLetters(List.of(
            enabledLetter("第一封", firstBody),
            enabledLetter("第二封", "<p>乙</p>")));
        return letter;
    }

    private static run.halo.goodnight.GoodnightLetterBodyStore bodyStore() {
        return new run.halo.goodnight.GoodnightLetterBodyStore(
            java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "gn-test-bodies"));
    }
}
