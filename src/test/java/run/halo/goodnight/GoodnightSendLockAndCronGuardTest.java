package run.halo.goodnight;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;

/** HALO-045：ConfigMap 乐观锁发信租约（fencing token）与升级 cron 备份恢复。 */
class GoodnightSendLockAndCronGuardTest {

    /** 极简内存 ExtensionClient：只覆盖 ConfigMap/GoodnightSchedule 的 fetch/create/update。 */
    private static ExtensionClient memoryClient(Map<String, Object> store) {
        var client = mock(ExtensionClient.class);
        when(client.fetch(any(Class.class), anyString())).thenAnswer(invocation -> {
            Class<?> type = invocation.getArgument(0);
            String name = invocation.getArgument(1);
            var value = store.get(key(type, name));
            return value == null ? Optional.empty() : Optional.of(value);
        });
        doAnswer(invocation -> {
            var ext = invocation.getArgument(0);
            store.put(key(ext.getClass(), nameOf(ext)), ext);
            return null;
        }).when(client).create(any());
        doAnswer(invocation -> {
            var ext = invocation.getArgument(0);
            store.put(key(ext.getClass(), nameOf(ext)), ext);
            return null;
        }).when(client).update(any());
        return client;
    }

    private static String key(Class<?> type, String name) {
        return type.getSimpleName() + ":" + name;
    }

    private static String nameOf(Object ext) {
        if (ext instanceof ConfigMap cm) {
            return cm.getMetadata().getName();
        }
        if (ext instanceof GoodnightSchedule schedule) {
            return schedule.getMetadata().getName();
        }
        throw new IllegalArgumentException("unsupported extension: " + ext.getClass());
    }

    @Test
    void distributedLeaseExcludesAnotherInstanceAndFenceIncreases() {
        var store = new HashMap<String, Object>();
        var client = memoryClient(store);
        var first = new GoodnightSendLock(client);
        var second = new GoodnightSendLock(client);

        String t1 = first.acquire();
        assertThat(t1).isNotNull();
        assertThat(first.currentFence()).isEqualTo(1L);
        assertThat(second.acquire()).isNull();
        assertThat(second.isBusy()).isTrue();

        // 模拟另一个 JVM（进程级 HOLDER 为空，但 ConfigMap 租约仍在）：必须被远端租约挡住
        setLocalHolder(null);
        assertThat(first.isBusy()).isTrue();
        assertThat(second.acquire()).isNull();
        setLocalHolder(t1);

        assertThat(first.release(t1)).isTrue();
        assertThat(first.isBusy()).isFalse();
        String t2 = second.acquire();
        assertThat(t2).isNotNull();
        assertThat(second.currentFence()).isEqualTo(2L);
        assertThat(first.acquire()).isNull();
        assertThat(second.release(t2)).isTrue();
    }

    @SuppressWarnings("unchecked")
    private static void setLocalHolder(String token) {
        try {
            var field = GoodnightSendLock.class.getDeclaredField("HOLDER");
            field.setAccessible(true);
            ((java.util.concurrent.atomic.AtomicReference<String>) field.get(null)).set(token);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void cronGuardBacksUpUserCronAndRestoresAfterYamlReset() {
        var store = new HashMap<String, Object>();
        var client = memoryClient(store);
        var schedule = new GoodnightSchedule();
        var meta = new Metadata();
        meta.setName(GoodnightScheduleReconciler.SCHEDULE_NAME);
        schedule.setMetadata(meta);
        var spec = new GoodnightSchedule.Spec();
        spec.setCron(GoodnightCronGuard.DEFAULT_CRON);
        schedule.setSpec(spec);
        store.put(key(GoodnightSchedule.class, meta.getName()), schedule);

        var guard = new GoodnightCronGuard(client);
        guard.backup("0 0 20 * * *");
        // 模拟插件升级时扩展 YAML 把用户 cron 覆盖回默认值
        spec.setCron(GoodnightCronGuard.DEFAULT_CRON);
        guard.restoreOnStart();
        assertThat(spec.getCron()).isEqualTo("0 0 20 * * *");
    }
}
