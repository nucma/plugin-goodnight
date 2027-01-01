package run.halo.cardflip;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import reactor.core.publisher.Mono;

/**
 * 抽卡记录存储：把「身份 → 当天已抽卡」写到插件 ConfigMap 的 draw 键。
 *
 * <p>身份由服务端从客户端 IP 归一并哈希生成，不接受客户端自报 device 决定额度。
 * 读失败、解析失败一律向上传播而不是返回空表，避免一次瞬时错误清空当天记录。</p>
 *
 * <p>容量治理（HALO-147/237）：{@code v2|} 明细列表最多保留 100 条（仅用于去重与展示），
 * 当日额度计数单独保存在 {@code q|} 键中，不会被 100 条上限截断；超过身份上限时按最后活动
 * 时间只淘汰 {@code v2|} 明细，永不淘汰当日仍影响额度的 {@code q|} 计数与 {@code idem|} 幂等键，
 * 因此被淘汰的活跃用户不会重置额度或重复抽卡。</p>
 *
 * <p>写入采用「单次 fetch 的同一实体上合并修改再 update」：额度判定、追加记录与幂等键写入
 * 都在同一次读-改-写内完成，并发写靠乐观锁冲突重试，其它错误不重试以免重复记账。</p>
 */
@Component
public class CardFlipDrawStore {

    public static final String CONFIG_MAP_NAME = "cardflip-draw-records";
    public static final String DRAW_KEY = "draw";

    private static final String RECORD_PREFIX = "v2|";
    private static final String IDEM_PREFIX = "idem|";
    private static final String QUOTA_PREFIX = "q|";
    private static final String ACTIVE_PREFIX = "act|";
    private static final int MAX_IDEM_IDS = 50;
    private static final int MAX_RETRY = 5;
    /** 单 ConfigMap 容量护栏：明细身份键上限与单身份明细上限，防止读改写放大与 OOM（HALO-147）。 */
    static final int MAX_IDENTITIES_PER_DAY = 3000;
    static final int MAX_RECORDS_PER_IDENTITY = 100;

    private static final Logger log = LoggerFactory.getLogger(CardFlipDrawStore.class);

    private final ReactiveExtensionClient client;

    public CardFlipDrawStore(ReactiveExtensionClient client) {
        this.client = client;
    }

    private static final ObjectMapper MAPPER = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** 单次写入结果；quotaExhausted / duplicate 时不会落盘；replayed 表示幂等键命中未重复记账。 */
    public record DrawResult(List<String> drawn, boolean quotaExhausted, boolean duplicate, boolean replayed) {
        public DrawResult(List<String> drawn, boolean quotaExhausted, boolean duplicate) {
            this(drawn, quotaExhausted, duplicate, false);
        }

        public static DrawResult empty() {
            return new DrawResult(List.of(), false, false, false);
        }
    }

    private static String today() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
    }

    private static String keyOf(String identity) {
        return RECORD_PREFIX + today() + "|" + identity;
    }

    private static String idemKeyOf(String identity) {
        return IDEM_PREFIX + today() + "|" + identity;
    }

    private static String quotaKeyOf(String identity) {
        return QUOTA_PREFIX + today() + "|" + identity;
    }

    private static String activeKeyOf(String identity) {
        return ACTIVE_PREFIX + today() + "|" + identity;
    }

    private static boolean isCurrentKey(String key) {
        if (key == null) {
            return false;
        }
        String date = today();
        return key.startsWith(RECORD_PREFIX + date + "|")
            || key.startsWith(IDEM_PREFIX + date + "|")
            || key.startsWith(QUOTA_PREFIX + date + "|")
            || key.startsWith(ACTIVE_PREFIX + date + "|");
    }

    /** 今日全站已记录抽卡总条数（按独立额度计数汇总，不受单身份 100 条明细上限影响）。 */
    public Mono<Integer> todayDrawTotal() {
        String prefix = QUOTA_PREFIX + today() + "|";
        return readAll().map(all -> {
            int sum = 0;
            for (var entry : all.entrySet()) {
                if (entry.getKey() == null || !entry.getKey().startsWith(prefix)) {
                    continue;
                }
                sum += parseQuotaCount(entry.getValue(), entry.getKey());
            }
            // 兼容升级前只有 v2| 明细的存量数据
            String legacyPrefix = RECORD_PREFIX + today() + "|";
            for (var entry : all.entrySet()) {
                if (entry.getKey() == null || !entry.getKey().startsWith(legacyPrefix)) {
                    continue;
                }
                String identity = entry.getKey().substring(legacyPrefix.length());
                if (!all.containsKey(quotaKeyOf(identity))) {
                    sum += parseList(entry.getValue(), entry.getKey()).size();
                }
            }
            return sum;
        });
    }

    /** 读取某 identity 当天已抽卡片 id 列表。读失败不吞错，避免把额度误判为 0。 */
    public Mono<List<String>> drawnToday(String identity) {
        if (identity == null || identity.isBlank()) {
            return Mono.just(List.of());
        }
        final String key = keyOf(identity);
        return readAll().map(all -> parseList(all.get(key), key));
    }

    /**
     * 原子读-改-写记录一次抽卡；乐观锁冲突时重新读取并重算。
     * 每日额度、不允许重复与幂等键均由服务端在同一快照内校验。
     */
    public Mono<DrawResult> recordDraw(String identity, String cardId,
                                       int dailyDrawLimit, boolean allowDuplicates) {
        return recordDraw(identity, cardId, "", dailyDrawLimit, allowDuplicates);
    }

    /** 带请求幂等 ID 的记录；同一幂等 ID 重试时不再重复追加也不再重复计数。 */
    public Mono<DrawResult> recordDraw(String identity, String cardId, String requestId,
                                       int dailyDrawLimit, boolean allowDuplicates) {
        return recordWithRetry(identity, cardId, requestId, dailyDrawLimit, allowDuplicates, 0);
    }

    private Mono<DrawResult> recordWithRetry(String identity, String cardId, String requestId,
                                             int dailyDrawLimit, boolean allowDuplicates,
                                             int attempt) {
        if (identity == null || identity.isBlank()) {
            return Mono.just(DrawResult.empty());
        }
        final String key = keyOf(identity);
        final String idemKey = idemKeyOf(identity);
        final String quotaKey = quotaKeyOf(identity);
        final String activeKey = activeKeyOf(identity);
        final String reqId = requestId == null ? "" : requestId.trim();
        return CardFlipConfigMaps.fetch(client, CONFIG_MAP_NAME)
            .flatMap(cm -> {
                Map<String, String> data = cm.getData() == null
                    ? new HashMap<>() : new HashMap<>(cm.getData());
                List<String> existing = parseList(data.get(key), key);
                int usedToday = Math.max(parseQuotaCount(data.get(quotaKey), quotaKey), existing.size());

                // 幂等命中：同一请求重试不再追加也不再计数
                if (!reqId.isEmpty()) {
                    List<String> seen = parseIdemList(data.get(idemKey));
                    if (seen.contains(reqId)) {
                        return Mono.just(new DrawResult(existing, false, false, true));
                    }
                }
                if (dailyDrawLimit > 0 && usedToday >= dailyDrawLimit) {
                    return Mono.just(new DrawResult(existing, true, false));
                }
                if (!allowDuplicates && existing.contains(cardId)) {
                    return Mono.just(new DrawResult(existing, false, true));
                }

                List<String> updated = new ArrayList<>(existing);
                updated.add(cardId);
                while (updated.size() > MAX_RECORDS_PER_IDENTITY) {
                    updated.remove(0);
                }
                try {
                    data.put(key, MAPPER.writeValueAsString(updated));
                    // 独立计数键：明细列表截断到 100 条也不影响当日额度判定
                    data.put(quotaKey, String.valueOf(usedToday + 1));
                    data.put(activeKey, String.valueOf(System.currentTimeMillis()));
                    if (!reqId.isEmpty()) {
                        List<String> seen = parseIdemList(data.get(idemKey));
                        seen.add(reqId);
                        while (seen.size() > MAX_IDEM_IDS) {
                            seen.remove(0);
                        }
                        data.put(idemKey, MAPPER.writeValueAsString(seen));
                    }
                } catch (Exception e) {
                    return Mono.error(e);
                }
                // 只保留今天（含额度与幂等键）；明细超限时按最后活动淘汰旧明细，不动额度/幂等键
                pruneData(data, key);
                cm.setData(data);
                return client.update(cm).thenReturn(new DrawResult(updated, false, false));
            })
            .switchIfEmpty(Mono.defer(() -> {
                ConfigMap fresh = new ConfigMap();
                Metadata meta = new Metadata();
                meta.setName(CONFIG_MAP_NAME);
                fresh.setMetadata(meta);
                Map<String, String> data = new HashMap<>();
                List<String> updated = new ArrayList<>();
                updated.add(cardId);
                try {
                    data.put(key, MAPPER.writeValueAsString(updated));
                    data.put(quotaKey, "1");
                    data.put(activeKey, String.valueOf(System.currentTimeMillis()));
                    if (!reqId.isEmpty()) {
                        List<String> seen = new ArrayList<>();
                        seen.add(reqId);
                        data.put(idemKey, MAPPER.writeValueAsString(seen));
                    }
                } catch (Exception e) {
                    return Mono.<DrawResult>error(e);
                }
                fresh.setData(data);
                return client.create(fresh).thenReturn(new DrawResult(updated, false, false));
            }))
            .onErrorResume(e -> retryable(attempt, e)
                ? Mono.delay(Duration.ofMillis(60L * (attempt + 1)))
                    .then(recordWithRetry(identity, cardId, reqId, dailyDrawLimit, allowDuplicates, attempt + 1))
                : Mono.error(e));
    }

    /**
     * 只保留当日键；当明细身份键超过上限时，按最后活动时间淘汰最旧的非当前身份明细
     * （同时删其活动键），绝不删除当日额度计数 {@code q|} 与幂等键 {@code idem|}（HALO-237）。
     */
    private static void pruneData(Map<String, String> data, String currentKey) {
        data.keySet().removeIf(k -> !isCurrentKey(k));
        String prefix = RECORD_PREFIX + today() + "|";
        var identityKeys = data.keySet().stream()
            .filter(k -> k != null && k.startsWith(prefix) && !k.equals(currentKey))
            .sorted(java.util.Comparator.comparingLong(k ->
                parseLongSafe(data.get(ACTIVE_PREFIX + today() + "|"
                    + k.substring(prefix.length())))))
            .toList();
        int excess = identityKeys.size() + 1 - MAX_IDENTITIES_PER_DAY;
        if (excess > 0) {
            for (int i = 0; i < Math.min(excess, identityKeys.size()); i++) {
                String victim = identityKeys.get(i);
                String identity = victim.substring(prefix.length());
                data.remove(victim);
                data.remove(ACTIVE_PREFIX + today() + "|" + identity);
            }
        }
    }

    private static long parseLongSafe(String raw) {
        if (raw == null || raw.isBlank()) return 0L;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static int parseQuotaCount(String raw, String key) {
        if (raw == null || raw.isBlank()) return 0;
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            log.error("[cardflip] 额度计数解析失败，已拒绝按空覆盖 key={}: {}", key, e.toString());
            throw new IllegalStateException("抽卡额度数据损坏，请人工检查 " + CONFIG_MAP_NAME, e);
        }
    }

    /** 仅解析失败抛错（绝不按空列表覆盖原记录）。null/空白视为尚无记录。 */
    private static List<String> parseList(String raw, String key) {
        if (raw == null || raw.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<String> list = MAPPER.readValue(raw,
                MAPPER.getTypeFactory().constructCollectionType(List.class, String.class));
            return list == null ? new ArrayList<>() : new ArrayList<>(list);
        } catch (Exception e) {
            log.error("[cardflip] 抽卡记录解析失败，已拒绝按空覆盖 key={}: {}", key, e.toString());
            throw new IllegalStateException("抽卡记录数据损坏，请人工检查 " + CONFIG_MAP_NAME, e);
        }
    }

    private static List<String> parseIdemList(String raw) {
        if (raw == null || raw.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<String> list = MAPPER.readValue(raw,
                MAPPER.getTypeFactory().constructCollectionType(List.class, String.class));
            return list == null ? new ArrayList<>() : new ArrayList<>(list);
        } catch (Exception e) {
            log.warn("[cardflip] 幂等键记录解析失败，按空处理: {}", e.toString());
            return new ArrayList<>();
        }
    }

    private Mono<Map<String, String>> readAll() {
        return CardFlipConfigMaps.fetch(client, CONFIG_MAP_NAME)
            .map(cm -> {
                Map<String, String> data = cm.getData() == null
                    ? new HashMap<>() : new HashMap<>(cm.getData());
                return data;
            })
            .defaultIfEmpty(new HashMap<String, String>());
    }

    /** 只对乐观锁/并发创建冲突重试；写成功但响应失败等其它错误不重试，避免重复记账。 */
    private boolean retryable(int attempt, Throwable e) {
        if (attempt >= MAX_RETRY) {
            log.warn("抽卡记录写入失败: {}", e.toString());
            return false;
        }
        if (!isConflict(e)) {
            log.warn("抽卡记录写入失败（非冲突错误，不重试）: {}", e.toString());
            return false;
        }
        log.debug("抽卡记录写入冲突重试第 {} 次: {}", attempt + 1, e.toString());
        return true;
    }

    private static boolean isConflict(Throwable error) {
        Throwable cursor = error;
        while (cursor != null) {
            var text = String.valueOf(cursor.getMessage());
            var lower = text.toLowerCase(java.util.Locale.ROOT);
            if (text.contains("409") || text.contains("OptimisticLock")
                || text.contains("Conflict") || text.contains("AlreadyExists")
                || lower.contains("already exists") || lower.contains("optimistic lock")
                || text.contains("VersionMismatch")) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }
}
