package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/** 发信状态按成败精确回写单测（失败者不再被误标已发信）。 */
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

    @Test
    void 成功标已发失败标失败并可重试() {
        var ok = signup("ok-1", "AA@QQ.com");   // 大写，验证大小写归一
        var bad = signup("bad-1", "bb@qq.com");
        var reactive = mock(ReactiveExtensionClient.class);
        when(reactive.listAll(eq(Signup.class), isNull(), isNull()))
            .thenReturn(Flux.just(ok, bad));
        var client = mock(ExtensionClient.class);
        when(client.fetch(Signup.class, "ok-1")).thenReturn(Optional.of(ok));
        when(client.fetch(Signup.class, "bad-1")).thenReturn(Optional.of(bad));
        var mail = mock(GoodnightMailService.class);
        when(mail.sendBatch(anyList(), any(), any(), anyBoolean(), anyBoolean())).thenReturn(Mono.just(
            new GoodnightMailService.SendResult(1, 1,
                Map.of("aa@qq.com", true, "bb@qq.com", false))));

        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.unsubscribedEmails()).thenReturn(Mono.just(java.util.Set.of()));
        var executor = new GoodnightSendExecutor(reactive, client, mail, unsubscribe,
            mock(ExchangeDistributionService.class), mock(GoodnightSetting.class));
        var result = executor.sendToAll(null, null).block();

        assertNotNull(result);
        assertEquals(1, result.sent());
        assertEquals(1, result.failed());
        assertEquals(2, result.total());
        assertEquals("SENT", ok.getSpec().getStatus(), "投递成功应标 SENT");
        assertNotNull(ok.getSpec().getSentAt());
        assertNull(ok.getSpec().getFailReason());
        assertEquals("FAILED", bad.getSpec().getStatus(), "投递失败应标 FAILED，不能误标已发");
        assertNull(bad.getSpec().getSentAt(), "失败者不应有发信时间");
        assertNotNull(bad.getSpec().getFailReason());
        verify(client, times(2)).update(any(Signup.class));
    }

    @Test
    void 整批异常时全部标失败而非已发() {
        var one = signup("x-1", "x@qq.com");
        var reactive = mock(ReactiveExtensionClient.class);
        when(reactive.listAll(eq(Signup.class), isNull(), isNull()))
            .thenReturn(Flux.just(one));
        var client = mock(ExtensionClient.class);
        when(client.fetch(Signup.class, "x-1")).thenReturn(Optional.of(one));
        var mail = mock(GoodnightMailService.class);
        // 模拟 onErrorReturn：整批失败，outcomes 全 false
        when(mail.sendBatch(anyList(), any(), any(), anyBoolean(), anyBoolean())).thenReturn(Mono.just(
            new GoodnightMailService.SendResult(0, 1, Map.of("x@qq.com", false))));

        var unsubscribe = mock(UnsubscribeService.class);
        when(unsubscribe.unsubscribedEmails()).thenReturn(Mono.just(java.util.Set.of()));
        var executor = new GoodnightSendExecutor(reactive, client, mail, unsubscribe,
            mock(ExchangeDistributionService.class), mock(GoodnightSetting.class));
        executor.sendToAll(null, null).block();

        assertEquals("FAILED", one.getSpec().getStatus(), "整批失败也不能标 SENT");
    }
}
