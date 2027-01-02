package run.halo.cardflip;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/** 抽卡存储安全契约：单实体合并更新、读失败不按空、损坏不覆盖、幂等重放与仅冲突重试。 */
class CardFlipStoreTest {

    private static String today() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
    }

    private static ConfigMap cm(String name, Map<String, String> data) {
        var cm = new ConfigMap();
        var meta = new Metadata();
        meta.setName(name);
        // 真实 fetched ConfigMap 一定带 resourceVersion，isNew 判据据此区分新建/更新
        meta.setVersion(1L);
        cm.setMetadata(meta);
        cm.setData(new HashMap<>(data));
        return cm;
    }

    /* ---------------- CardFlipDrawStore ---------------- */

    private static String drawKey(String identity) {
        return "v2|" + today() + "|" + identity;
    }

    private static String idemKey(String identity) {
        return "idem|" + today() + "|" + identity;
    }

    private static String quotaKey(String identity) {
        return "q|" + today() + "|" + identity;
    }

    private static String quotaMapName() {
        return CardFlipDrawStore.QUOTA_CONFIG_MAP_PREFIX + today();
    }

    private static String sha256(String raw) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void drawRecordUpdatesSameEntityAndStoresIdempotencyKey() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipDrawStore(client);
        var key = drawKey("id-a");
        var existing = cm(CardFlipDrawStore.CONFIG_MAP_NAME, Map.of(key, "[\"c1\"]"));
        var quotaCm = cm(quotaMapName(), Map.of());
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipDrawStore.CONFIG_MAP_NAME)))
            .thenReturn(Mono.just(existing));
        when(client.fetch(eq(ConfigMap.class), eq(quotaMapName())))
            .thenReturn(Mono.just(quotaCm));
        when(client.update(any(ConfigMap.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        var result = store.recordDraw("id-a", "c2", "req-1", 5, false).block();

        assertThat(result.drawn()).containsExactly("c1", "c2");
        assertThat(result.usedToday()).isEqualTo(2);
        assertThat(result.quotaExhausted()).isFalse();
        assertThat(result.duplicate()).isFalse();
        assertThat(result.replayed()).isFalse();
        var captor = ArgumentCaptor.forClass(ConfigMap.class);
        verify(client, times(2)).update(captor.capture());
        var saved = captor.getAllValues().stream()
            .filter(c -> CardFlipDrawStore.CONFIG_MAP_NAME.equals(c.getMetadata().getName()))
            .findFirst().orElseThrow().getData();
        var savedQuota = captor.getAllValues().stream()
            .filter(c -> quotaMapName().equals(c.getMetadata().getName()))
            .findFirst().orElseThrow().getData();
        assertThat(saved.get(key)).contains("c1").contains("c2");
        assertThat(savedQuota.get(quotaKey("id-a"))).isEqualTo("2");
        assertThat(savedQuota.get(idemKey("id-a"))).contains(sha256("req-1")).doesNotContain("req-1");
        assertThat(savedQuota.get("d|" + today() + "|id-a")).contains("c1").contains("c2");
    }

    @Test
    void drawReadFailurePropagatesAndNeverWritesEmpty() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipDrawStore(client);
        when(client.fetch(eq(ConfigMap.class), eq(quotaMapName())))
            .thenReturn(Mono.just(cm(quotaMapName(), Map.of())));
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipDrawStore.CONFIG_MAP_NAME)))
            .thenReturn(Mono.error(new RuntimeException("db unavailable")));

        assertThatThrownBy(() -> store.recordDraw("id-a", "c1", "req-1", 5, false).block())
            .hasMessageContaining("db unavailable");
        verify(client, never()).update(any(ConfigMap.class));
        verify(client, never()).create(any(ConfigMap.class));
    }

    @Test
    void drawCorruptRecordFailsClosedAndIsNotOverwritten() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipDrawStore(client);
        var key = drawKey("id-a");
        when(client.fetch(eq(ConfigMap.class), eq(quotaMapName())))
            .thenReturn(Mono.just(cm(quotaMapName(), Map.of())));
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipDrawStore.CONFIG_MAP_NAME)))
            .thenReturn(Mono.just(cm(CardFlipDrawStore.CONFIG_MAP_NAME, Map.of(key, "{broken"))));

        assertThatThrownBy(() -> store.recordDraw("id-a", "c1", "req-1", 5, false).block())
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.drawnToday("id-a").block())
            .isInstanceOf(IllegalStateException.class);
        verify(client, never()).update(any(ConfigMap.class));
    }

    @Test
    void drawIdempotentReplayDoesNotAppendTwice() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipDrawStore(client);
        var key = drawKey("id-a");
        var existing = cm(CardFlipDrawStore.CONFIG_MAP_NAME, Map.of(key, "[\"c1\"]"));
        var quotaCm = cm(quotaMapName(),
            Map.of(idemKey("id-a"), "[\"" + sha256("req-1") + "\"]", quotaKey("id-a"), "1"));
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipDrawStore.CONFIG_MAP_NAME)))
            .thenReturn(Mono.just(existing));
        when(client.fetch(eq(ConfigMap.class), eq(quotaMapName())))
            .thenReturn(Mono.just(quotaCm));

        // HALO-321：幂等命中且明细已含 c1 时不重复追加、不写盘
        var intact = store.recordDraw("id-a", "c1", "req-1", 5, false).block();

        assertThat(intact.replayed()).isTrue();
        assertThat(intact.drawn()).containsExactly("c1");
        verify(client, never()).update(any(ConfigMap.class));
    }

    @Test
    void drawIdempotentReplayRepairsMissingDetail() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipDrawStore(client);
        var key = drawKey("id-a");
        var existing = cm(CardFlipDrawStore.CONFIG_MAP_NAME, Map.of(key, "[\"c1\"]"));
        var quotaCm = cm(quotaMapName(),
            Map.of(idemKey("id-a"), "[\"" + sha256("req-1") + "\"]", quotaKey("id-a"), "1"));
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipDrawStore.CONFIG_MAP_NAME)))
            .thenReturn(Mono.just(existing));
        when(client.fetch(eq(ConfigMap.class), eq(quotaMapName())))
            .thenReturn(Mono.just(quotaCm));
        when(client.update(any(ConfigMap.class)))
            .thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        // HALO-321：此前 detail 写失败但 quota/idem 已落盘时，重放补写明细而不重复扣额度
        var result = store.recordDraw("id-a", "c2", "req-1", 5, false).block();

        assertThat(result.replayed()).isTrue();
        assertThat(result.drawn()).containsExactly("c1", "c2");
        assertThat(result.usedToday()).isEqualTo(1);
        verify(client, times(1)).update(any(ConfigMap.class));
    }

    @Test
    void drawQuotaRejectsWithoutWriting() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipDrawStore(client);
        var key = drawKey("id-a");
        when(client.fetch(eq(ConfigMap.class), eq(quotaMapName())))
            .thenReturn(Mono.just(cm(quotaMapName(), Map.of(quotaKey("id-a"), "1"))));
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipDrawStore.CONFIG_MAP_NAME)))
            .thenReturn(Mono.just(cm(CardFlipDrawStore.CONFIG_MAP_NAME, Map.of(key, "[\"c1\"]"))));

        var result = store.recordDraw("id-a", "c2", "req-1", 1, false).block();

        assertThat(result.quotaExhausted()).isTrue();
        verify(client, never()).update(any(ConfigMap.class));
    }

    @Test
    void drawWriteResponseFailureIsNotRetried() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipDrawStore(client);
        var key = drawKey("id-a");
        when(client.fetch(eq(ConfigMap.class), eq(quotaMapName())))
            .thenAnswer(inv -> Mono.just(cm(quotaMapName(), Map.of())));
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipDrawStore.CONFIG_MAP_NAME)))
            .thenAnswer(inv -> Mono.just(cm(CardFlipDrawStore.CONFIG_MAP_NAME, Map.of(key, "[\"c1\"]"))));
        when(client.update(any(ConfigMap.class))).thenReturn(Mono.error(new RuntimeException("response timeout")));

        assertThatThrownBy(() -> store.recordDraw("id-a", "c2", "req-1", 5, false).block())
            .hasMessageContaining("response timeout");
        verify(client, times(1)).update(any(ConfigMap.class));
        verify(client, times(1)).fetch(eq(ConfigMap.class), eq(CardFlipDrawStore.CONFIG_MAP_NAME));
    }

    @Test
    void drawOptimisticLockConflictRetriesAgainstFreshState() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipDrawStore(client);
        var key = drawKey("id-a");
        when(client.fetch(eq(ConfigMap.class), eq(quotaMapName())))
            .thenAnswer(inv -> Mono.just(cm(quotaMapName(), Map.of())));
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipDrawStore.CONFIG_MAP_NAME)))
            .thenAnswer(inv -> Mono.just(cm(CardFlipDrawStore.CONFIG_MAP_NAME, Map.of(key, "[\"c1\"]"))));
        when(client.update(any(ConfigMap.class)))
            .thenReturn(Mono.error(new RuntimeException("409 Conflict: optimistic lock")))
            .thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        var result = store.recordDraw("id-a", "c2", "req-1", 5, false).block();

        assertThat(result.drawn()).containsExactly("c1", "c2");
        verify(client, times(3)).update(any(ConfigMap.class));
    }

    @Test
    void quotaAndDedupSurviveDetailTruncation() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipDrawStore(client);
        var key = drawKey("id-c");
        // 明细已达 100 条上限，但独立 q| 计数只有 3：剩余额度仍按 q| 计算
        var fullDetail = new java.util.ArrayList<String>();
        for (int i = 0; i < 100; i++) fullDetail.add("c" + i);
        var detailJson = "[\"" + String.join("\",\"", fullDetail) + "\"]";
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipDrawStore.CONFIG_MAP_NAME)))
            .thenReturn(Mono.just(cm(CardFlipDrawStore.CONFIG_MAP_NAME, Map.of(key, detailJson))));
        when(client.fetch(eq(ConfigMap.class), eq(quotaMapName())))
            .thenReturn(Mono.just(cm(quotaMapName(), Map.of(quotaKey("id-c"), "3"))));

        var result = store.recordDraw("id-c", "c0", "req-x", 5, false).block();

        assertThat(result.duplicate()).isTrue();
        assertThat(result.usedToday()).isEqualTo(3);
        assertThat(result.drawn()).hasSize(100);
        verify(client, never()).update(any(ConfigMap.class));
    }

    @Test
    void pruneExpiredShardsDeletesOnlyStaleShards() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipDrawStore(client);
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipDrawStore.CONFIG_MAP_NAME)))
            .thenReturn(Mono.just(cm(CardFlipDrawStore.CONFIG_MAP_NAME, Map.of())));
        when(client.listAllNames(eq(ConfigMap.class), any(), any()))
            .thenReturn(reactor.core.publisher.Flux.just(
                CardFlipDrawStore.QUOTA_CONFIG_MAP_PREFIX + "2020-01-01",
                CardFlipDrawStore.QUOTA_CONFIG_MAP_PREFIX + today(),
                "other-configmap"));
        when(client.fetch(eq(ConfigMap.class),
            eq(CardFlipDrawStore.QUOTA_CONFIG_MAP_PREFIX + "2020-01-01")))
            .thenReturn(Mono.just(cm(CardFlipDrawStore.QUOTA_CONFIG_MAP_PREFIX + "2020-01-01", Map.of())));
        when(client.delete(any(ConfigMap.class))).thenReturn(Mono.empty());

        store.pruneExpiredShards().block();

        verify(client, times(1)).delete(any(ConfigMap.class));
    }

    /* ---------------- CardFlipStatsStore ---------------- */

    @Test
    void statsCorruptDataIsNeverReplacedByTodayCount() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipStatsStore(client);
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipStatsStore.CONFIG_MAP_NAME)))
            .thenReturn(Mono.just(cm(CardFlipStatsStore.CONFIG_MAP_NAME, Map.of("stats", "{broken"))));

        assertThatThrownBy(() -> store.get().block()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.ensureInitialized(Mono.just(7L)).block())
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.incrementTotal(Mono.just(7L)).block())
            .isInstanceOf(IllegalStateException.class);
        verify(client, never()).update(any(ConfigMap.class));
        verify(client, never()).create(any(ConfigMap.class));
    }

    @Test
    void statsReadFailureIsErrorNotZero() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipStatsStore(client);
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipStatsStore.CONFIG_MAP_NAME)))
            .thenReturn(Mono.error(new RuntimeException("etcd down")));

        assertThatThrownBy(() -> store.get().block()).hasMessageContaining("etcd down");
    }

    @Test
    void statsInitializesOnceWithMarkerWhenNeverInitialized() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipStatsStore(client);
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipStatsStore.CONFIG_MAP_NAME)))
            .thenReturn(Mono.just(cm(CardFlipStatsStore.CONFIG_MAP_NAME, Map.of())));
        when(client.update(any(ConfigMap.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        var result = store.ensureInitialized(Mono.just(3L)).block();

        assertThat(result.totalDrawCount()).isEqualTo(3L);
        var captor = ArgumentCaptor.forClass(ConfigMap.class);
        verify(client).update(captor.capture());
        var statsPayload = captor.getValue().getData().get("stats");
        assertThat(statsPayload).contains("\"totalDrawCount\":3").contains("\"initialized\":true");
    }

    @Test
    void statsWriteResponseFailureDoesNotDoubleIncrement() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipStatsStore(client);
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipStatsStore.CONFIG_MAP_NAME)))
            .thenAnswer(inv -> Mono.just(cm(CardFlipStatsStore.CONFIG_MAP_NAME,
                Map.of("stats", "{\"totalDrawCount\":10,\"updatedAt\":\"\"}"))));
        when(client.update(any(ConfigMap.class))).thenReturn(Mono.error(new RuntimeException("response timeout")));

        assertThatThrownBy(() -> store.incrementTotal(Mono.just(1L)).block())
            .hasMessageContaining("response timeout");
        verify(client, times(1)).update(any(ConfigMap.class));
    }

    @Test
    void statsRetriesOnlyOnConflict() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipStatsStore(client);
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipStatsStore.CONFIG_MAP_NAME)))
            .thenAnswer(inv -> Mono.just(cm(CardFlipStatsStore.CONFIG_MAP_NAME,
                Map.of("stats", "{\"totalDrawCount\":10,\"updatedAt\":\"\"}"))));
        when(client.update(any(ConfigMap.class)))
            .thenReturn(Mono.error(new RuntimeException("409 Conflict")))
            .thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        var total = store.incrementTotal(Mono.just(1L)).block();

        assertThat(total).isEqualTo(11L);
        verify(client, times(2)).update(any(ConfigMap.class));
    }

    @Test
    void statsResetKeepsExplicitZero() {
        var client = mock(ReactiveExtensionClient.class);
        var store = new CardFlipStatsStore(client);
        when(client.fetch(eq(ConfigMap.class), eq(CardFlipStatsStore.CONFIG_MAP_NAME)))
            .thenAnswer(inv -> Mono.just(cm(CardFlipStatsStore.CONFIG_MAP_NAME,
                Map.of("stats", "{\"totalDrawCount\":42,\"updatedAt\":\"\"}"))));
        when(client.update(any(ConfigMap.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        var total = store.resetTotal().block();

        assertThat(total).isZero();
        assertThat(List.of(total)).hasSize(1);
    }
}
