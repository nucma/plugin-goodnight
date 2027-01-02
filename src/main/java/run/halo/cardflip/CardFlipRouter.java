package run.halo.cardflip;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.HandlerFunction;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.goodnight.VerificationCodeService;
import static run.halo.app.extension.index.query.Queries.equal;

/**
 * 抽卡翻信页 + 只读/上报接口。
 *
 * <ul>
 *   <li>GET /cardflip              → 主题模板渲染的单页（本路由不匹配，交给内容路由）</li>
 *   <li>GET /cardflip/**           → 页面静态资源（src/*.js、src/styles.css、assets/**）</li>
 *   <li>GET /cardflip/api/cards    → 从 PluginGoodnight 只读拉取已确认公开的交换晚安卡池</li>
 *   <li>GET /cardflip/api/state    → 当前身份抽卡规则与已用额度</li>
 * </ul>
 *
 * <p>写操作统一走 {@link CardFlipPublicEndpoint} 的 {@code /apis/...} 前缀 POST 路由，
 * 避免 GET 副作用与 Spring Security CSRF 拦截；额度身份由服务端 IP 归一，不接受客户端自报 device。</p>
 */
@Component
public class CardFlipRouter implements RouterFunction<ServerResponse> {

    private static final String PREFIX = "/cardflip";
    private static final String BASE_DIR = "static/cardflip/";
    private static final String BASE_TAG = "<base href=\"/cardflip/\">";

    private static final Map<String, MediaType> MEDIA_TYPES = Map.ofEntries(
        Map.entry("html", MediaType.TEXT_HTML),
        Map.entry("css", MediaType.valueOf("text/css")),
        Map.entry("js", MediaType.valueOf("text/javascript")),
        Map.entry("mjs", MediaType.valueOf("text/javascript")),
        Map.entry("json", MediaType.APPLICATION_JSON),
        Map.entry("svg", MediaType.valueOf("image/svg+xml")),
        Map.entry("png", MediaType.IMAGE_PNG),
        Map.entry("jpg", MediaType.IMAGE_JPEG),
        Map.entry("jpeg", MediaType.IMAGE_JPEG),
        Map.entry("webp", MediaType.valueOf("image/webp")),
        Map.entry("gif", MediaType.IMAGE_GIF),
        Map.entry("ico", MediaType.valueOf("image/x-icon"))
    );

    /** 简单固定窗口限流：记录与查本人卡各一个桶，防脚本高频刷取。 */
    private final Map<String, RateWindow> rateWindows = new ConcurrentHashMap<>();
    /** 幂等键去重：已受理的 nonce 5 分钟内不重复记账。 */
    private final Map<String, Long> seenNonces = new ConcurrentHashMap<>();
    private static final long NONCE_TTL_MS = 5L * 60L * 1000L;

    private static final class RateWindow {
        /** 窗口起点：窗口过期时滑动重置（旧值 final 永不重置，运行 1 分钟后限流就永久失效）。 */
        private long start = System.currentTimeMillis();
        private int count;
        /** 最近访问时间，供表满时淘汰最旧条目。 */
        private volatile long lastUsed = start;

        synchronized boolean tryAcquire(int limit) {
            long now = System.currentTimeMillis();
            lastUsed = now;
            if (now - start >= 60_000L) {
                start = now;
                count = 0;
            }
            if (count >= limit) {
                return false;
            }
            count++;
            return true;
        }

        long activeUntil() {
            return start + 60_000L;
        }
    }

    private final ReactiveExtensionClient client;
    private final CardFlipSetting setting;
    private final CardFlipDrawStore drawStore;
    private final CardFlipStatsStore statsStore;
    private final VerificationCodeService codeService;

    private final RouterFunction<ServerResponse> delegate;

    /** 测试用构造（不启用邮箱验证码 Proof）。 */
    public CardFlipRouter(ReactiveExtensionClient client, CardFlipSetting setting, CardFlipDrawStore drawStore,
                          CardFlipStatsStore statsStore) {
        this(client, setting, drawStore, statsStore, null);
    }

    @Autowired
    public CardFlipRouter(ReactiveExtensionClient client, CardFlipSetting setting, CardFlipDrawStore drawStore,
                          CardFlipStatsStore statsStore, VerificationCodeService codeService) {
        this.client = client;
        this.setting = setting;
        this.drawStore = drawStore;
        this.statsStore = statsStore;
        this.codeService = codeService;
        this.delegate = RouterFunctions.route()
            .GET(PREFIX + "/api/cards", this::cards)
            .GET(PREFIX + "/api/state", this::state)
            .GET(PREFIX + "/**", this::asset)
            .build();
    }

    @Override
    public Mono<HandlerFunction<ServerResponse>> route(ServerRequest request) {
        // 前台页 /cardflip 由主题模板「抽卡翻信」渲染的单页接管。
        // 插件路由优先级高于 Halo 内容路由，这里必须「不匹配」精确路径 /cardflip。
        if (PREFIX.equals(request.path())) {
            return Mono.empty();
        }
        return delegate.route(request);
    }

    /* ---------------- 静态资源 ---------------- */

    private Mono<ServerResponse> asset(ServerRequest request) {
        var path = request.path();
        var relative = path.length() > PREFIX.length() ? path.substring(PREFIX.length()) : "/";
        while (relative.startsWith("/")) {
            relative = relative.substring(1);
        }
        if (relative.isEmpty() || "index.html".equals(relative)) {
            return ServerResponse.notFound().build();
        }
        if (relative.contains("..")) {
            return ServerResponse.notFound().build();
        }
        final var rel = relative;
        final var mediaType = mediaTypeOf(rel);
        // 文件 IO 切到 boundedElastic，避免大图读取阻塞事件循环
        return Mono.fromCallable(() -> {
                if (MediaType.TEXT_HTML.equals(mediaType)) {
                    return readText(BASE_DIR + rel).getBytes(StandardCharsets.UTF_8);
                }
                return readBytes(BASE_DIR + rel);
            })
            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
            .flatMap(bytes -> ServerResponse.ok()
                .contentType(mediaType)
                .cacheControl(MediaType.TEXT_HTML.equals(mediaType)
                    ? CacheControl.noCache()
                    : CacheControl.maxAge(java.time.Duration.ofHours(1)).cachePublic())
                .bodyValue(bytes))
            .onErrorResume(e -> ServerResponse.notFound().build());
    }

    /* ---------------- 只读数据接口 ---------------- */

    private Mono<ServerResponse> cards(ServerRequest request) {
        var ip = ClientIpUtils.of(request);
        if (!rateAllowed("cards:" + ip, 30)) {
            return ServerResponse.status(429)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("error", "rate_limited", "cards", List.of()));
        }
        // 只取来信名字计数，不把全部来信正文拉进内存
        var letterCountMono = client.listAllNames(GoodnightLetterView.class,
                ListOptions.builder().build(), Sort.unsorted())
            .count()
            .defaultIfEmpty(0L);
        var signupMono = client.listAll(SignupView.class, ListOptions.builder().build(), Sort.unsorted())
            .collectList()
            .defaultIfEmpty(List.of());

        return Mono.zip(letterCountMono, signupMono).map(tuple -> assemble(tuple.getT1(), tuple.getT2()))
            .flatMap(body -> ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body))
            .onErrorResume(e -> ServerResponse.status(503)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("error", "service_unavailable", "cards",
                    List.of())));
    }

    /** 返回抽卡规则 + 当天已用次数 + 已抽卡片 id（供前端按钮置灰与去重）+ 前台文案。 */
    private Mono<ServerResponse> state(ServerRequest request) {
        var identity = identityOf(request);
        return Mono.zip(setting.get(), setting.copy(), drawStore.drawnToday(identity),
                drawStore.usedToday(identity))
            .flatMap(tuple -> {
                var cfg = tuple.getT1();
                var copy = tuple.getT2();
                var drawn = tuple.getT3();
                // 剩余次数按独立 q| 计数，明细截断/身份淘汰不再让剩余回满（HALO-284）
                int usedToday = tuple.getT4();
                var body = new LinkedHashMap<String, Object>();
                body.put("dailyDrawLimit", cfg.getDailyDrawLimit());
                body.put("allowDuplicates", cfg.isAllowDuplicates());
                body.put("allowResetArchive", cfg.isAllowResetArchive());
                body.put("quotaExhaustedMessage", cfg.getQuotaExhaustedMessage());
                body.put("usedToday", usedToday);
                body.put("drawnIds", drawn);
                body.put("remaining", cfg.getDailyDrawLimit() <= 0 ? -1
                    : Math.max(0, cfg.getDailyDrawLimit() - usedToday));
                var copyBody = new LinkedHashMap<String, Object>();
                copyBody.put("tearHint", copy.getTearHint());
                copyBody.put("hintEnter", copy.getHintEnter());
                copyBody.put("hintZoom", copy.getHintZoom());
                copyBody.put("btnFlip", copy.getBtnFlip());
                copyBody.put("btnCollect", copy.getBtnCollect());
                copyBody.put("btnBack", copy.getBtnBack());
                copyBody.put("bannerKicker", copy.getBannerKicker());
                copyBody.put("bannerTitle", copy.getBannerTitle());
                copyBody.put("packTag", copy.getPackTag());
                body.put("copy", copyBody);
                return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(body);
            })
            .onErrorResume(e -> ServerResponse.status(503)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("error", "service_unavailable")));
    }

    /* ---------------- 写操作（供 CardFlipPublicEndpoint 以 POST /apis/... 调用） ---------------- */

    /**
     * POST 记录一次抽卡（经 {@code /apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/records}）。
     * body: {@code {"cardId":"<卡池内 id>","nonce":"<本次抽卡幂等键>"}}。
     * 身份、额度、卡池成员、重复卡均由服务端校验；不信任客户端 device。
     */
    Mono<ServerResponse> record(ServerRequest request) {
        var ip = ClientIpUtils.of(request);
        var identity = identityOf(request);
        return request.bodyToMono(Map.class)
            .defaultIfEmpty(Map.of())
            .flatMap(body -> {
                var cardId = body.get("cardId") == null ? "" : body.get("cardId").toString().trim();
                var nonce = body.get("nonce") == null ? "" : body.get("nonce").toString().trim();
                if (!rateAllowed("record:" + ip, 20)) {
                    return jsonResponse(reject("rate_limited", "操作过于频繁，请稍后再试"));
                }
                if (cardId.isEmpty()) {
                    return jsonResponse(reject("invalid_card", "卡片不存在，请刷新页面重新抽卡"));
                }
                final String nonceKey = nonce.isEmpty() ? null : nonce + "|" + identity;
                if (nonceKey != null) {
                    purgeExpiredNonces();
                    if (seenNonces.putIfAbsent(nonceKey, System.currentTimeMillis()) != null) {
                        return jsonResponse(reject("duplicate_request", "重复请求，请重新抽卡"));
                    }
                }
                return Mono.zip(setting.get(), publicCardIds())
                    .flatMap(tuple -> {
                        var cfg = tuple.getT1();
                        var validIds = tuple.getT2();
                        if (!validIds.contains(cardId)) {
                            if (nonceKey != null) {
                                seenNonces.remove(nonceKey);
                            }
                            return jsonResponse(reject("invalid_card",
                                "这张卡已不在公开交换卡池中（可能尚未完成发信或站长尚未补录同意），请刷新页面后重试"));
                        }
                        return drawStore.recordDraw(identity, cardId, nonce,
                                cfg.getDailyDrawLimit(), cfg.isAllowDuplicates())
                            .flatMap(result -> {
                                var resp = new LinkedHashMap<String, Object>();
                                resp.put("usedToday", result.usedToday());
                                resp.put("remaining", cfg.getDailyDrawLimit() <= 0 ? -1
                                    : Math.max(0, cfg.getDailyDrawLimit() - result.usedToday()));
                                resp.put("allowDuplicates", cfg.isAllowDuplicates());
                                if (result.quotaExhausted()) {
                                    resp.put("ok", false);
                                    resp.put("reason", "quota_exhausted");
                                    resp.put("message", cfg.getQuotaExhaustedMessage());
                                    if (nonceKey != null) {
                                        seenNonces.remove(nonceKey);
                                    }
                                    return jsonResponse(resp);
                                }
                                if (result.duplicate()) {
                                    resp.put("ok", false);
                                    resp.put("reason", "duplicate_card");
                                    resp.put("message", "这张卡已收录，请重新抽卡");
                                    if (nonceKey != null) {
                                        seenNonces.remove(nonceKey);
                                    }
                                    return jsonResponse(resp);
                                }
                                if (result.replayed()) {
                                    // 幂等重放：记录此前已落库，不再累加累计计数
                                    resp.put("ok", true);
                                    resp.put("replayed", true);
                                    return fillTotalBestEffort(resp, false).flatMap(this::jsonResponse);
                                }
                                resp.put("ok", true);
                                return fillTotalBestEffort(resp, true).flatMap(this::jsonResponse);
                            });
                    })
                    .onErrorResume(error -> {
                        // 未受理/处理失败时释放 nonce，允许用户原样重试；并返回结构化 500 而不是裸异常
                        if (nonceKey != null) {
                            seenNonces.remove(nonceKey);
                        }
                        LoggerFactory.getLogger(CardFlipRouter.class)
                            .warn("抽卡记录处理失败: {}", error.toString());
                        return ServerResponse.status(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR)
                            .contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(reject("server_error", "抽卡失败，请稍后重试"));
                    });
            });
    }

    /**
     * POST 查本人卡专用发码（HALO-243/324）：验证码绑定 purpose=my-card，
     * 不能用于查改寄语；未报名邮箱统一模糊成功响应，避免报名存在性枚举。
     */
    Mono<ServerResponse> sendMyCardCode(ServerRequest request) {
        var ip = ClientIpUtils.of(request);
        if (!rateAllowed("my-card-code:" + ip, 5)) {
            return jsonResponse(Map.of("ok", true, "message", "若该邮箱已报名，验证码已发送，请查收邮件"));
        }
        return request.bodyToMono(Map.class)
            .defaultIfEmpty(Map.of())
            .flatMap(body -> {
                var raw = body.get("email");
                var email = raw == null ? "" : raw.toString().trim().toLowerCase(Locale.ROOT);
                if (email.isEmpty() || email.length() > 254 || !email.contains("@")) {
                    return jsonResponse(Map.of("ok", true, "message", "若该邮箱已报名，验证码已发送，请查收邮件"));
                }
                if (!rateAllowed("my-card-code-email:" + email, 3)) {
                    return jsonResponse(Map.of("ok", true, "message", "若该邮箱已报名，验证码已发送，请查收邮件"));
                }
                if (codeService == null) {
                    return jsonResponse(Map.of("ok", false, "message", "验证码服务暂不可用"));
                }
                var options = ListOptions.builder().andQuery(equal("spec.email", email)).build();
                return client.listBy(SignupView.class, options,
                        run.halo.app.extension.PageRequestImpl.of(0, 1, Sort.unsorted()))
                    .map(result -> result.getItems())
                    .flatMap(items -> {
                        if (items.isEmpty()) {
                            return Mono.just(VerificationCodeService.SendOutcome.SENT);
                        }
                        var spec = items.get(0) == null ? null : items.get(0).getSpec();
                        return codeService.sendCodeFast(email,
                            spec == null ? null : spec.getSchool(),
                            spec == null ? null : spec.getWall(),
                            VerificationCodeService.PURPOSE_MY_CARD);
                    })
                    .defaultIfEmpty(VerificationCodeService.SendOutcome.SENT)
                    .onErrorResume(e -> {
                        LoggerFactory.getLogger(CardFlipRouter.class)
                            .warn("查本人卡发码失败: {}", e.toString());
                        return Mono.just(VerificationCodeService.SendOutcome.SENT);
                    })
                    .then(jsonResponse(Map.of("ok", true, "message", "若该邮箱已报名，验证码已发送，请查收邮件")));
            });
    }

    /**
     * POST 按邮箱查本人卡（经 {@code /apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/my-card}）。
     * 邮箱走请求体，不进访问日志；按 IP + 邮箱双限流；响应不暴露报名实体 UUID。
     */
    Mono<ServerResponse> myCard(ServerRequest request) {
        var ip = ClientIpUtils.of(request);
        // 匿名按邮箱查卡无邮箱所有权证明：收紧到每 IP 5 次/分钟降低枚举面
        if (!rateAllowed("my-card:" + ip, 5)) {
            return jsonResponse(Map.of("found", false, "error", "rate_limited"));
        }
        return request.bodyToMono(Map.class)
            .defaultIfEmpty(Map.of())
            .flatMap(body -> {
                var raw = body.get("email");
                var email = raw == null ? "" : raw.toString().trim();
                if (email.isEmpty() || email.length() > 254 || !email.contains("@")) {
                    return jsonResponse(Map.of("found", false));
                }
                // 按索引字段 spec.email 精确查（报名邮箱落库前已统一小写归一），
                // 不做全表拉取：my-card 是匿名接口，全量加载既耗内存又给批量探测放大面。
                var normalized = email.trim().toLowerCase(Locale.ROOT);
                // 邮箱维度限流（每邮箱 3 次/分钟）：分布式换 IP 枚举同一邮箱也会被拦（HALO-243）
                if (!rateAllowed("my-card-email:" + normalized, 3)) {
                    return jsonResponse(Map.of("found", false, "error", "rate_limited"));
                }
                // 邮箱所有权证明：必须持报名邮箱收到的一次性验证码，杜绝匿名枚举查他人卡（HALO-243）
                var rawCode = body.get("code");
                var code = rawCode == null ? "" : rawCode.toString().trim();
                if (codeService != null) {
                    if (code.isEmpty()) {
                        return jsonResponse(Map.of("found", false, "error", "code_required"));
                    }
                    if (!codeService.verify(normalized, code, ip, VerificationCodeService.PURPOSE_MY_CARD)) {
                        return jsonResponse(Map.of("found", false, "error", "invalid_code"));
                    }
                }
                var options = ListOptions.builder()
                    .andQuery(equal("spec.email", normalized))
                    .build();
                return client.listAll(SignupView.class, options, Sort.unsorted())
                    .collectList()
                    .defaultIfEmpty(List.of())
                    .flatMap(signups -> {
                        // 本人查卡仅按「已发送」匹配本人卡，不经公开卡的同意过滤（HALO-293）
                        var rows = buildExchangeCards(signups, true, false);
                        Map<String, Object> matched = null;
                        for (var signup : signups) {
                            var spec = signup.getSpec();
                            if (spec == null || spec.getEmail() == null
                                || !email.equalsIgnoreCase(spec.getEmail().trim())) {
                                continue;
                            }
                            var name = signup.getMetadata().getName() == null ? "" : signup.getMetadata().getName();
                            for (var row : rows) {
                                if (name.equals(row.get("code"))) {
                                    matched = new LinkedHashMap<>(row);
                                    matched.remove("code");
                                    matched.remove("source");
                                    break;
                                }
                            }
                            if (matched != null) {
                                break;
                            }
                        }
                        var resp = new LinkedHashMap<String, Object>();
                        resp.put("found", matched != null);
                        if (matched != null) {
                            resp.put("card", matched);
                        }
                        return jsonResponse(resp);
                    })
                    .onErrorResume(e -> jsonResponse(Map.of("found", false)));
            });
    }

    /**
     * 填充 totalDrawCount；累计计数失败只降级、不影响本次抽卡结果。
     * increment=true 时累加一次；false 时仅读取当前值（幂等重放不重复计数）。
     */
    private Mono<Map<String, Object>> fillTotalBestEffort(Map<String, Object> resp, boolean increment) {
        Mono<Long> totalMono = increment
            ? statsStore.incrementTotal(drawStore.todayDrawTotal().map(Integer::longValue))
            : statsStore.get().map(CardFlipStatsStore.TotalStats::totalDrawCount);
        return totalMono
            .doOnNext(total -> resp.put("totalDrawCount", total))
            .onErrorResume(e -> {
                LoggerFactory.getLogger(CardFlipRouter.class)
                    .warn("累计抽卡计数{}失败，降级返回: {}", increment ? "累加" : "读取", e.toString());
                return Mono.empty();
            })
            .thenReturn(resp);
    }

    private Map<String, Object> reject(String reason, String message) {
        var body = new LinkedHashMap<String, Object>();
        body.put("ok", false);
        body.put("reason", reason);
        body.put("message", message);
        return body;
    }

    private Mono<ServerResponse> jsonResponse(Map<String, Object> body) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(body);
    }

    private boolean rateAllowed(String key, int limit) {
        long now = System.currentTimeMillis();
        if (rateWindows.size() > 2000) {
            // 只淘汰窗口已过期的条目：绝不清空或淘汰仍在活跃窗口内的邮箱/ IP 限流计数（HALO-243）
            rateWindows.entrySet().removeIf(e -> e.getValue() == null
                || now >= e.getValue().activeUntil());
        }
        if (!rateWindows.containsKey(key) && rateWindows.size() >= 4000) {
            // 全为活跃窗口且容量已满：fail-closed 拒绝新 key，避免淘汰活跃邮箱限流后重置额度
            return false;
        }
        return rateWindows.computeIfAbsent(key, ignored -> new RateWindow()).tryAcquire(limit);
    }

    private void purgeExpiredNonces() {
        long now = System.currentTimeMillis();
        if (seenNonces.size() > 2048) {
            seenNonces.entrySet().removeIf(e -> now - e.getValue() > NONCE_TTL_MS);
        }
    }

    private Mono<List<String>> publicCardIds() {
        return client.listAll(SignupView.class, ListOptions.builder().build(), Sort.unsorted())
            .collectList()
            .defaultIfEmpty(List.of())
            .map(signups -> {
                var ids = new ArrayList<String>();
                for (var row : buildExchangeCards(signups, false, true)) {
                    ids.add(String.valueOf(row.get("id")));
                }
                return ids;
            });
    }

    /**
     * 抽卡身份：只取服务端可信客户端 IP 并做摘要，杜绝客户端自报 device 重置每日额度。
     * state 与 record 两条链路共用，保证扣减与显示一致。
     */
    private String identityOf(ServerRequest request) {
        String ip = ClientIpUtils.of(request);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(ip.getBytes(StandardCharsets.UTF_8));
            var hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                hex.append(String.format(Locale.ROOT, "%02x", digest[i] & 0xff));
            }
            return "ip-" + hex;
        } catch (Exception e) {
            return "ip-fallback";
        }
    }

    private Map<String, Object> assemble(long letterCount, List<SignupView> signups) {
        var cards = buildExchangeCards(signups, false, true);
        var body = new LinkedHashMap<String, Object>();
        body.put("source", "PluginGoodnight (read-only)");
        body.put("letterTasks", letterCount);
        body.put("signups", signups.size());
        body.put("count", cards.size());
        body.put("cards", cards);
        body.put("pool", poolDiagnostics(signups));
        return body;
    }

    /**
     * 卡池诊断（HALO-353）：只输出计数与空池原因，不泄露任何报名邮箱/寄语/UUID。
     * 口径与 {@link #buildExchangeCards} 严格一致：status=SENT 且 exchangeSelected=true 且寄语非空。
     */
    public static Map<String, Object> poolDiagnostics(List<SignupView> signups) {
        int total = 0;
        int sent = 0;
        int pending = 0;
        int consent = 0;
        int eligible = 0;
        int sentNoConsent = 0;
        int consentNotSent = 0;
        if (signups != null) {
            for (var signup : signups) {
                if (signup == null) continue;
                total++;
                var spec = signup.getSpec();
                if (spec == null) continue;
                var status = spec.getStatus() == null ? ""
                    : spec.getStatus().trim().toUpperCase(Locale.ROOT);
                boolean isSent = "SENT".equals(status);
                if (isSent) sent++;
                else if ("PENDING".equals(status)) pending++;
                boolean agreed = Boolean.TRUE.equals(spec.getExchangeSelected());
                if (agreed) consent++;
                if (isSent && agreed) {
                    if (spec.getWish() != null && !spec.getWish().isBlank()) eligible++;
                } else if (isSent) {
                    sentNoConsent++;
                } else if (agreed) {
                    consentNotSent++;
                }
            }
        }
        String emptyReason = "";
        if (eligible == 0) {
            if (total == 0) {
                emptyReason = "暂无报名记录，请等待报名开放";
            } else if (sent == 0) {
                emptyReason = "尚无已发信（SENT）报名：" + pending + " 条待发信，请先完成发信再抽卡";
            } else if (consent == 0 || sentNoConsent == sent) {
                emptyReason = "已发信的 " + sent + " 条报名均未同意进入交换卡池，请站长在后台批量补录同意";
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
        body.put("consentNotSent", consentNotSent);
        body.put("emptyReason", emptyReason);
        return body;
    }

    /**
     * 把交换晚安报名组装成卡片行：只收录已确认公开（SENT）的报名，
     * 默认不输出报名实体 UUID（code/source）；仅 myCard 内部匹配时可临时开启。
     */
    /**
     * 卡 id 由报名实体 name 的摘要稳定派生：新增/删除报名或重启后，同一封信的 id 不变，
     * 本地图鉴与 drawnIds 不会错位。
     */
    static String cardIdOf(String signupName) {
        if (signupName == null || signupName.isBlank()) {
            return "gn-exchange-unknown";
        }
        try {
            var digest = MessageDigest.getInstance("SHA-256")
                .digest(signupName.getBytes(StandardCharsets.UTF_8));
            var hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                hex.append(String.format(Locale.ROOT, "%02x", digest[i] & 0xff));
            }
            return "gn-exchange-" + hex;
        } catch (Exception e) {
            return "gn-exchange-" + Integer.toHexString(signupName.hashCode());
        }
    }

    /** 稳定排序报名：creationTimestamp 升序（缺失排最后），同刻按实体 name 升序。 */
    private static List<SignupView> sortedSignups(List<SignupView> signups) {
        var list = new ArrayList<SignupView>();
        if (signups != null) {
            for (var s : signups) {
                if (s != null) {
                    list.add(s);
                }
            }
        }
        list.sort(java.util.Comparator
            .comparing((SignupView s) -> s.getMetadata() == null ? null
                : s.getMetadata().getCreationTimestamp(),
                java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
            .thenComparing(s -> s.getMetadata() == null || s.getMetadata().getName() == null
                ? "" : s.getMetadata().getName()));
        return list;
    }

    private List<Map<String, Object>> buildExchangeCards(List<SignupView> signups,
                                                         boolean includeInternalCode,
                                                         boolean requireConsent) {
        var cards = new ArrayList<Map<String, Object>>();
        var exchangeSeq = new int[] {0, 0};
        for (var signup : sortedSignups(signups)) {
            var spec = signup.getSpec();
            if (spec == null || spec.getWish() == null || spec.getWish().isBlank()) {
                continue;
            }
            var status = spec.getStatus() == null ? "" : spec.getStatus().trim().toUpperCase(Locale.ROOT);
            if (!"SENT".equals(status)) {
                continue;
            }
            // 公开卡池只有明示同意（exchangeSelected=true）才收录；存量 null 默认未同意（HALO-236/138）。
            // 本人查卡（requireConsent=false）不受此过滤影响（HALO-293）。
            if (requireConsent && !Boolean.TRUE.equals(spec.getExchangeSelected())) {
                continue;
            }
            var idx = exchangeSeq[0] + exchangeSeq[1];
            var night = idx % 2 == 0 ? 1 : 2;
            exchangeSeq[night - 1] += 1;
            var no = exchangeSeq[night - 1];
            var row = new LinkedHashMap<String, Object>();
            var signupName = signup.getMetadata() == null ? null : signup.getMetadata().getName();
            row.put("id", cardIdOf(signupName));
            row.put("kind", "exchange");
            row.put("night", night);
            row.put("no", no);
            row.put("title", "");
            row.put("body", spec.getWish().trim());
            row.put("signer", spec.getNickname() == null || spec.getNickname().isBlank()
                ? "匿名同学" : spec.getNickname().trim());
            row.put("wall", spec.getWall() == null ? "" : spec.getWall().trim());
            row.put("school", spec.getSchool() == null ? "" : spec.getSchool().trim());
            row.put("rarity", "common");
            if (includeInternalCode && signup.getMetadata() != null) {
                row.put("code", signup.getMetadata().getName() == null ? "" : signup.getMetadata().getName());
            }
            cards.add(row);
        }
        return cards;
    }

    /* ---------------- 资源读取（插件 classloader） ---------------- */

    private static byte[] readBytes(String classpathLocation) throws java.io.IOException {
        var loader = CardFlipRouter.class.getClassLoader();
        try (var in = loader.getResourceAsStream(classpathLocation)) {
            if (in == null) {
                throw new java.io.FileNotFoundException(classpathLocation);
            }
            return in.readAllBytes();
        }
    }

    private static String readText(String classpathLocation) throws java.io.IOException {
        try (var in = new java.io.ByteArrayInputStream(readBytes(classpathLocation))) {
            var html = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            if (html.contains("<head>") && !html.contains(BASE_TAG)) {
                html = html.replace("<head>", "<head>\n  " + BASE_TAG);
            }
            return html;
        }
    }

    private static MediaType mediaTypeOf(String filename) {
        var dot = filename.lastIndexOf('.');
        if (dot < 0) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
        var ext = filename.substring(dot + 1).toLowerCase(Locale.ROOT);
        return MEDIA_TYPES.getOrDefault(ext, MediaType.APPLICATION_OCTET_STREAM);
    }

    /* ---------------- 只读视图（与 PluginGoodnight 同 GVK，仅用于读取） ---------------- */

    @GVK(group = "goodnight.plugin.halo.run", version = "v1alpha1", kind = "GoodnightLetter",
        plural = "goodnightletters", singular = "goodnightletter")
    public static class GoodnightLetterView extends AbstractExtension {

        private Spec spec;

        public Spec getSpec() {
            return spec;
        }

        public void setSpec(Spec spec) {
            this.spec = spec;
        }

        public static class Spec {
            private String title;
            private String mailSubject;
            private String mailBody;
            private List<Letter> letters;

            public String getTitle() {
                return title;
            }

            public void setTitle(String title) {
                this.title = title;
            }

            public String getMailSubject() {
                return mailSubject;
            }

            public void setMailSubject(String mailSubject) {
                this.mailSubject = mailSubject;
            }

            public String getMailBody() {
                return mailBody;
            }

            public void setMailBody(String mailBody) {
                this.mailBody = mailBody;
            }

            public List<Letter> getLetters() {
                return letters;
            }

            public void setLetters(List<Letter> letters) {
                this.letters = letters;
            }
        }

        public static class Letter {
            private String title;
            private String subject;
            private String body;

            public String getTitle() {
                return title;
            }

            public void setTitle(String title) {
                this.title = title;
            }

            public String getSubject() {
                return subject;
            }

            public void setSubject(String subject) {
                this.subject = subject;
            }

            public String getBody() {
                return body;
            }

            public void setBody(String body) {
                this.body = body;
            }
        }
    }

    @GVK(group = "goodnight.plugin.halo.run", version = "v1alpha1", kind = "Signup",
        plural = "signups", singular = "signup")
    public static class SignupView extends AbstractExtension {

        private Spec spec;

        public Spec getSpec() {
            return spec;
        }

        public void setSpec(Spec spec) {
            this.spec = spec;
        }

        public static class Spec {
            private String email;
            private String nickname;
            private String school;
            private String wall;
            private String wish;
            private String status;
            private String sentAt;
            /** 是否同意公开交换：true=同意，false/null=未同意（存量 null 需站长补录，HALO-236/353）。 */
            private Boolean exchangeSelected;

            public Boolean getExchangeSelected() {
                return exchangeSelected;
            }

            public void setExchangeSelected(Boolean exchangeSelected) {
                this.exchangeSelected = exchangeSelected;
            }

            public String getEmail() {
                return email;
            }

            public void setEmail(String email) {
                this.email = email;
            }

            public String getNickname() {
                return nickname;
            }

            public void setNickname(String nickname) {
                this.nickname = nickname;
            }

            public String getSchool() {
                return school;
            }

            public void setSchool(String school) {
                this.school = school;
            }

            public String getWall() {
                return wall;
            }

            public void setWall(String wall) {
                this.wall = wall;
            }

            public String getWish() {
                return wish;
            }

            public void setWish(String wish) {
                this.wish = wish;
            }

            public String getStatus() {
                return status;
            }

            public void setStatus(String status) {
                this.status = status;
            }

            public String getSentAt() {
                return sentAt;
            }

            public void setSentAt(String sentAt) {
                this.sentAt = sentAt;
            }
        }
    }
}
