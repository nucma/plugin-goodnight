package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionClient;

/** 定时控制器防重复：全局锁冲突重排队、异常中断不整批自动重跑。 */
class GoodnightReconcilerLockTest {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private static GoodnightLetter dueLetter() {
        var letter = new GoodnightLetter();
        var md = new run.halo.app.extension.Metadata();
        md.setName("letter-1");
        letter.setMetadata(md);
        var spec = new GoodnightLetter.Spec();
        spec.setTitle("今晚晚安");
        spec.setEnabled(true);
        spec.setSendAt(LocalDateTime.now(GoodnightLetterReconciler.ZONE_ID)
            .minusMinutes(5).withNano(0).format(FMT));
        spec.setMailSubject("主题");
        spec.setMailBody("<p>正文</p>");
        letter.setSpec(spec);
        letter.setStatus(new GoodnightLetter.Status());
        return letter;
    }

    @Test
    void 定时信遇全局锁占用时释放sending并一分钟后重试() {
        var letter = dueLetter();
        var client = mock(ExtensionClient.class);
        when(client.fetch(GoodnightLetter.class, "letter-1")).thenReturn(Optional.of(letter));
        var executor = mock(GoodnightSendExecutor.class);
        when(executor.sendLetter(any())).thenReturn(
            Mono.error(new SendLockBusyException("已有发信或补发任务正在执行中，请勿重复触发")));

        var reconciler = new GoodnightLetterReconciler(client, executor, new GoodnightLetterBodyStore(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "gn-test-bodies")));
        var result = reconciler.reconcile(new run.halo.app.extension.controller.Reconciler.Request("letter-1"));

        assertTrue(result.reEnqueue(), "尚未发出任何邮件，应重排队而不是丢弃本次定时");
        assertEquals(Duration.ofMinutes(1), result.retryAfter());
        assertFalse(letter.getStatus().isSending(), "sending 标记必须释放");
        assertFalse(letter.getStatus().isSent(), "锁冲突未发信不能标已发");
        assertTrue(letter.getSpec().isEnabled(), "锁冲突不能自动停用任务");
        verify(executor, times(1)).sendLetter(any());
    }

    @Test
    void 定时信异常中断时停止自动重试防整批重发() {
        var letter = dueLetter();
        var client = mock(ExtensionClient.class);
        when(client.fetch(GoodnightLetter.class, "letter-1")).thenReturn(Optional.of(letter));
        var executor = mock(GoodnightSendExecutor.class);
        when(executor.sendLetter(any())).thenReturn(Mono.error(new RuntimeException("模拟中断")));

        var reconciler = new GoodnightLetterReconciler(client, executor, new GoodnightLetterBodyStore(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "gn-test-bodies")));
        var result = reconciler.reconcile(new run.halo.app.extension.controller.Reconciler.Request("letter-1"));

        assertFalse(result.reEnqueue(), "异常中断后不得交给框架自动整批重跑");
        assertTrue(letter.getStatus().isSent(), "标记已结束防止下次到点重复扫入");
        assertFalse(letter.getStatus().isSending());
        assertFalse(letter.getSpec().isEnabled(), "异常中断后自动停用该任务");
        assertTrue(letter.getStatus().getMessage().contains("失败补发"));
        verify(executor, times(1)).sendLetter(any());
    }

    private static GoodnightSchedule onceSchedule() {
        var task = new GoodnightSchedule();
        var md = new run.halo.app.extension.Metadata();
        md.setName(GoodnightScheduleReconciler.SCHEDULE_NAME);
        task.setMetadata(md);
        task.getMetadata().setCreationTimestamp(java.time.Instant.now().minusSeconds(3600));
        var spec = new GoodnightSchedule.Spec();
        spec.setEnabled(true);
        spec.setSendAt(LocalDateTime.now(GoodnightScheduleReconciler.ZONE_ID)
            .minusMinutes(5).withNano(0).format(FMT));
        spec.setMailSubject("主题");
        spec.setMailBody("<p>正文</p>");
        task.setSpec(spec);
        task.setStatus(new GoodnightSchedule.Status());
        return task;
    }

    @Test
    void 旧定点配置遇锁占用时不写lastRunAt并推迟重试() {
        var task = onceSchedule();
        var client = mock(ExtensionClient.class);
        when(client.fetch(GoodnightSchedule.class, task.getMetadata().getName())).thenReturn(Optional.of(task));
        var executor = mock(GoodnightSendExecutor.class);
        when(executor.sendToAll(any(), any())).thenReturn(
            Mono.error(new SendLockBusyException("已有发信或补发任务正在执行中，请勿重复触发")));

        var reconciler = new GoodnightScheduleReconciler(client, executor);
        var result = reconciler.reconcile(new run.halo.app.extension.controller.Reconciler.Request(task.getMetadata().getName()));

        assertTrue(result.reEnqueue());
        assertEquals(Duration.ofMinutes(1), result.retryAfter());
        assertNull(task.getStatus().getLastRunAt(), "未发出的任务不能推进 lastRunAt，否则永远不再执行");
        assertTrue(task.getSpec().isEnabled());
    }

    @Test
    void 旧定点配置异常中断时写lastRunAt并停用防重试() {
        var task = onceSchedule();
        var client = mock(ExtensionClient.class);
        when(client.fetch(GoodnightSchedule.class, task.getMetadata().getName())).thenReturn(Optional.of(task));
        var executor = mock(GoodnightSendExecutor.class);
        when(executor.sendToAll(any(), any())).thenReturn(Mono.error(new RuntimeException("模拟故障")));

        var reconciler = new GoodnightScheduleReconciler(client, executor);
        var result = reconciler.reconcile(new run.halo.app.extension.controller.Reconciler.Request(task.getMetadata().getName()));

        assertFalse(result.reEnqueue());
        assertNotNull(task.getStatus().getLastRunAt());
        assertFalse(task.getSpec().isEnabled());
        assertTrue(task.getStatus().getMessage().contains("失败补发"));
    }
}
