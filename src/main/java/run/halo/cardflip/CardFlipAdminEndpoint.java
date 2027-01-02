package run.halo.cardflip;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * cardflip 后台「抽卡」管理页端点：累计统计、单独清零、全部抽卡设置与前台文案读写。
 *
 * <p>合并进 PluginGoodnight 后与晚安计划共用 {@code plugin-goodnight-configmap}，
 * 抽卡设置使用独立键 {@code cardflip_basic} / {@code cardflip_copy}，不触碰晚安配置。</p>
 *
 * <p>挂在独立 API 组 {@code /apis/api.cardflip.halo.run/v1alpha1/...} 下（与公开前台接口隔离）：
 * Halo 对该前缀执行登录 + RBAC 鉴权，规则见 {@code extensions/roleTemplate.yaml}，
 * 匿名访客与未授权角色均返回 401/403/302，只有管理员能访问。</p>
 */
@Component
public class CardFlipAdminEndpoint implements CustomEndpoint {

    private static final String SETTINGS_CM = "plugin-goodnight-configmap";
    private static final String BASIC_KEY = CardFlipSetting.GROUP;
    private static final String COPY_KEY = CardFlipSetting.COPY_GROUP;
    private static final int MAX_TEXT_LEN = 200;
    private static final Logger log = LoggerFactory.getLogger(CardFlipAdminEndpoint.class);
    private static final ObjectMapper MAPPER = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final ReactiveExtensionClient client;
    private final CardFlipDrawStore drawStore;
    private final CardFlipStatsStore statsStore;

    public CardFlipAdminEndpoint(ReactiveExtensionClient client, CardFlipSetting setting,
                                 CardFlipDrawStore drawStore, CardFlipStatsStore statsStore) {
        this.client = client;
        this.drawStore = drawStore;
        this.statsStore = statsStore;
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.cardflip.halo.run/v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/draw-stats", this::getStats)
            .DELETE("/draw-stats", this::resetStats)
            .GET("/pool-stats", this::getPoolStats)
            .PUT("/allow-reset-archive", this::updateAllowResetArchive)
            .GET("/settings", this::getSettings)
            .PUT("/settings", this::saveSettings)
            .build();
    }

    private Mono<ServerResponse> getStats(ServerRequest request) {
        Mono<Integer> todayMono = drawStore.todayDrawTotal();
        return todayMono.flatMap(today -> Mono.zip(
                statsStore.ensureInitialized(Mono.just(today.longValue())),
                Mono.just(today),
                readAllowResetArchiveRaw()
            ))
            .flatMap(t -> buildStatsBody(t.getT1().totalDrawCount(), t.getT1().updatedAt(), t.getT2(), t.getT3()))
            .flatMap(this::okJson)
            .onErrorResume(e -> {
                log.warn("读取抽卡统计失败", e);
                return errorJson(500, "读取抽卡统计失败：" + e.getMessage());
            });
    }

    private Mono<ServerResponse> resetStats(ServerRequest request) {
        return statsStore.resetTotal()
            .flatMap(v -> Mono.zip(statsStore.get(), drawStore.todayDrawTotal(), readAllowResetArchiveRaw()))
            .flatMap(t -> buildStatsBody(0L, t.getT1().updatedAt(), t.getT2(), t.getT3()).map(m -> {
                m.put("resetOk", true);
                return m;
            }))
            .flatMap(this::okJson)
            .onErrorResume(e -> errorJson(500, "重置统计失败：" + e.getMessage()));
    }

    private Mono<Map<String, Object>> buildStatsBody(long total, String updatedAt, int today, boolean allowResetArchive) {
        var body = new LinkedHashMap<String, Object>();
        body.put("totalDrawCount", total);
        body.put("todayDrawCount", today);
        body.put("allowResetArchive", allowResetArchive);
        body.put("updatedAt", updatedAt == null ? "" : updatedAt);
        return Mono.just(body);
    }

    /** 卡池计数与空池原因（HALO-353）：走索引 countBy + 分页 listBy，口径与公开 /cardflip/api/cards 同源。 */
    private Mono<ServerResponse> getPoolStats(ServerRequest request) {
        var sentOptions = run.halo.app.extension.ListOptions.builder()
            .andQuery(run.halo.app.extension.index.query.Queries.equal("spec.status", "SENT"))
            .build();
        var consentOptions = run.halo.app.extension.ListOptions.builder()
            .andQuery(run.halo.app.extension.index.query.Queries.equal("spec.exchangeSelected", true))
            .build();
        var sentConsentOptions = run.halo.app.extension.ListOptions.builder()
            .andQuery(run.halo.app.extension.index.query.Queries.equal("spec.status", "SENT"))
            .andQuery(run.halo.app.extension.index.query.Queries.equal("spec.exchangeSelected", true))
            .build();
        var pendingOptions = run.halo.app.extension.ListOptions.builder()
            .andQuery(run.halo.app.extension.index.query.Queries.equal("spec.status", "PENDING"))
            .build();
        return Mono.zip(
                client.countBy(CardFlipRouter.SignupView.class, null).defaultIfEmpty(0L),
                client.countBy(CardFlipRouter.SignupView.class, sentOptions).defaultIfEmpty(0L),
                client.countBy(CardFlipRouter.SignupView.class, pendingOptions).defaultIfEmpty(0L),
                client.countBy(CardFlipRouter.SignupView.class, consentOptions).defaultIfEmpty(0L),
                client.countBy(CardFlipRouter.SignupView.class, sentConsentOptions).defaultIfEmpty(0L)
            )
            .flatMap(t -> countEligibleWishes(sentConsentOptions, t.getT5(), 0, 0L)
                .map(eligible -> {
                    long total = t.getT1();
                    long sent = t.getT2();
                    long pending = t.getT3();
                    long consent = t.getT4();
                    long sentConsent = t.getT5();
                    long sentNoConsent = Math.max(0L, sent - sentConsent);
                    String emptyReason = "";
                    if (eligible == 0) {
                        if (total == 0) {
                            emptyReason = "暂无报名记录，请等待报名开放";
                        } else if (sent == 0) {
                            emptyReason = "尚无已发信（SENT）报名：" + pending
                                + " 条待发信，请先完成发信再抽卡";
                        } else if (sentNoConsent == sent) {
                            emptyReason = "已发信的 " + sent
                                + " 条报名均未同意进入交换卡池，请站长在后台批量补录同意";
                        } else {
                            emptyReason = "满足「已发信 + 同意交换 + 有寄语」的卡为 0，请检查寄语或补录同意";
                        }
                    }
                    var body = new LinkedHashMap<String, Object>();
                    body.put("signups", total);
                    body.put("sent", sent);
                    body.put("pending", pending);
                    body.put("consent", consent);
                    body.put("eligible", eligible);
                    body.put("sentNoConsent", sentNoConsent);
                    body.put("consentNotSent", Math.max(0L, consent - sentConsent));
                    body.put("emptyReason", emptyReason);
                    body.put("poolRule", "仅收录 status=SENT 且 exchangeSelected=true 且有寄语的报名");
                    return body;
                }))
            .flatMap(this::okJson)
            .onErrorResume(e -> {
                log.warn("读取卡池诊断失败", e);
                return errorJson(500, "读取卡池诊断失败：" + e.getMessage());
            });
    }

    private Mono<Long> countEligibleWishes(
        run.halo.app.extension.ListOptions options, long total, int page, long acc) {
        if (acc >= total || page > 100) {
            return Mono.just(acc);
        }
        return client.listBy(CardFlipRouter.SignupView.class, options,
                run.halo.app.extension.PageRequestImpl.of(page, 100,
                    org.springframework.data.domain.Sort.unsorted()))
            .map(result -> result.getItems())
            .flatMap(items -> {
                long next = acc;
                for (var item : items) {
                    var spec = item == null ? null : item.getSpec();
                    if (spec != null && spec.getWish() != null && !spec.getWish().isBlank()) {
                        next++;
                    }
                }
                if (items.size() < 100) {
                    return Mono.just(next);
                }
                return countEligibleWishes(options, total, page + 1, next);
            });
    }

    private Mono<ServerResponse> getSettings(ServerRequest request) {
        return readSettingsMaps().flatMap(this::okJson)
            .onErrorResume(e -> errorJson(500, "读取设置失败：" + e.getMessage()));
    }

    private Mono<ServerResponse> saveSettings(ServerRequest request) {
        return request.bodyToMono(Map.class)
            .defaultIfEmpty(Map.of())
            .flatMap(body -> updateSettingsMaps(body, 0))
            .flatMap(maps -> {
                maps.put("ok", true);
                return okJson(maps);
            })
            .onErrorResume(e -> {
                log.warn("保存抽卡设置失败", e);
                return errorJson(500, "保存设置失败，请稍后重试");
            });
    }

    private Mono<Map<String, Object>> readSettingsMaps() {
        return client.fetch(ConfigMap.class, SETTINGS_CM)
            .map(cm -> buildSettingsMaps(cm.getData()))
            .defaultIfEmpty(buildSettingsMaps(null));
    }

    private Mono<Map<String, Object>> updateSettingsMaps(Map<?, ?> body, int attempt) {
        return client.fetch(ConfigMap.class, SETTINGS_CM)
            .defaultIfEmpty(defaultSettingsCm())
            .flatMap(cm -> {
                Map<String, String> data = cm.getData() == null ? new HashMap<>() : new HashMap<>(cm.getData());
                Map<String, Object> merged = buildSettingsMaps(data);
                Object basicPatch = body.get("basic");
                Object copyPatch = body.get("copy");
                Map<String, Object> basic = sanitizeBasic(
                    basicPatch instanceof Map<?, ?> bm ? bm : null,
                    castMap(merged.get("basic"))
                );
                Map<String, Object> copy = sanitizeCopy(
                    copyPatch instanceof Map<?, ?> cm2 ? cm2 : null,
                    castMap(merged.get("copy"))
                );
                try {
                    data.put(BASIC_KEY, MAPPER.writeValueAsString(basic));
                    data.put(COPY_KEY, MAPPER.writeValueAsString(copy));
                } catch (Exception e) {
                    return Mono.<Map<String, Object>>error(e);
                }
                cm.setData(data);
                boolean isNew = cm.getMetadata() == null || cm.getMetadata().getVersion() == null;
                if (isNew) {
                    cm.setMetadata(defaultSettingsCm().getMetadata());
                }
                Mono<ConfigMap> write = isNew ? client.create(cm) : client.update(cm);
                return write.map(saved -> buildSettingsMaps(saved.getData()));
            })
            .onErrorResume(e -> attempt < 5
                ? Mono.delay(Duration.ofMillis(60L * (attempt + 1))).then(updateSettingsMaps(body, attempt + 1))
                : Mono.<Map<String, Object>>error(e));
    }

    private static ConfigMap defaultSettingsCm() {
        ConfigMap cm = new ConfigMap();
        var meta = new run.halo.app.extension.Metadata();
        meta.setName(SETTINGS_CM);
        cm.setMetadata(meta);
        cm.setData(new HashMap<>());
        return cm;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private Map<String, Object> buildSettingsMaps(Map<String, String> data) {
        Map<String, Object> basicBase = defaultBasicMap();
        Map<String, Object> copyBase = defaultCopyMap();
        if (data != null) {
            mergeRaw(data.get(BASIC_KEY), basicBase);
            mergeRaw(data.get(COPY_KEY), copyBase);
        }
        Map<String, Object> basic = sanitizeBasic(basicBase, defaultBasicMap());
        Map<String, Object> copy = sanitizeCopy(copyBase, defaultCopyMap());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("basic", basic);
        result.put("copy", copy);
        return result;
    }

    private void mergeRaw(String raw, Map<String, Object> target) {
        if (raw == null || raw.isBlank()) return;
        try {
            Map<?, ?> parsed = MAPPER.readValue(raw, Map.class);
            parsed.forEach((k, v) -> target.put(String.valueOf(k), v));
        } catch (Exception ignore) {
            // 忽略坏 JSON，沿用默认配置
        }
    }

    private Map<String, Object> defaultBasicMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dailyDrawLimit", 5);
        m.put("allowDuplicates", false);
        m.put("allowResetArchive", true);
        m.put("quotaExhaustedMessage", "今日抽卡次数已用完，明天再来吧。");
        m.put("pageUrl", "");
        return m;
    }

    private Map<String, Object> defaultCopyMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tearHint", "撕开今晚的信");
        m.put("hintEnter", "撕开这包抽 1 封晚安信，翻开后点开可滚动读全文");
        m.put("hintZoom", "点击卡片可放大");
        m.put("btnFlip", "翻开这封信");
        m.put("btnCollect", "收下卡片");
        m.put("btnBack", "返回陈列");
        m.put("bannerKicker", "2027晚安计划");
        m.put("bannerTitle", "点击卡片翻转");
        m.put("packTag", "晚安计划");
        return m;
    }

    private Map<String, Object> sanitizeBasic(Map<?, ?> patch, Map<String, Object> base) {
        Map<String, Object> out = new LinkedHashMap<>(base);
        if (patch != null) {
            // 只接受已知配置键，防止任意键被写进 ConfigMap
            patch.forEach((k, v) -> {
                var key = String.valueOf(k);
                if (out.containsKey(key)) {
                    out.put(key, v);
                }
            });
        }
        out.put("dailyDrawLimit", parseNonNegativeInt(out.get("dailyDrawLimit"), 5));
        out.put("allowDuplicates", parseBool(out.get("allowDuplicates"), false));
        out.put("allowResetArchive", parseBool(out.get("allowResetArchive"), true));
        out.put("quotaExhaustedMessage", cleanText(out.get("quotaExhaustedMessage"), "今日抽卡次数已用完，明天再来吧。"));
        String pageUrl = out.get("pageUrl") == null ? "" : String.valueOf(out.get("pageUrl")).trim();
        if (pageUrl.length() > 500) {
            pageUrl = pageUrl.substring(0, 500);
        }
        out.put("pageUrl", pageUrl);
        return out;
    }

    private Map<String, Object> sanitizeCopy(Map<?, ?> patch, Map<String, Object> base) {
        Map<String, Object> defaults = defaultCopyMap();
        Map<String, Object> out = new LinkedHashMap<>(defaults);
        if (base != null) out.putAll(base);
        if (patch != null) {
            for (String key : defaults.keySet()) {
                if (patch.containsKey(key)) out.put(key, patch.get(key));
            }
        }
        for (String key : defaults.keySet()) {
            out.put(key, cleanText(out.get(key), String.valueOf(defaults.get(key))));
        }
        return out;
    }

    private static int parseNonNegativeInt(Object v, int fallback) {
        if (v == null) return fallback;
        try {
            int n = (int) Double.parseDouble(String.valueOf(v).trim());
            return Math.max(0, Math.min(100000, n));
        } catch (Exception e) {
            return fallback;
        }
    }

    private static boolean parseBool(Object v, boolean fallback) {
        if (v == null) return fallback;
        if (v instanceof Boolean b) return b;
        String s = String.valueOf(v).trim();
        if ("true".equalsIgnoreCase(s)) return true;
        if ("false".equalsIgnoreCase(s)) return false;
        return fallback;
    }

    private static String cleanText(Object v, String fallback) {
        String s = v == null ? "" : String.valueOf(v).trim();
        if (s.isEmpty()) s = fallback;
        return s.length() > MAX_TEXT_LEN ? s.substring(0, MAX_TEXT_LEN) : s;
    }

    private Mono<ServerResponse> updateAllowResetArchive(ServerRequest request) {
        return request.bodyToMono(Map.class)
            .defaultIfEmpty(Map.of())
            .flatMap(body -> {
                Object raw = body.get("allowResetArchive");
                if (!(raw instanceof Boolean) && !(raw instanceof String)) {
                    return errorJson(400, "缺少 allowResetArchive 参数");
                }
                String rawText = String.valueOf(raw).trim();
                if (!"true".equalsIgnoreCase(rawText) && !"false".equalsIgnoreCase(rawText)) {
                    return errorJson(400, "allowResetArchive 参数无效");
                }
                boolean value = Boolean.parseBoolean(rawText);
                return writeAllowResetArchive(value, 0)
                    .then(Mono.defer(() -> Mono.zip(statsStore.get(), drawStore.todayDrawTotal(), Mono.just(value))))
                    .flatMap(t -> buildStatsBody(t.getT1().totalDrawCount(), t.getT1().updatedAt(), t.getT2(), t.getT3())
                        .map(m -> {
                            m.put("ok", true);
                            return m;
                        }))
                    .flatMap(this::okJson);
            })
            .onErrorResume(e -> {
                log.warn("保存前台重置存档开关失败", e);
                return errorJson(500, "保存开关失败，请稍后重试");
            });
    }

    /** 直接读 ConfigMap，避免后台保存后 informer 尚未刷新时看到旧值。 */
    private Mono<Boolean> readAllowResetArchiveRaw() {
        return client.fetch(ConfigMap.class, SETTINGS_CM)
            .map(cm -> parseBasicBoolean(cm.getData(), true))
            .defaultIfEmpty(true)
            .onErrorReturn(true);
    }

    private boolean parseBasicBoolean(Map<String, String> data, boolean fallback) {
        if (data == null || data.get(BASIC_KEY) == null) return fallback;
        try {
            Map<?, ?> m = MAPPER.readValue(data.get(BASIC_KEY), Map.class);
            return parseBool(m.get("allowResetArchive"), fallback);
        } catch (Exception e) {
            return fallback;
        }
    }

    /** 只修改 basic 组里的 allowResetArchive 字段，保留其它设置与 copy 组不动。 */
    private Mono<Void> writeAllowResetArchive(boolean value, int attempt) {
        return client.fetch(ConfigMap.class, SETTINGS_CM)
            .defaultIfEmpty(defaultSettingsCm())
            .flatMap(cm -> {
                Map<String, String> data = cm.getData() == null
                    ? new HashMap<>() : new HashMap<>(cm.getData());
                Map<String, Object> basic = new LinkedHashMap<>(defaultBasicMap());
                mergeRaw(data.get(BASIC_KEY), basic);
                basic.put("allowResetArchive", value);
                try {
                    data.put(BASIC_KEY, MAPPER.writeValueAsString(basic));
                } catch (Exception e) {
                    return Mono.<ConfigMap>error(e);
                }
                cm.setData(data);
                boolean isNew = cm.getMetadata() == null || cm.getMetadata().getVersion() == null;
                if (isNew) {
                    cm.setMetadata(defaultSettingsCm().getMetadata());
                }
                return isNew ? client.create(cm) : client.update(cm);
            })
            .then()
            .onErrorResume(e -> attempt < 5
                ? Mono.delay(Duration.ofMillis(60L * (attempt + 1))).then(writeAllowResetArchive(value, attempt + 1))
                : Mono.error(e));
    }

    private Mono<ServerResponse> okJson(Map<String, Object> body) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(body);
    }

    private Mono<ServerResponse> errorJson(int status, String msg) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("error", msg == null ? "unknown" : msg));
    }
}
