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
 * <p>容量治理与按日分片（HALO-147/237/284/285）：{@code v2|} 明细列表最多保留 100 条（仅展示），
 * 当日额度 {@code q|}、幂等 {@code idem|}、去重 {@code d|} 与活动键独立保存在按日分片的
 * {@code cardflip-draw-quota-YYYY-MM-DD} ConfigMap 中；过期分片与超额身份按最后活动时间淘汰，
 * 单日身份总量有硬护栏，绝不因明细截断/淘汰而重置额度或让已抽卡重复抽到。</p>
 *
 * <p>写入采用「同一实体上合并修改再 update」+ 乐观锁冲突重试；其它错误不重试以免重复记账。</p>
 */
@Component
public class CardFlipDrawStore {

    public static final String CONFIG_MAP_NAME = "cardflip-draw-records";
    public static final String QUOTA_CONFIG_MAP_PREFIX = "cardflip-draw-quota-";
    public static final String DRAW_KEY = "draw";

    private static final String RECORD_PREFIX = "v2|";
    private static final String IDEM_PREFIX = "idem|";
    private static final String QUOTA_PREFIX = "q|";
    private static final String ACTIVE_PREFIX = "act|";
    private static final String DEDUP_PREFIX = "d|";
    private static final int MAX_IDEM_IDS = 500;
    private static final int MAX_DEDUP_IDS = 500;
    private static final int MAX_RETRY = 5;
    /** 容量护栏（HALO-147/285）：明细身份键、配额分片身份键与单身份明细上限。 */
    static final int MAX_IDENTITIES_PER_DAY = 3000;
    static final int MAX_QUOTA_IDENTITIES_PER_DAY = 6000;
    static final int MAX_RECORDS_PER_IDENTITY = 100;

    private static final Logger log = LoggerFactory.getLogger(CardFlipDrawStore.class);

    private final ReactiveExtensionClient client;

    public CardFlipDrawStore(ReactiveExtensionClient client) {
        this.client = client;
    }

    private static final ObjectMapper MAPPER = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** 单次写入结果；quotaExhausted / duplicate 时不会落盘；replayed 表示幂等键命中未重复记账。 */
    public record DrawResult(List<String> drawn, boolean quotaExhausted, boolean duplicate,
                             boolean replayed, int usedToday) {
        public DrawResult(List<String> drawn, boolean quotaExhausted, boolean duplicate) {
            this(drawn, quotaExhausted, duplicate, false, drawn.size());
        }

        public DrawResult(List<String> drawn, boolean quotaExhausted, boolean duplicate, boolean replayed) {
            this(drawn, quotaExhausted, duplicate, replayed, drawn.size());
        }

        public static DrawResult empty() {
            return new DrawResult(List.of(), false, false, false, 0);
        }
    }

    private static String today() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
    }

    static String quotaConfigMapName() {
        return QUOTA_CONFIG_MAP_PREFIX + today();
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

    private static String dedupKeyOf(String identity) {
        return DEDUP_PREFIX + today() + "|" + identity;
    }

    private static boolean isCurrentKey(String key) {
        if (key == null) {
            return false;
        }
        String date = today();
        return key.startsWith(RECORD_PREFIX + date + "|")
            || key.startsWith(IDEM_PREFIX + date + "|")
            || key.startsWith(QUOTA_PREFIX + date + "|")
            || key.startsWith(ACTIVE_PREFIX + date + "|")
            || key.startsWith(DEDUP_PREFIX + date + "|");
    }

    /** 今日全站已记录抽卡总条数（按独立额度计数汇总，不受单身份 100 条明细上限影响）。 */
    public Mono<Integer> todayDrawTotal() {
        String prefix = QUOTA_PREFIX + today() + "|";
        return Mono.zip(readQuotaAll(), readAll()).map(tuple -> {
            var quota = tuple.getT1();
            var detail = tuple.getT2();
            int sum = 0;
            for (var entry : quota.entrySet()) {
                if (entry.getKey() == null || !entry.getKey().startsWith(prefix)) {
                    continue;
                }
                sum += parseQuotaCount(entry.getValue(), entry.getKey());
            }
            // 兼容升级前只有 v2| 明细的存量数据
            String legacyPrefix = RECORD_PREFIX + today() + "|";
            for (var entry : detail.entrySet()) {
                if (entry.getKey() == null || !entry.getKey().startsWith(legacyPrefix)) {
                    continue;
                }
                String identity = entry.getKey().substring(legacyPrefix.length());
                if (!quota.containsKey(quotaKeyOf(identity))) {
                    sum += parseList(entry.getValue(), entry.getKey()).size();
                }
            }
            return sum;
        });
    }

    /** 今日已用额度（来自独立 q| 计数，明细截断/淘汰不影响）。 */
    public Mono<Integer> usedToday(String identity) {
        if (identity == null || identity.isBlank()) {
            return Mono.just(0);
        }
        return Mono.zip(readQuotaAll(), drawnToday(identity)).map(tuple ->
            usedTodayOf(tuple.getT1().get(quotaKeyOf(identity)), quotaKeyOf(identity),
                tuple.getT2().size()));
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
        final String dedupKey = dedupKeyOf(identity);
        final String reqId = requestId == null ? "" : requestId.trim();
        return Mono.zip(fetchOptional(quotaConfigMapName()), fetchOptional(CONFIG_MAP_NAME))
            .flatMap(tuple -> {
                var quotaCm = tuple.getT1().orElse(null);
                var detailCm = tuple.getT2().orElse(null);
                Map<String, String> quota = quotaCm == null || quotaCm.getData() == null
                    ? new HashMap<>() : new HashMap<>(quotaCm.getData());
                Map<String, String> detail = detailCm == null || detailCm.getData() == null
                    ? new HashMap<>() : new HashMap<>(detailCm.getData());
                Map<String, String> originalDetail = new HashMap<>(detail);
                List<String> existing = parseList(detail.get(key), key);
                int usedToday = usedTodayOf(quota.get(quotaKey), quotaKey, existing.size());

                // 幂等命中：只存请求 ID 摘要，避免长 nonce 撑大 ConfigMap（HALO-237）
                String reqHash = reqId.isEmpty() ? "" : sha256Hex(reqId);
                List<String> seen = parseIdemList(quota.get(idemKey));
                if (!reqHash.isEmpty() && seen.contains(reqHash)) {
                    // HALO-321：此前 detail 写失败但 quota/idem 已落盘时，重放必须补写明细，
                    // 不能只返回「成功」而让明细永久缺失
                    if (existing.contains(cardId)) {
                        return Mono.just(new DrawResult(existing, false, false, true, usedToday));
                    }
                    var repaired = new ArrayList<>(existing);
                    repaired.add(cardId);
                    while (repaired.size() > MAX_RECORDS_PER_IDENTITY) {
                        repaired.remove(0);
                    }
                    try {
                        Map<String, String> repairedDetail = new HashMap<>(detail);
                        repairedDetail.put(key, MAPPER.writeValueAsString(repaired));
                        return saveConfigMap(detailCm, CONFIG_MAP_NAME, repairedDetail)
                            .thenReturn(new DrawResult(repaired, false, false, true, usedToday));
                    } catch (Exception e) {
                        return Mono.error(e);
                    }
                }
                if (dailyDrawLimit > 0 && usedToday >= dailyDrawLimit) {
                    return Mono.just(new DrawResult(existing, true, false, false, usedToday));
                }
                // HALO-147/237/285：当日身份数达硬护栏时，拒绝新身份而不是淘汰旧身份的
                // q|/idem|/d| 键（淘汰会让老用户额度回满、旧 nonce 重放、已抽卡重抽）
                if (quota.get(quotaKey) == null && quotaIdentityCount(quota) >= MAX_QUOTA_IDENTITIES_PER_DAY) {
                    return Mono.just(new DrawResult(existing, true, false, false, usedToday));
                }
                // 独立去重键 d| 不随明细 100 条截断或身份淘汰失效（HALO-284）；
                // 并按存量 v2| 明细种子初始化，避免按日分片上线当天旧卡被重复抽到
                var dedup = new java.util.LinkedHashSet<>(parseIdemList(quota.get(dedupKey)));
                dedup.addAll(existing);
                if (!allowDuplicates && (dedup.contains(cardId) || existing.contains(cardId))) {
                    return Mono.just(new DrawResult(existing, false, true, false, usedToday));
                }

                List<String> updated = new ArrayList<>(existing);
                updated.add(cardId);
                while (updated.size() > MAX_RECORDS_PER_IDENTITY) {
                    updated.remove(0);
                }
                try {
                    detail.put(key, MAPPER.writeValueAsString(updated));
                    quota.put(quotaKey, String.valueOf(usedToday + 1));
                    quota.put(activeKey, String.valueOf(System.currentTimeMillis()));
                    dedup.add(cardId);
                    quota.put(dedupKey, MAPPER.writeValueAsString(trimTail(dedup, MAX_DEDUP_IDS)));
                    if (!reqHash.isEmpty()) {
                        seen.add(reqHash);
                        quota.put(idemKey, MAPPER.writeValueAsString(trimTail(seen, MAX_IDEM_IDS)));
                    }
                } catch (Exception e) {
                    return Mono.error(e);
                }
                pruneQuotaData(quota, identity);
                pruneData(detail, key, quota);
                // HALO-321：先写明细再写配额/幂等；配额失败时补偿回滚明细，
                // 让乐观锁重试能从一致快照重放，避免 idem 命中而明细永缺
                return saveDetailFirstThenQuota(detailCm, originalDetail, detail, quotaCm, quota)
                    .thenReturn(new DrawResult(updated, false, false, false, usedToday + 1));
            })
            .onErrorResume(e -> retryable(attempt, e)
                ? Mono.delay(Duration.ofMillis(60L * (attempt + 1)))
                    .then(recordWithRetry(identity, cardId, reqId, dailyDrawLimit, allowDuplicates, attempt + 1))
                : Mono.error(e));
    }

    private Mono<Void> saveDetailFirstThenQuota(ConfigMap detailCm, Map<String, String> originalDetail,
                                                Map<String, String> newDetail,
                                                ConfigMap quotaCm, Map<String, String> newQuota) {
        return saveConfigMap(detailCm, CONFIG_MAP_NAME, newDetail)
            .then(Mono.defer(() -> saveConfigMap(quotaCm, quotaConfigMapName(), newQuota)
                .onErrorResume(e -> compensateDetail(originalDetail).then(Mono.error(e)))));
    }

    /** 配额写入失败时把明细恢复到写入前快照；补偿失败只告警，留给下次写入时的对账逻辑补平。 */
    private Mono<Void> compensateDetail(Map<String, String> originalDetail) {
        return fetchOptional(CONFIG_MAP_NAME)
            .flatMap(opt -> opt.map(cm ->
                saveConfigMap(cm, CONFIG_MAP_NAME, new HashMap<>(originalDetail))).orElse(Mono.empty()))
            .onErrorResume(e -> {
                log.warn("[cardflip] 明细补偿回滚失败，等待下次写入对账: {}", e.toString());
                return Mono.empty();
            });
    }

    private Mono<java.util.Optional<ConfigMap>> fetchOptional(String name) {
        return CardFlipConfigMaps.fetch(client, name).map(java.util.Optional::of)
            .defaultIfEmpty(java.util.Optional.empty());
    }

    private Mono<Void> saveConfigMap(ConfigMap cm, String name, Map<String, String> data) {
        if (cm != null) {
            cm.setData(data);
            return client.update(cm).then();
        }
        var fresh = new ConfigMap();
        var meta = new Metadata();
        meta.setName(name);
        fresh.setMetadata(meta);
        fresh.setData(data);
        return client.create(fresh).then();
    }

    private static <T> List<T> trimTail(java.util.Collection<T> items, int max) {
        var list = new ArrayList<>(items);
        while (list.size() > max) {
            list.remove(0);
        }
        return list;
    }

    private static String sha256Hex(String raw) {
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(
                md.digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    private static int quotaIdentityCount(Map<String, String> quota) {
        String prefix = QUOTA_PREFIX + today() + "|";
        int count = 0;
        for (String k : quota.keySet()) {
            if (k != null && k.startsWith(prefix)) {
                count++;
            }
        }
        return count;
    }

    /** 只清理非当日键；达上限时由写入入口拒绝新身份，绝不淘汰已抽身份的 q|/idem|/d|（HALO-147/237/285）。 */
    private static void pruneQuotaData(Map<String, String> quota, String currentIdentity) {
        quota.keySet().removeIf(k -> !isCurrentKey(k));
    }

    /**
     * 只保留当日键；当明细身份键超过上限时，按最后活动时间淘汰最旧的非当前身份明细，
     * 绝不删除额度计数 {@code q|}、幂等键 {@code idem|}、去重键 {@code d|} 与活动键 {@code act|}
     * （HALO-237/284/285：明细淘汰不得重置已抽者额度）。
     */
    private static void pruneData(Map<String, String> data, String currentKey,
                                  Map<String, String> quota) {
        data.keySet().removeIf(k -> !isCurrentKey(k));
        String prefix = RECORD_PREFIX + today() + "|";
        var identityKeys = data.keySet().stream()
            .filter(k -> k != null && k.startsWith(prefix) && !k.equals(currentKey))
            .sorted(java.util.Comparator.comparingLong(k ->
                parseLongSafe(quota.get(ACTIVE_PREFIX + today() + "|"
                    + k.substring(prefix.length())))))
            .toList();
        int excess = identityKeys.size() + 1 - MAX_IDENTITIES_PER_DAY;
        if (excess > 0) {
            for (int i = 0; i < Math.min(excess, identityKeys.size()); i++) {
                data.remove(identityKeys.get(i));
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

    /** 有独立 q| 计数时以它为准；仅升级前没有 q| 的存量身份回退到明细条数（HALO-284）。 */
    private static int usedTodayOf(String quotaRaw, String quotaKey, int detailSize) {
        if (quotaRaw == null || quotaRaw.isBlank()) {
            return detailSize;
        }
        return Math.max(0, parseQuotaCount(quotaRaw, quotaKey));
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
        return readData(CONFIG_MAP_NAME);
    }

    private Mono<Map<String, String>> readQuotaAll() {
        return readData(quotaConfigMapName());
    }

    private Mono<Map<String, String>> readData(String name) {
        return CardFlipConfigMaps.fetch(client, name)
            .map(cm -> {
                Map<String, String> data =
                    cm.getData() == null ? new HashMap<>() : new HashMap<>(cm.getData());
                return data;
            })
            .defaultIfEmpty(new HashMap<String, String>());
    }

    /** 清理过期按日配额分片（保留 2 天，便于排查），避免 ConfigMap 数量无上限增长（HALO-285）。
     *  日期后缀严格解析为 YYYY-MM-DD，且整次清理固定同一当天基准，避免跨午夜误删当日键或同前缀非日期 CM。 */
    public Mono<Void> pruneExpiredShards() {
        final var today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        final var cutoff = today.minusDays(2).toString();
        return CardFlipConfigMaps.fetch(client, CONFIG_MAP_NAME)
            .thenMany(reactor.core.publisher.Flux.defer(() ->
                client.listAllNames(ConfigMap.class, null,
                    org.springframework.data.domain.Sort.unsorted())))
            .filter(name -> {
                if (name == null || !name.startsWith(QUOTA_CONFIG_MAP_PREFIX)) {
                    return false;
                }
                String suffix = name.substring(QUOTA_CONFIG_MAP_PREFIX.length());
                if (!suffix.matches("\\d{4}-\\d{2}-\\d{2}")) {
                    return false;
                }
                try {
                    return LocalDate.parse(suffix).toString().compareTo(cutoff) < 0;
                } catch (Exception e) {
                    return false;
                }
            })
            .flatMap(name -> client.fetch(ConfigMap.class, name)
                .flatMap(client::delete)
                .onErrorResume(CardFlipConfigMaps::isNotFound, e -> Mono.empty()))
            .then();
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
