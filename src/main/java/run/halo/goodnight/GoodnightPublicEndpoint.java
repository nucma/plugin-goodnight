package run.halo.goodnight;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;
import static run.halo.app.extension.index.query.Queries.equal;

import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import io.github.resilience4j.reactor.ratelimiter.operator.RateLimiterOperator;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.Sort;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.ApiVersion;

/**
 * 晚安计划公开 API（游客可访问）：
 *
 * <ul>
 *   <li>GET  /plugins/PluginGoodnight/config  → 报名开关、参与校墙白名单、未参与提示文案</li>
 *   <li>POST /plugins/PluginGoodnight/send-code → 发送邮箱验证码</li>
 *   <li>POST /plugins/PluginGoodnight/signups → 提交报名（校验验证码 + 校墙白名单）</li>
 * </ul>
 *
 * <p>校墙白名单是准入核心：后台勾选的参与学校列表由 /config 下发给前端用于选择器过滤；
 * 提交时后端再做一次强校验——不在名单里的学校直接拒绝，返回指定提示文案，
 * 避免绕过前端直接调接口。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ApiVersion("api.plugin.halo.run/v1alpha1")
public class GoodnightPublicEndpoint implements CustomEndpoint {

    private static final Pattern EMAIL_PATTERN =
        Pattern.compile("^[^@\\s,;]+@[^@\\s,;]+\\.[^@\\s,;]{2,}$");

    private static final ZoneId ZONE_SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME_FORMATTER =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    static final int NICK_MAX = 60;
    static final int WISH_MIN = 20;
    static final int WISH_MAX = 20000;
    static final int SCHOOL_MAX = 120;
    static final int WALL_MAX = 120;

    /** 配置/密钥读取失败时的统一提示（fail-closed：宁可暂时拒绝也不放开限制）。 */
    static final String CONFIG_UNAVAILABLE_MESSAGE = "系统配置暂时不可用，请稍后再试或联系管理员";

    /** 同一 IP 每分钟最多提交 5 次（含发码），防刷。 */
    static final RateLimiterConfig RATE_CONFIG = RateLimiterConfig.custom()
        .limitForPeriod(5)
        .limitRefreshPeriod(Duration.ofMinutes(1))
        .timeoutDuration(Duration.ZERO)
        .build();

    private final ReactiveExtensionClient client;
    private final GoodnightSetting setting;
    private final VerificationCodeService codeService;
    private final RateLimiterRegistry rateLimiterRegistry;
    private final UnsubscribeService unsubscribeService;
    private final IpLocationService ipLocationService;
    private final SignupReceiptMailService receiptMailService;
    private final GoodnightSecretStore secretStore;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        var tag = "api.plugin.halo.run/v1alpha1/GoodnightPublic";
        return route()
            .GET("/plugins/PluginGoodnight/config", this::getConfig,
                builder -> builder.operationId("GetGoodnightConfig")
                    .description("报名开关、参与校墙白名单与提示文案（公开）")
                    .tag(tag))
            .GET("/plugins/PluginGoodnight/signups/email-domains", this::getRegisteredDomains,
                builder -> builder.operationId("GetGoodnightRegisteredDomains")
                    .description("已报名邮箱的域名去重列表（只读，供查改弹层联想后缀）")
                    .tag(tag))
            .GET("/plugins/PluginGoodnight/signups/check", this::checkEmailRegistered,
                builder -> builder.operationId("CheckGoodnightEmailRegistered")
                    .description("邮箱是否已报名（只读，限流防枚举，只回布尔不泄露详情）")
                    .tag(tag))
            .POST("/plugins/PluginGoodnight/send-code", this::sendCode,
                builder -> builder.operationId("SendGoodnightCode")
                    .description("发送报名邮箱验证码（公开）")
                    .tag(tag))
            .POST("/plugins/PluginGoodnight/signups", this::createSignup,
                builder -> builder.operationId("CreateGoodnightSignup")
                    .description("提交晚安计划报名（公开）")
                    .tag(tag))
            .POST("/plugins/PluginGoodnight/signups/mine/send-code", this::sendMyWishCode,
                builder -> builder.operationId("SendMyGoodnightWishCode")
                    .description("查改本人寄语专用发码：只确认邮箱已报名，不走报名名额与学校校验")
                    .tag(tag))
            .GET("/plugins/PluginGoodnight/signups/mine", this::getMyWish,
                builder -> builder.operationId("GetMyGoodnightWish")
                    .description("凭邮箱验证码查询本人报名寄语（公开）")
                    .tag(tag))
            .PUT("/plugins/PluginGoodnight/signups/mine", this::updateMyWish,
                builder -> builder.operationId("UpdateMyGoodnightWish")
                    .description("凭邮箱验证码在报名窗口内修改本人寄语（公开）")
                    .tag(tag))
            .GET("/plugins/PluginGoodnight/waitlist/captcha", this::waitlistCaptcha,
                builder -> builder.operationId("GetGoodnightWaitlistCaptcha")
                    .description("候补登记的四位字母图形验证码（公开）")
                    .tag(tag))
            .POST("/plugins/PluginGoodnight/waitlist", this::createWaitlist,
                builder -> builder.operationId("CreateGoodnightWaitlist")
                    .description("名额满后登记候补邮箱（公开，需邮箱确认链接完成订阅）")
                    .tag(tag))
            .GET("/plugins/PluginGoodnight/waitlist/confirm", this::confirmWaitlist,
                builder -> builder.operationId("ConfirmGoodnightWaitlist")
                    .description("候补邮箱所有权确认链接（公开，HMAC 校验）")
                    .tag(tag))
            .GET("/plugins/PluginGoodnight/unsubscribe", this::unsubscribePage,
                builder -> builder.operationId("GoodnightUnsubscribePage")
                    .description("邮件页底退订链接打开确认页（公开，令牌校验）")
                    .tag(tag))
            .POST("/plugins/PluginGoodnight/unsubscribe", this::confirmUnsubscribe,
                builder -> builder.operationId("ConfirmGoodnightUnsubscribe")
                    .description("二次确认后退订（公开，令牌校验）")
                    .tag(tag))
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.plugin.halo.run/v1alpha1");
    }

    /**
     * 公开配置与域名联想的短 TTL 缓存：高频访问下不再每次重复 countBy/全表扫描，
     * 新报名落库时立即失效，名额数字最多有 3 秒延迟（与总表验收口径一致）。
     */
    private static final Duration CONFIG_CACHE_TTL = Duration.ofSeconds(3);
    private static final Duration DOMAINS_CACHE_TTL = Duration.ofSeconds(30);
    private static final int MAX_DOMAIN_SCAN = 20000;
    private volatile ConfigView configCache;
    private volatile long configCacheExpiresAt;
    private volatile EmailDomainsView domainsCache;
    private volatile long domainsCacheExpiresAt;

    private void invalidateCaches() {
        configCache = null;
        configCacheExpiresAt = 0;
        domainsCache = null;
        domainsCacheExpiresAt = 0;
    }

    /** 公开配置：下发白名单、开关与名额余量，不含任何隐私信息（不回显报名者邮箱/设备）。 */
    private Mono<ServerResponse> getConfig(ServerRequest request) {
        return withRateLimit(request, publicConfigView()
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(view))
            .onErrorResume(TooManyRequestsException.class, e -> ServerResponse.status(429)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage())))
            .onErrorResume(error -> ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ConfigView(false, List.of(),
                    "您在的学校未参与，请联系您学校的校墙加入！", 0, 0, 0, Map.of(),
                    GoodnightTexts.defaults(), "total", Map.of(),
                    "本次晚安计划报名名额已满，感谢你的热情支持！",
                    "你所在学校的报名名额已满，请联系你学校的校墙申请增加名额。",
                    "", "", "", "closed", 24))));
    }

    private Mono<ConfigView> publicConfigView() {
        var cached = configCache;
        if (cached != null && System.currentTimeMillis() < configCacheExpiresAt) {
            return Mono.just(cached);
        }
        return setting.get()
            .flatMap(cfg -> {
                var allowed = cfg.getAllowedSchools() == null
                    ? List.<String>of() : cfg.getAllowedSchools();
                // 名额与余量用服务端 countBy 计数，不再全量拉取报名者进内存
                var totalMono = client.countBy(Signup.class, null).defaultIfEmpty(0L);
                var schoolKeys = new java.util.LinkedHashSet<String>(allowed);
                if (cfg.getSchoolQuotas() != null) {
                    schoolKeys.addAll(cfg.getSchoolQuotas().keySet());
                }
                var perSchoolMono = reactor.core.publisher.Flux.fromIterable(schoolKeys)
                    .filter(school -> school != null && !school.isBlank())
                    .flatMap(school -> countBy("spec.school", school)
                        .map(n -> Map.entry(school, n.intValue()))
                        .defaultIfEmpty(Map.entry(school, 0)), 4)
                    .collectMap(Map.Entry::getKey, Map.Entry::getValue);
                return Mono.zip(totalMono, perSchoolMono)
                    .map(tuple -> {
                        var totalUsed = (int) Math.min((long) Integer.MAX_VALUE, tuple.getT1());
                        var perSchoolUsed = tuple.getT2();
                        var windowError = signupWindowError(cfg);
                        return new ConfigView(cfg.isSignupOpen() && windowError == null, allowed, notBlank(
                                cfg.getNotAllowedMessage(),
                                "您在的学校未参与，请联系您学校的校墙加入！"),
                            cfg.getTotalQuota(), totalUsed, cfg.getPerSchoolQuota(),
                            perSchoolUsed == null ? Map.<String, Integer>of() : perSchoolUsed,
                            GoodnightTexts.merge(cfg.getTexts()),
                            isPerSchool(cfg) ? "perSchool" : "total",
                            cfg.getSchoolQuotas() == null ? Map.<String, Integer>of() : cfg.getSchoolQuotas(),
                            notBlank(cfg.getQuotaFullMessage(), "本次晚安计划报名名额已满，感谢你的热情支持！"),
                            notBlank(cfg.getSchoolQuotaFullMessage(),
                                "你所在学校的报名名额已满，请联系你学校的校墙申请增加名额。"),
                            nz(cfg.getSignupStartAt()), nz(cfg.getSignupEndAt()),
                            windowError == null ? "" : windowError,
                            signupState(cfg),
                            Math.max(8, Math.min(120, cfg.getMarqueeDuration())));
                    });
            })
            .doOnNext(view -> {
                configCache = view;
                configCacheExpiresAt = System.currentTimeMillis() + CONFIG_CACHE_TTL.toMillis();
            });
    }

    private Mono<ServerResponse> sendCode(ServerRequest request) {
        return withRateLimit(request, request.bodyToMono(EmailRequest.class)
            .flatMap(body -> {
                var email = body.email() == null ? "" : body.email().trim();
                if (!isEmail(email)) {
                    return Mono.error(new IllegalArgumentException("请填写正确的邮箱地址"));
                }
                var school = body.school() == null ? "" : body.school().trim();
                var wall = body.wall() == null ? "" : body.wall().trim();
                if (hasUnsafeMarkup(school) || hasUnsafeMarkup(wall)) {
                    return Mono.error(new IllegalArgumentException(
                        "校墙/学校名称不能包含 < > & 引号等特殊符号"));
                }
                if (wall.length() > WALL_MAX || school.length() > SCHOOL_MAX) {
                    return Mono.error(new IllegalArgumentException("填写内容过长"));
                }
                // 前置校验收制在发码之前：名额满/学校未参与时直接拦截，不发送验证码邮件，减轻邮件负担
                var probe = new SignupRequest(email, null, null, school, null, null, null, null);
                return ensureSignupOpen(probe)
                    .then(ensureSchoolAllowed(probe, request))
                    .then(ensureQuotaAvailable(probe))
                    .then(Mono.defer(() -> codeService.sendCodeFast(email, school, wall)));
            })
            .flatMap(outcome -> switch (outcome) {
                case SENT -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new OkView(true, "验证码已发送，请查收邮件"));
                case THROTTLED -> ServerResponse.status(429).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorResponse("发送过于频繁，请 60 秒后再试"));
                case FAILED -> ServerResponse.status(503).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorResponse("验证码邮件发送失败，请稍后重试或联系管理员"));
            })
            .onErrorResume(SchoolNotAllowedException.class, e -> ServerResponse.status(403)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(new ErrorResponse(e.getMessage())))
            .onErrorResume(QuotaFullException.class, e -> ServerResponse.status(403)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(new ErrorResponse(e.getMessage())))
            .onErrorResume(SignupClosedException.class, e -> ServerResponse.status(403)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(new ErrorResponse(e.getMessage())))
            .onErrorResume(IllegalArgumentException.class, e -> ServerResponse.badRequest()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage()))))
            .onErrorResume(TooManyRequestsException.class, e -> ServerResponse.status(429)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage())));
    }

    /** 报名写入互斥：名额/重复邮箱/设备去重检查与落库必须串行，防止并发超名额或重复登记。 */
    private static final ReactiveMutex SIGNUP_MUTEX = new ReactiveMutex();

    private Mono<ServerResponse> createSignup(ServerRequest request) {
        return withRateLimit(request, request.bodyToMono(SignupRequest.class)
            .flatMap(this::ensureSignupOpen)
            .flatMap(this::validateFields)
            .flatMap(body -> ensureSchoolAllowed(body, request))
            .flatMap(body -> SIGNUP_MUTEX.withLock(() -> ensureNotDuplicate(body).thenReturn(body)
                .flatMap(b -> ensureDeviceAllowed(b).thenReturn(b))
                .flatMap(b -> ensureQuotaAvailable(b).thenReturn(b))
                .flatMap(b -> verifyCode(b, clientIp(request)))
                .flatMap(b -> {
                    var ip = clientIp(request);
                    // 报名落库不等待外部 IP 归属地查询：先以空省市落库，查询成功后异步补全，
                    // 避免 ip-api.com 超时（3 秒）把「填完验证码自动提交」拖成长时间验证中。
                    return client.create(toEntity(b, ip, "", ""))
                        .doOnNext(signup -> {
                            invalidateCaches();
                            enrichLocation(signup, ip);
                            // 报名成功回执邮件：在独立线程异步派发、失败不影响报名（服务内也会吞掉异常）。
                            Mono.defer(() -> receiptMailService.send(signup))
                                .subscribeOn(Schedulers.boundedElastic())
                                .subscribe(ignored -> { }, error ->
                                    log.warn("报名回执邮件派发失败（不影响报名）: {}", error.toString()));
                        });
                })))
            // 提交提速：只走服务端 countBy 拿总数，不再把全量 Signup 拉到内存算名次。
            .flatMap(signup -> client.countBy(Signup.class, null)
                .map(n -> {
                    int total = (int) Math.max(1, n);
                    return new OkView(true, "报名成功", total, total);
                }))
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(view))
            .onErrorResume(SchoolNotAllowedException.class, e -> ServerResponse.status(403)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage())))
            .onErrorResume(QuotaFullException.class, e -> ServerResponse.status(403)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage())))
            .onErrorResume(DeviceDuplicateException.class, e -> ServerResponse.status(409)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage())))
            .onErrorResume(SignupClosedException.class, e -> ServerResponse.status(403)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage())))
            .onErrorResume(IllegalArgumentException.class, e -> ServerResponse.badRequest()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage())))
            .onErrorResume(error -> {
                log.error("提交晚安计划报名失败", error);
                return ServerResponse.status(500).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorResponse("提交失败，请稍后重试"));
            }))
            .onErrorResume(TooManyRequestsException.class, e -> ServerResponse.status(429)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage())));
    }

    /**
     * 异步补全报名的 IP 归属地：报名已落库并响应，查询失败或记录已被删除都只记日志。
     * 只在省市仍为空时写入，避免覆盖运营后来手工修正的内容，也避免并发写冲突重试。
     */
    private void enrichLocation(Signup created, String ip) {
        if (created == null || created.getMetadata() == null || created.getSpec() == null) {
            return;
        }
        var name = created.getMetadata().getName();
        if (name == null || name.isBlank()) {
            return;
        }
        ipLocationService.locate(ip)
            .filter(loc -> !(nz(loc.province()).isBlank() && nz(loc.city()).isBlank()))
            .flatMap(loc -> client.fetch(Signup.class, name)
                .flatMap(fresh -> {
                    var spec = fresh.getSpec();
                    if (spec == null || !(nz(spec.getProvince()).isBlank() && nz(spec.getCity()).isBlank())) {
                        return Mono.empty();
                    }
                    spec.setProvince(loc.province());
                    spec.setCity(loc.city());
                    return client.update(fresh);
                }))
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe(updated -> { }, error ->
                log.warn("报名 IP 归属地补全失败（不影响报名）: {}", error.toString()));
    }

    /**
     * 已报名邮箱的域名去重列表：查改弹层的后缀联想只提示已报名过的域名，
     * 不提示通用邮箱后缀，减少输入负担。只回域名、不回具体邮箱，且限流。
     */
    private Mono<ServerResponse> getRegisteredDomains(ServerRequest request) {
        return withRateLimit(request, publicDomainsView()
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(view))
            .onErrorResume(TooManyRequestsException.class, e -> ServerResponse.status(429)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage()))));
    }

    private Mono<EmailDomainsView> publicDomainsView() {
        var cached = domainsCache;
        if (cached != null && System.currentTimeMillis() < domainsCacheExpiresAt) {
            return Mono.just(cached);
        }
        return client.listAll(Signup.class, null, Sort.unsorted())
            .take(MAX_DOMAIN_SCAN)
            .mapNotNull(signup -> {
                var email = normalizeEmail(signup.getSpec() == null ? "" : signup.getSpec().getEmail());
                var at = email.lastIndexOf('@');
                if (at <= 0 || at >= email.length() - 1) return null;
                return email.substring(at + 1);
            })
            .collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new))
            .map(domains -> new EmailDomainsView(new java.util.ArrayList<>(domains)))
            .doOnNext(view -> {
                domainsCache = view;
                domainsCacheExpiresAt = System.currentTimeMillis() + DOMAINS_CACHE_TTL.toMillis();
            });
    }

    /**
     * 邮箱是否已报名：供报名表单与查改弹层在填完邮箱后立即核验，避免用户写完长文案才知道重复。
     * 只读、限流；只回布尔，不回昵称/学校/寄语等任何详情，防止公开接口被用来枚举报名者信息。
     */
    private Mono<ServerResponse> checkEmailRegistered(ServerRequest request) {
        var email = normalizeEmail(request.queryParam("email").orElse(""));
        if (!EMAIL_PATTERN.matcher(email).matches()) {
            return badRequest("邮箱格式不正确");
        }
        return withRateLimit(request, findMySignup(email)
            .map(signup -> new EmailCheckView(true))
            .defaultIfEmpty(new EmailCheckView(false))
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(view))
            .onErrorResume(TooManyRequestsException.class, e -> ServerResponse.status(429)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage()))));
    }

    /**
     * 查改本人寄语专用发码。
     * 不能复用报名用的 send-code：那条链路会先做学校/名额/窗口校验，
     * 而查改场景用户只填邮箱、且报名可能已结束，会被误判为 403。
     * 这里只确认邮箱确实有报名记录，再按记录里的学校选发信账号发码。
     */
    private Mono<ServerResponse> sendMyWishCode(ServerRequest request) {
        return withRateLimit(request, request.bodyToMono(EmailRequest.class)
            .flatMap(body -> {
                var email = normalizeEmail(body.email() == null ? "" : body.email());
                if (!EMAIL_PATTERN.matcher(email).matches()) {
                    throw new IllegalArgumentException("邮箱格式不正确");
                }
                // HALO-243：未报名邮箱也返回模糊成功，不泄露报名存在性；只在确有报名时发码
                return findMySignup(email)
                    .flatMap(signup -> codeService.sendCodeFast(
                        email, nz(signup.getSpec().getSchool()), nz(signup.getSpec().getWall())))
                    .defaultIfEmpty(VerificationCodeService.SendOutcome.SENT);
            })
            .flatMap(outcome -> switch (outcome) {
                case SENT -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new OkView(true, "若该邮箱已报名，验证码已发送，请查收邮件"));
                case THROTTLED -> ServerResponse.status(429).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorResponse("发送过于频繁，请 60 秒后再试"));
                case FAILED -> ServerResponse.status(503).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorResponse("验证码邮件发送失败，请稍后重试或联系管理员"));
            })
            .onErrorResume(IllegalArgumentException.class, e -> badRequest(e.getMessage()))
            .onErrorResume(TooManyRequestsException.class, e -> ServerResponse.status(429)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage()))));
    }

    /**
     * 查询本人寄语：邮箱 + 一次性验证码确认归属，只回本人 wish，不回昵称/学校/IP 等字段。
     * GET 参数：email、code（走专用的 signups/mine/send-code 发送）。
     */
    private Mono<ServerResponse> getMyWish(ServerRequest request) {
        var email = normalizeEmail(request.queryParam("email").orElse(""));
        var code = request.queryParam("code").orElse("");
        if (!EMAIL_PATTERN.matcher(email).matches()) {
            return badRequest("邮箱格式不正确");
        }
        return withRateLimit(request, Mono.fromCallable(() -> {
            // 只读查询不消费验证码：同一个弹层里查完紧接着改，码仍需有效
            var checkIp = clientIp(request);
            var checkOk = "unknown".equals(checkIp)
                ? codeService.check(email, code)
                : codeService.check(email, code, checkIp);
            if (!checkOk) {
                throw new IllegalArgumentException("验证码错误或已过期，请重新获取");
            }
            return true;
        }).flatMap(ok -> findMySignup(email))
            .flatMap(signup -> beforeWishWindowClose().flatMap(open ->
                ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new WishView(nz(signup.getSpec().getWish()), open))))
            .switchIfEmpty(ServerResponse.status(404).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse("该邮箱没有报名记录")))
            .onErrorResume(IllegalArgumentException.class, e -> badRequest(e.getMessage()))
            .onErrorResume(TooManyRequestsException.class, e -> ServerResponse.status(429)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage()))));
    }

    /**
     * 修改本人寄语：邮箱 + 一次性验证码确认归属，且必须在报名窗口内（发信开始前）。
     * 窗口关闭后只读不写，避免寄语进入已生成/在发的信堆后造成内容不一致。
     */
    private Mono<ServerResponse> updateMyWish(ServerRequest request) {
        return withRateLimit(request, request.bodyToMono(WishUpdateRequest.class)
            .flatMap(body -> {
                var email = normalizeEmail(body.email());
                if (!EMAIL_PATTERN.matcher(email).matches()) throw new IllegalArgumentException("邮箱格式不正确");
                var wish = body.wish() == null ? "" : body.wish().trim();
                if (wish.length() < WISH_MIN || wish.length() > WISH_MAX) {
                    throw new IllegalArgumentException("寄语需 " + WISH_MIN + "–" + WISH_MAX + " 个字");
                }
                var code = body.code() == null ? "" : body.code();
                // 校验顺序固定为：报名窗口 → 报名记录存在 → 消费验证码 → 更新记录。
                // 1) 窗口关闭等失败不应把用户手里的验证码烧掉，否则稍后重试会误报「验证码错误或已过期」；
                // 2) 先查报名记录再消费验证码：记录已被后台删除时直接 404，不得烧码
                //    （旧顺序先 verify 再 findMySignup，返回 404 的同时用户验证码已被消费掉）；
                // 3) 存在性确认后才 verify 消费验证码，校验失败不触碰记录。
                return setting.get()
                    .map(cfg -> {
                        var error = cfg.isSignupOpen() ? signupWindowError(cfg) : "报名暂未开放，请稍后再来";
                        if (error != null) {
                            throw new SignupClosedException(error);
                        }
                        return true;
                    })
                    .defaultIfEmpty(true)
                    // defer：窗口校验失败时不得触发查库，只有通过窗口校验才去查报名记录
                    .then(Mono.defer(() -> findMySignup(email)))
                    .flatMap(signup -> {
                        var verifyIp = clientIp(request);
                        var verifyOk = "unknown".equals(verifyIp)
                            ? codeService.verify(email, code)
                            : codeService.verify(email, code, verifyIp);
                        if (!verifyOk) {
                            throw new IllegalArgumentException("验证码错误或已过期，请重新获取");
                        }
                        signup.getSpec().setWish(wish);
                        // 更新失败（如并发写入冲突）时验证码已被消费：码是一次性的，
                        // 用户重新获取即可；此处不回溯验证码，避免已判定失败的码被复用。
                        return client.update(signup);
                    })
                    .map(signup -> new WishView(nz(signup.getSpec().getWish()), true));
            })
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(view))
            .switchIfEmpty(ServerResponse.status(404).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse("该邮箱没有报名记录")))
            .onErrorResume(SignupClosedException.class, e -> ServerResponse.status(403)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage())))
            .onErrorResume(IllegalArgumentException.class, e -> badRequest(e.getMessage()))
            .onErrorResume(TooManyRequestsException.class, e -> ServerResponse.status(429)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage()))));
    }

    /** 按邮箱定位本人报名记录（邮箱已归一）。找不到返回 empty。 */
    private Mono<Signup> findMySignup(String email) {
        var options = ListOptions.builder().andQuery(equal("spec.email", normalizeEmail(email))).build();
        return client.listAll(Signup.class, options, Sort.unsorted()).next();
    }

    /** 退订前确认该邮箱仍在报名名单里：后台删除报名后，旧邮件里的退订按钮不应再可操作。 */
    private Mono<Boolean> signupExists(String email) {
        return findMySignup(email).hasElement();
    }

    /** 报名窗口是否仍开放（用于前端决定是否展示"修改"入口）；全程非阻塞，不在响应链上 block。 */
    private Mono<Boolean> beforeWishWindowClose() {
        return setting.get()
            .map(cfg -> cfg == null || cfg.isSignupOpen() && signupWindowError(cfg) == null)
            .defaultIfEmpty(true)
            .onErrorReturn(false);
    }

    private static Mono<ServerResponse> badRequest(String message) {
        return ServerResponse.badRequest().contentType(MediaType.APPLICATION_JSON)
            .bodyValue(new ErrorResponse(message));
    }

    /** 校墙白名单准入：名单为空表示不限制；非空时学校全称必须精确命中。 */
    private Mono<SignupRequest> ensureSchoolAllowed(SignupRequest body, ServerRequest request) {
        return setting.get().flatMap(cfg -> {
            if (cfg.isConfigUnavailable()) {
                return Mono.<SignupRequest>error(new SignupClosedException(CONFIG_UNAVAILABLE_MESSAGE));
            }
            var allowed = cfg.getAllowedSchools();
            if (allowed == null || allowed.isEmpty()) {
                return Mono.just(body); // 未配置名单时不限制
            }
            var school = StringUtils.trimToNull(body.school());
            var hit = allowed.stream()
                .anyMatch(s -> s != null && s.trim().equals(school));
            if (hit) {
                return Mono.just(body);
            }
            return Mono.<SignupRequest>error(new SchoolNotAllowedException(notBlank(
                cfg.getNotAllowedMessage(),
                "您在的学校未参与，请联系您学校的校墙加入！")));
        });
    }

    private Mono<SignupRequest> ensureSignupOpen(SignupRequest body) {
        return setting.get()
            .flatMap(cfg -> {
                if (cfg.isConfigUnavailable()) {
                    return Mono.<SignupRequest>error(new SignupClosedException(CONFIG_UNAVAILABLE_MESSAGE));
                }
                var error = cfg.isSignupOpen() ? signupWindowError(cfg) : "报名暂未开放，请稍后再来";
                return error == null
                    ? Mono.just(body)
                    : Mono.error(new SignupClosedException(error));
            })
            .switchIfEmpty(Mono.just(body));
    }

    /** 报名起止时间校验：yyyy-MM-dd'T'HH:mm（北京时间），留空不限制；返回 null 表示在时段内。 */
    static String signupWindowError(GoodnightSetting.BasicConfig cfg) {
        var now = LocalDateTime.now(ZONE_SHANGHAI);
        var start = parseLocal(cfg.getSignupStartAt());
        var end = parseLocal(cfg.getSignupEndAt());
        if (start != null && now.isBefore(start)) {
            return "报名尚未开始，将于 " + TIME_FORMATTER.format(start) + " 开启，敬请期待！";
        }
        if (end != null && now.isAfter(end)) {
            return "本次报名已于 " + TIME_FORMATTER.format(end) + " 结束，感谢你的关注！";
        }
        return null;
    }

    /** 报名状态：open=可报名；notStarted=未到开始时间；ended=已过结束时间；closed=后台手动关闭。 */
    static String signupState(GoodnightSetting.BasicConfig cfg) {
        if (!cfg.isSignupOpen()) {
            return "closed";
        }
        var now = LocalDateTime.now(ZONE_SHANGHAI);
        var start = parseLocal(cfg.getSignupStartAt());
        var end = parseLocal(cfg.getSignupEndAt());
        if (start != null && now.isBefore(start)) {
            return "notStarted";
        }
        if (end != null && now.isAfter(end)) {
            return "ended";
        }
        return "open";
    }

    private static LocalDateTime parseLocal(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(value.trim().replace(' ', 'T'));
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** 字段格式校验（不含验证码）：让校墙准入、名额等前置校验先于验证码执行。 */
    private Mono<SignupRequest> validateFields(SignupRequest body) {
        var email = StringUtils.trimToNull(body.email());
        if (email == null || !isEmail(email)) {
            return Mono.error(new IllegalArgumentException("请填写正确的邮箱地址"));
        }
        var nickname = StringUtils.trimToNull(body.nickname());
        var school = StringUtils.trimToNull(body.school());
        var wall = StringUtils.trimToNull(body.wall());
        if (nickname == null || school == null || wall == null) {
            return Mono.error(new IllegalArgumentException("称呼、学校、校墙均不能为空"));
        }
        if (nickname.length() > NICK_MAX || school.length() > SCHOOL_MAX
            || wall.length() > WALL_MAX) {
            return Mono.error(new IllegalArgumentException("填写内容过长"));
        }
        // 称呼/学校/校墙会进报名回执与验证码邮件 HTML，禁止 HTML 元字符，防邮件内容注入钓鱼
        if (hasUnsafeMarkup(nickname) || hasUnsafeMarkup(school) || hasUnsafeMarkup(wall)) {
            return Mono.error(new IllegalArgumentException(
                "称呼、学校、校墙不能包含 < > & 引号等特殊符号"));
        }
        var wish = body.wish() == null ? "" : body.wish().trim();
        if (wish.length() < WISH_MIN) {
            return Mono.error(new IllegalArgumentException("晚安内容至少要写 "
                + WISH_MIN + " 个字"));
        }
        if (wish.length() > WISH_MAX) {
            return Mono.error(new IllegalArgumentException("晚安内容不能超过 "
                + WISH_MAX + " 字"));
        }
        var deviceId = StringUtils.trimToNull(body.deviceId());
        if (deviceId != null && deviceId.length() > 128) {
            deviceId = deviceId.substring(0, 128);
        }
        return Mono.just(new SignupRequest(email, body.code(), nickname, school, wall, wish, deviceId, body.exchangeSelected()));
    }

    /** 仅拦截控制字符与尖括号；&、引号、反斜杠由输出层统一转义，不再误拒合法校名。 */
    static boolean hasUnsafeMarkup(String value) {
        if (value == null) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '<' || c == '>') {
                return true;
            }
        }
        return false;
    }

    /** 验证码校验放在最后：前面准入都通过才消费验证码，用户体验更好。 */
    private Mono<SignupRequest> verifyCode(SignupRequest body, String ip) {
        if (!codeService.verify(body.email(), body.code() == null ? "" : body.code(), ip)) {
            return Mono.error(new IllegalArgumentException("验证码错误或已过期，请重新获取"));
        }
        return Mono.just(body);
    }

    /** 服务端计数：走索引查询只统计条数，不把对象拉到内存（提交提速）。 */
    private Mono<Long> countBy(String field, String value) {
        return client.countBy(Signup.class, ListOptions.builder()
            .andQuery(equal(field, value)).build());
    }

    /** 同一邮箱只允许报名一次（大小写归一，与验证码/落库口径一致）。 */
    private Mono<Void> ensureNotDuplicate(SignupRequest body) {
        return countBy("spec.email", normalizeEmail(body.email()))
            .flatMap(n -> n == 0
                ? Mono.empty()
                : Mono.error(new IllegalArgumentException("该邮箱已报名，请勿重复提交")));
    }

    /** 同一设备去重：开关开启时，deviceId 已存在即拒绝。 */
    private Mono<Void> ensureDeviceAllowed(SignupRequest body) {
        return setting.get().flatMap(cfg -> {
            if (!cfg.isDeviceDedupe() || StringUtils.isBlank(body.deviceId())) {
                return Mono.empty();
            }
            return countBy("spec.deviceId", body.deviceId())
                .flatMap(n -> n == 0
                    ? Mono.<Void>empty()
                    : Mono.error(new DeviceDuplicateException(notBlank(
                        cfg.getDeviceDuplicateMessage(), "该设备已报名，请勿重复提交！"))));
        });
    }

    /** 名额模式：perSchool=按各校名额（总名额失效）；其余按总名额。 */
    private static boolean isPerSchool(GoodnightSetting.BasicConfig cfg) {
        return "perSchool".equalsIgnoreCase(cfg.getQuotaMode());
    }

    /** 候补登记图形验证码：4 位大写字母，服务端一次性状态、绑 IP，5 分钟内有效。 */
    private static final SecureRandom CAPTCHA_RANDOM = new SecureRandom();
    private static final String CAPTCHA_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final long CAPTCHA_TTL_MS = Duration.ofMinutes(5).toMillis();
    private static final int MAX_TRACKED_CAPTCHAS = 5000;
    private static final Map<String, WaitlistCaptcha> WAITLIST_CAPTCHAS =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, Integer> WAITLIST_CAPTCHA_FAILS =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final int WAITLIST_CAPTCHA_MAX_FAILS = 3;

    private record WaitlistCaptcha(String code, long expiresAt, String ip) {}

    /** 随机不透明 token：答案不再编码进 token（旧方案 token 用答案做 HMAC，换码即可猜）。 */
    private static String randomCaptchaToken() {
        var bytes = new byte[18];
        CAPTCHA_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static void pruneWaitlistCaptchas() {
        if (WAITLIST_CAPTCHAS.size() <= MAX_TRACKED_CAPTCHAS) {
            return;
        }
        long now = System.currentTimeMillis();
        WAITLIST_CAPTCHAS.entrySet().removeIf(e -> e.getValue() == null || e.getValue().expiresAt() < now);
        int excess = WAITLIST_CAPTCHAS.size() - MAX_TRACKED_CAPTCHAS;
        if (excess > 0) {
            // 批量淘汰到上限以内（先丢最早过期的），不再每次只删 1 条
            WAITLIST_CAPTCHAS.entrySet().stream()
                .sorted(java.util.Comparator.comparingLong(e -> e.getValue() == null
                    ? Long.MIN_VALUE : e.getValue().expiresAt()))
                .limit(excess)
                .map(Map.Entry::getKey)
                .toList()
                .forEach(WAITLIST_CAPTCHAS::remove);
        }
        if (WAITLIST_CAPTCHA_FAILS.size() > MAX_TRACKED_CAPTCHAS) {
            WAITLIST_CAPTCHA_FAILS.keySet().removeIf(k -> !WAITLIST_CAPTCHAS.containsKey(k));
        }
    }

    private Mono<ServerResponse> waitlistCaptcha(ServerRequest request) {
        var ip = clientIp(request);
        return withRateLimit(request, Mono.<CaptchaView>fromCallable(() -> {
            var code = new StringBuilder(4);
            for (int i = 0; i < 4; i++) {
                code.append(CAPTCHA_ALPHABET.charAt(CAPTCHA_RANDOM.nextInt(CAPTCHA_ALPHABET.length())));
            }
            pruneWaitlistCaptchas();
            var token = randomCaptchaToken();
            String image;
            try {
                image = captchaPng(code.toString());
            } catch (Exception e) {
                WAITLIST_CAPTCHAS.remove(token);
                log.warn("候补验证码图片生成失败: {}", e.toString());
                throw new IllegalStateException("验证码图片暂不可用，请稍后重试", e);
            }
            WAITLIST_CAPTCHAS.put(token, new WaitlistCaptcha(code.toString(),
                System.currentTimeMillis() + CAPTCHA_TTL_MS, ip));
            return new CaptchaView(token, image);
        }).flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(view))
            .onErrorResume(IllegalStateException.class, e -> ServerResponse.status(503)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage() == null ? "验证码图片暂不可用" : e.getMessage()))));
    }

    /** 候补登记：两次邮箱一致 + 图形验证码通过（一次性、绑 IP），登记到独立名单，不占报名名额。 */
    private Mono<ServerResponse> createWaitlist(ServerRequest request) {
        var ip = clientIp(request);
        return withRateLimit(request, request.bodyToMono(WaitlistRequest.class)
            .defaultIfEmpty(new WaitlistRequest(null, null, null, null))
            .flatMap(body -> {
                var email = StringUtils.trimToNull(body.email());
                var confirm = StringUtils.trimToNull(body.emailConfirm());
                if (email == null || !isEmail(email)) {
                    return Mono.error(new IllegalArgumentException("请填写正确的邮箱地址"));
                }
                if (confirm == null || !email.toLowerCase(Locale.ROOT)
                    .equals(confirm.toLowerCase(Locale.ROOT))) {
                    return Mono.error(new IllegalArgumentException("两次填写的邮箱不一致"));
                }
                var answer = body.captcha() == null ? "" : body.captcha().trim().toUpperCase(Locale.ROOT);
                if (!consumeWaitlistCaptcha(body.captchaToken(), answer, ip)) {
                    return Mono.error(new IllegalArgumentException("验证码错误或已过期，请重新输入"));
                }
                return registerWaitlist(normalizeEmail(email), request);
            })
            .onErrorResume(IllegalArgumentException.class, e -> ServerResponse.badRequest()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage() == null ? "提交失败" : e.getMessage())))
            .onErrorResume(error -> {
                log.warn("候补登记失败: {}", error.toString());
                return ServerResponse.status(500).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorResponse("登记失败，请稍后重试"));
            }));
    }

    /** 候补确认令牌有效期（7 天）与重复登记重发冷却（60 秒）。 */
    private static final Duration WAITLIST_CONFIRM_TTL = Duration.ofDays(7);
    private static final long WAITLIST_RESEND_COOLDOWN_MS = 60_000L;

    private Mono<ServerResponse> registerWaitlist(String normalized, ServerRequest request) {
        var options = ListOptions.builder()
            .andQuery(equal("spec.email", normalized)).build();
        var baseUrl = resolveSiteBaseUrl(request);
        return baseUrl.flatMap(root -> {
            if (root == null || root.isBlank()) {
                return ServerResponse.badRequest().contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorResponse("无法确定站点地址，请配置站点根地址后重试"));
            }
            return client.listAll(GoodnightWaitlist.class, options, Sort.unsorted()).collectList()
            .flatMap(existing -> {
                if (!existing.isEmpty()) {
                    var first = existing.get(0);
                    if (first.getSpec() != null
                        && !Boolean.FALSE.equals(first.getSpec().getVerified())) {
                        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(new OkView(true, "已登记并确认，无需重复提交"));
                    }
                    var lastSent = first.getSpec() == null ? 0L : parseLongSafe(first.getSpec().getConfirmSentAt());
                    if (System.currentTimeMillis() - lastSent < WAITLIST_RESEND_COOLDOWN_MS) {
                        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(new OkView(true, "已登记，确认邮件已发送，请查收邮箱（稍后可重新发送）"));
                    }
                    // 未确认重复登记：换发一次性新令牌并重发确认信，避免首封丢失导致卡死（HALO-235/021）
                    // CRD 只存 SHA-256 哈希，杜绝明文令牌泄露（HALO-021）
                    var token = randomCaptchaToken() + randomCaptchaToken();
                    first.getSpec().setConfirmToken(sha256Hex(token));
                    first.getSpec().setConfirmExpiresAt(Instant.now().plus(WAITLIST_CONFIRM_TTL).toString());
                    first.getSpec().setConfirmSentAt(String.valueOf(System.currentTimeMillis()));
                    return client.update(first)
                        .then(sendWaitlistConfirmation(normalized, token, root))
                        .then(ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(new OkView(true, "已重新发送确认邮件，请到邮箱点击确认链接完成订阅")));
                }
                var item = new GoodnightWaitlist();
                var metadata = new Metadata();
                metadata.setName("gn-wait-" + UUID.randomUUID().toString().replace("-", ""));
                item.setMetadata(metadata);
                var spec = new GoodnightWaitlist.Spec();
                spec.setEmail(normalized);
                spec.setCreatedAt(TIME_FORMATTER.format(Instant.now().atZone(ZONE_SHANGHAI)));
                spec.setSource("quota-full");
                spec.setVerified(false);
                var token = randomCaptchaToken() + randomCaptchaToken();
                spec.setConfirmToken(sha256Hex(token));
                spec.setConfirmExpiresAt(Instant.now().plus(WAITLIST_CONFIRM_TTL).toString());
                spec.setConfirmSentAt(String.valueOf(System.currentTimeMillis()));
                item.setSpec(spec);
                return client.create(item)
                    .flatMap(saved -> sendWaitlistConfirmation(normalized, token, root).thenReturn(saved))
                    .then(ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(new OkView(true, "已登记，请到邮箱点击确认链接完成订阅")));
            });
        });
    }

    private static long parseLongSafe(String raw) {
        try {
            return raw == null || raw.isBlank() ? 0L : Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * 候补邮箱所有权确认（双重选择加入）：一次性且 7 天内有效的随机令牌校验通过后标记已验证并清空令牌。
     */
    private Mono<ServerResponse> confirmWaitlist(ServerRequest request) {
        var email = StringUtils.trimToNull(request.queryParam("email").orElse(null));
        var token = StringUtils.trimToNull(request.queryParam("token").orElse(null));
        if (email == null || token == null) {
            return htmlResponse("确认链接无效", "确认链接缺少必要参数。");
        }
        var normalized = normalizeEmail(email);
        var options = ListOptions.builder()
            .andQuery(equal("spec.email", normalized)).build();
        return client.listAll(GoodnightWaitlist.class, options, Sort.unsorted())
            .collectList()
            .flatMap(items -> {
                if (items.isEmpty()) {
                    return htmlResponse("未找到登记", "该邮箱尚未登记候补，无需确认。");
                }
                var item = items.get(0);
                var spec = item.getSpec();
                if (spec == null || !Boolean.FALSE.equals(spec.getVerified())) {
                    return htmlResponse("订阅已确认", "邮箱已验证，无需重复确认。");
                }
                var expected = spec.getConfirmToken();
                var presentedHash = sha256Hex(token);
                if (expected == null || expected.isBlank()
                    || !MessageDigest.isEqual(expected.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        presentedHash.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                    return htmlResponse("确认链接无效", "链接已失效或已被使用，请重新登记获取新链接。");
                }
                try {
                    var expires = Instant.parse(spec.getConfirmExpiresAt());
                    if (expires.isBefore(Instant.now())) {
                        return htmlResponse("确认链接已过期", "链接已超过 7 天有效期，请重新登记获取新链接。");
                    }
                } catch (Exception e) {
                    return htmlResponse("确认链接无效", "链接已失效，请重新登记获取新链接。");
                }
                spec.setVerified(true);
                spec.setConfirmToken(null);
                spec.setConfirmExpiresAt(null);
                return client.update(item)
                    .then(htmlResponse("订阅已确认", "邮箱已验证，下一轮报名开放时将通知你。"));
            })
            .onErrorResume(error -> {
                log.warn("候补邮箱确认失败: {}", error.toString());
                return htmlResponse("确认失败", "系统暂时不可用，请稍后重试。");
            });
    }

    /** 一次性确认令牌只以 SHA-256 十六进制存 CRD，邮件里发送的是原文。 */
    static String sha256Hex(String raw) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            var bytes = digest.digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var sb = new StringBuilder(bytes.length * 2);
            for (var b : bytes) {
                sb.append(String.format("%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("生成候补确认令牌摘要失败", e);
        }
    }

    private static String signHmac(String payload, String secret) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
            var raw = mac.doFinal(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var sb = new StringBuilder(raw.length * 2);
            for (byte b : raw) {
                sb.append(String.format("%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("生成候补确认签名失败", e);
        }
    }

    /**
     * 站点根地址只采信后台显式配置的 siteBaseUrl，绝不采信请求 Host / X-Forwarded-Host
     * （HALO-235 / HALO-283：防 Host 头投毒把确认令牌发到攻击者域名），也不硬编码第三方域名。
     */
    private Mono<String> resolveSiteBaseUrl(ServerRequest request) {
        return setting.get().map(cfg -> {
            var configured = cfg.getSiteBaseUrl();
            if (configured == null || configured.isBlank()) {
                return "";
            }
            var value = configured.trim().replaceAll("/+$", "");
            try {
                var uri = java.net.URI.create(value);
                var scheme = uri.getScheme();
                var host = uri.getHost();
                if (("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && (uri.getRawPath() == null || uri.getRawPath().isEmpty()
                        || "/".equals(uri.getRawPath()))
                    && isValidBaseHost(host)
                    && (uri.getPort() == -1 || (uri.getPort() >= 1 && uri.getPort() <= 65535))) {
                    return value;
                }
            } catch (Exception ignored) {
                // 无效配置按未配置处理，由调用方明确报错
            }
            return "";
        });
    }

    /** HALO-235：允许 IPv6 与 IDN 域名，拒绝伪造主机名，避免拼坏确认链接。 */
    private static boolean isValidBaseHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            try {
                return java.net.InetAddress.getByName(host.substring(1, host.length() - 1))
                    instanceof java.net.Inet6Address;
            } catch (Exception e) {
                return false;
            }
        }
        try {
            var ascii = java.net.IDN.toASCII(host, java.net.IDN.USE_STD3_ASCII_RULES);
            return ascii.matches("(?i)^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
                + "(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$");
        } catch (Exception e) {
            return false;
        }
    }

    private Mono<Void> sendWaitlistConfirmation(String normalizedEmail, String token, String baseUrl) {
        if (token == null || token.isBlank()) {
            return Mono.empty();
        }
        var root = baseUrl == null ? "" : baseUrl.trim();
        var link = (root.isEmpty() ? "" : root)
            + "/apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/waitlist/confirm"
            + "?email=" + java.net.URLEncoder.encode(normalizedEmail, java.nio.charset.StandardCharsets.UTF_8)
            + "&token=" + java.net.URLEncoder.encode(token, java.nio.charset.StandardCharsets.UTF_8);
        var html = "<div style='max-width:560px;margin:0 auto;padding:24px;font-family:sans-serif;color:#3b3450'>"
            + "<h2>晚安计划 · 候补通知确认</h2>"
            + "<p>你已登记下一轮报名开放通知。请点击下面链接确认邮箱所有权，未确认的邮箱不会进入通知名单：</p>"
            + "<p><a href='" + link + "' style='display:inline-block;padding:10px 18px;background:#6d4f96;color:#fff;border-radius:8px;text-decoration:none'>确认订阅</a></p>"
            + "<p style='font-size:12px;color:#9a8fae'>链接 7 天内有效；若非本人操作，忽略本邮件即可。</p></div>";
        return receiptMailService.sendRaw(normalizedEmail, null,
            "晚安计划 · 请确认候补通知订阅", html)
            .then()
            .onErrorResume(error -> {
                // 确认信非关键路径：发信失败不回滚登记，管理员仍可在后台手动删除未确认条目
                log.warn("候补确认邮件发送失败: {}", error.toString());
                return Mono.empty();
            });
    }

    /** 校验并一次性消费候补图形验证码：绑发码 IP、过期即删，原子移除成功才算通过。 */
    private boolean consumeWaitlistCaptcha(String token, String answer, String ip) {
        if (token == null || token.isBlank() || answer == null || answer.length() != 4) {
            return false;
        }
        var entry = WAITLIST_CAPTCHAS.get(token);
        if (entry == null) {
            return false;
        }
        if (entry.expiresAt() < System.currentTimeMillis()) {
            WAITLIST_CAPTCHAS.remove(token, entry);
            return false;
        }
        if (!entry.ip().equals(ip)) {
            return false;
        }
        if (!MessageDigest.isEqual(entry.code().getBytes(java.nio.charset.StandardCharsets.UTF_8),
            answer.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            int fails = WAITLIST_CAPTCHA_FAILS.merge(token, 1, Integer::sum);
            if (fails >= WAITLIST_CAPTCHA_MAX_FAILS) {
                WAITLIST_CAPTCHA_FAILS.remove(token);
                WAITLIST_CAPTCHAS.remove(token, entry);
            }
            return false;
        }
        WAITLIST_CAPTCHA_FAILS.remove(token);
        return WAITLIST_CAPTCHAS.remove(token, entry);
    }

    /** 候补图形验证码：栅格化为 PNG（随机字体/旋转/噪线），不再是可按路径指纹反推的矢量笔画。 */
    /** HALO-213：字体枚举只做一次并缓存，避免每次取码 getAllFonts 放大 CPU。 */
    private static volatile java.awt.Font[] CAPTCHA_FONTS;

    private static java.awt.Font[] captchaFonts() {
        var cached = CAPTCHA_FONTS;
        if (cached != null) {
            return cached;
        }
        synchronized (GoodnightPublicEndpoint.class) {
            if (CAPTCHA_FONTS == null) {
                var fonts = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getAllFonts();
                CAPTCHA_FONTS = fonts == null ? new java.awt.Font[0] : fonts.clone();
            }
            return CAPTCHA_FONTS;
        }
    }

    private static String captchaPng(String code) throws Exception {
        var image = new java.awt.image.BufferedImage(112, 40,
            java.awt.image.BufferedImage.TYPE_INT_RGB);
            var g = image.createGraphics();
            try {
            g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING,
                java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(new java.awt.Color(0xfaf7fd));
            g.fillRect(0, 0, 112, 40);
            for (int i = 0; i < 7; i++) {
                g.setColor(new java.awt.Color(200 + CAPTCHA_RANDOM.nextInt(30),
                    170 + CAPTCHA_RANDOM.nextInt(40), 200 + CAPTCHA_RANDOM.nextInt(30)));
                g.drawLine(CAPTCHA_RANDOM.nextInt(112), CAPTCHA_RANDOM.nextInt(40),
                    CAPTCHA_RANDOM.nextInt(112), CAPTCHA_RANDOM.nextInt(40));
            }
            // 无字体容器中 AWT 逻辑字体可能缺字形：优先挑一个能完整渲染验证码字符的物理字体，
            // 避免豆腐块；全都没有时明确报错由上层返回 503，而不是返回空图（HALO-213）
            var fonts = captchaFonts();
            if (fonts == null || fonts.length == 0) {
                throw new IllegalStateException("容器缺少可用 AWT 字体，无法生成验证码");
            }
            java.awt.Font chosen = null;
            for (var candidate : fonts) {
                var bold = candidate.deriveFont(java.awt.Font.BOLD, 22f);
                if (bold.canDisplayUpTo(code) == -1) {
                    chosen = bold;
                    break;
                }
            }
            if (chosen == null) {
                throw new IllegalStateException("容器字体缺少验证码所需字形，无法生成验证码");
            }
            g.setFont(chosen);
            for (int i = 0; i < code.length(); i++) {
                var backup = g.getTransform();
                double angle = (CAPTCHA_RANDOM.nextInt(31) - 15) / 100.0;
                g.translate(10 + i * 25 + CAPTCHA_RANDOM.nextInt(4), 29 + CAPTCHA_RANDOM.nextInt(3));
                g.rotate(angle);
                g.setColor(new java.awt.Color(70 + CAPTCHA_RANDOM.nextInt(30),
                    50 + CAPTCHA_RANDOM.nextInt(30), 100 + CAPTCHA_RANDOM.nextInt(30)));
                g.drawString(String.valueOf(code.charAt(i)), 0, 0);
                g.setTransform(backup);
            }
            for (int i = 0; i < 60; i++) {
                g.setColor(new java.awt.Color(120 + CAPTCHA_RANDOM.nextInt(80),
                    100 + CAPTCHA_RANDOM.nextInt(80), 140 + CAPTCHA_RANDOM.nextInt(80)));
                g.fillRect(CAPTCHA_RANDOM.nextInt(112), CAPTCHA_RANDOM.nextInt(40), 1, 1);
            }
            } finally {
                // 异常路径也必须释放 AWT 原生绘图资源（HALO-213）
                g.dispose();
            }
            var out = new java.io.ByteArrayOutputStream();
            if (!javax.imageio.ImageIO.write(image, "png", out)) {
                throw new IllegalStateException("PNG 编码器不可用");
            }
            return "data:image/png;base64," + Base64.getEncoder().encodeToString(out.toByteArray());
    }

    /**
     * 名额校验：两种模式互斥，与后台「名额模式（两种方式只能选一个）」一致。
     * <ul>
     *   <li>perSchool：只查所选校墙（单独配置优先、回落 perSchoolQuota），总名额失效；</li>
     *   <li>total：只查 totalQuota / totalUsed，满了用 quotaFullMessage。</li>
     * </ul>
     */
    private Mono<Void> ensureQuotaAvailable(SignupRequest body) {
        // 提交提速：名额判断走服务端 countBy 计数，不再把全量 Signup 拉到内存。
        return setting.get().flatMap(cfg -> {
            if (!isPerSchool(cfg)) {
                int totalQuota = cfg.getTotalQuota();
                if (totalQuota <= 0) return Mono.empty();
                return client.countBy(Signup.class, null).flatMap(n -> n >= totalQuota
                    ? Mono.<Void>error(new QuotaFullException(notBlank(
                        cfg.getQuotaFullMessage(), "本次晚安计划报名名额已满，感谢你的热情支持！")))
                    : Mono.empty());
            }
            if (body.school() == null) return Mono.empty();
            int quota = cfg.getPerSchoolQuota();
            var overrides = cfg.getSchoolQuotas();
            if (overrides != null && overrides.containsKey(body.school())) {
                var specific = overrides.get(body.school());
                quota = specific == null ? 0 : specific;
            }
            if (quota <= 0) return Mono.empty();
            final int limit = quota;
            return countBy("spec.school", body.school()).flatMap(n -> n >= limit
                ? Mono.<Void>error(new QuotaFullException(notBlank(
                    cfg.getSchoolQuotaFullMessage(),
                    "你所在学校的报名名额已满，请联系你学校的校墙申请增加名额。")))
                : Mono.empty());
        });
    }

    private static Signup toEntity(SignupRequest body, String ip, String province, String city) {
        var signup = new Signup();
        var metadata = new Metadata();
        metadata.setName(UUID.randomUUID().toString());
        metadata.setCreationTimestamp(Instant.now());
        signup.setMetadata(metadata);
        var spec = new Signup.SignupSpec();
        spec.setEmail(normalizeEmail(body.email()));
        spec.setNickname(body.nickname());
        spec.setSchool(body.school());
        spec.setWall(body.wall());
        spec.setWish(body.wish());
        spec.setStatus("PENDING");
        spec.setIp(ip);
        spec.setProvince(province);
        spec.setCity(city);
        spec.setDeviceId(body.deviceId());
        // 明示同意才允许进入交换卡池；未传/历史缺省一律记 false（HALO-236/138）
        spec.setExchangeSelected(Boolean.TRUE.equals(body.exchangeSelected()));
        signup.setSpec(spec);
        return signup;
    }

    /**
     * IP 限流包裹。限流拒绝必须在这里就直接产出 429 响应：
     * 若转成异常往外抛，它会落在各端点 onErrorResume 的外层而无法被捕获，最终冒泡成 500，
     * 前端只能显示兜底的「发送失败」，用户误以为邮件系统坏了（实际只是点太快）。
     */
    /** 记住每个限流器的最近访问时间，超过上限时清理，避免大量伪造 IP 把惰性注册表撑爆。 */
    private static final int MAX_RATE_LIMITERS = 2000;
    private final java.util.Map<String, Long> limiterSeen = new java.util.concurrent.ConcurrentHashMap<>();

    private void pruneRateLimiters(String current) {
        long now = System.currentTimeMillis();
        limiterSeen.put(current, now);
        if (limiterSeen.size() <= MAX_RATE_LIMITERS) return;
        long cutoff = now - 10 * 60_000L;
        limiterSeen.entrySet().removeIf(entry -> {
            if (entry.getValue() < cutoff && !current.equals(entry.getKey())) {
                rateLimiterRegistry.remove(entry.getKey());
                return true;
            }
            return false;
        });
        if (limiterSeen.size() > MAX_RATE_LIMITERS) {
            for (var key : new java.util.ArrayList<>(limiterSeen.keySet())) {
                if (!current.equals(key)) {
                    rateLimiterRegistry.remove(key);
                    limiterSeen.remove(key);
                }
            }
        }
    }

    private Mono<ServerResponse> withRateLimit(ServerRequest request, Mono<ServerResponse> source) {
        var name = "goodnight-ip-" + clientIp(request);
        pruneRateLimiters(name);
        RateLimiter limiter = rateLimiterRegistry.rateLimiter(name, RATE_CONFIG);
        return source.transformDeferred(RateLimiterOperator.of(limiter))
            .onErrorResume(io.github.resilience4j.ratelimiter.RequestNotPermitted.class,
                e -> ServerResponse.status(429).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorResponse("操作过于频繁，请稍后再试")));
    }

    /** 取客户端 IP（直连 socket 地址；可信代理读 XFF 右值）。 */
    private static String clientIp(ServerRequest request) {
        return ClientIpUtils.of(request);
    }

    /** 邮箱归一：去空白 + 转小写。落库、查重、验证码三处统一走这里。 */
    static String normalizeEmail(String value) {
        return value == null ? "" : value.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private static boolean isEmail(String value) {
        return value != null && EMAIL_PATTERN.matcher(value.trim()).matches();
    }

    private static String notBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    /** 页面里即使有 {email} 也只显示遮罩形式，避免页面源码泄露完整邮箱。 */
    private static String maskEmail(String email) {
        var value = nz(email);
        var at = value.indexOf('@');
        if (at <= 0) return value.isEmpty() ? "" : value.charAt(0) + "***";
        var name = value.substring(0, at);
        var head = name.length() <= 2 ? name : name.substring(0, 2);
        return head + "***" + value.substring(at);
    }

    /** 退订确认页：令牌校验通过后渲染「确认 → 二次提醒 → 完成」的前端页面。 */
    private Mono<ServerResponse> unsubscribePage(ServerRequest request) {
        var key = nz(request.queryParam("k").orElse(""));
        var email = nz(request.queryParam("email").orElse(""));
        var token = nz(request.queryParam("token").orElse(""));
        // 新链接只带加密标识，不把邮箱放进 URL；旧链接继续兼容。
        if (!key.isBlank()) {
            return unsubscribeService.resolveEmail(key).flatMap(resolved -> {
                if (resolved.isBlank()) {
                    return ServerResponse.ok().contentType(MediaType.TEXT_HTML)
                        .bodyValue(errorPage("退订链接无效", "链接已失效，请从最新一封邮件的底部重新打开。"));
                }
                return signupExists(resolved).flatMap(exists -> {
                    if (!exists) {
                        // 后台已删除该邮箱的报名：旧邮件里的退订入口不再可用，且不写退订记录
                        return ServerResponse.ok().contentType(MediaType.TEXT_HTML)
                            .bodyValue(errorPage("退订链接已失效",
                                "该邮箱的报名记录已被删除，无需再退订。"));
                    }
                    var payload = "{\"k\":" + jsonString(key) + "}";
                    return setting.get()
                        .flatMap(cfg -> unsubscribeService.isUnsubscribed(resolved)
                            .map(already -> already
                                ? unsubscribeDoneHtml(cfg, resolved)
                                : unsubscribeHtml(cfg, resolved, payload))
                            .onErrorResume(error -> Mono.just(errorPage("退订服务暂不可用",
                                "暂时无法确认退订状态，请稍后重试。"))))
                        .defaultIfEmpty(errorPage("退订页面暂不可用", "请稍后重试。"))
                        .flatMap(html -> ServerResponse.ok().contentType(MediaType.TEXT_HTML).bodyValue(html));
                });
            });
        }
        return unsubscribeService.verify(email, token)
            .flatMap(ok -> {
                if (!Boolean.TRUE.equals(ok)) {
                    return ServerResponse.ok().contentType(MediaType.TEXT_HTML)
                        .bodyValue(errorPage("退订链接无效", "链接已失效或邮箱不匹配，请从邮件底部的退订入口重新打开。"));
                }
                return signupExists(email).flatMap(exists -> {
                    if (!exists) {
                        return ServerResponse.ok().contentType(MediaType.TEXT_HTML)
                            .bodyValue(errorPage("退订链接已失效",
                                "该邮箱的报名记录已被删除，无需再退订。"));
                    }
                    var payload = "{\"email\":" + jsonString(email) + ",\"token\":" + jsonString(token) + "}";
                    return setting.get()
                        .flatMap(cfg -> unsubscribeService.isUnsubscribed(email)
                            .map(already -> already
                                ? unsubscribeDoneHtml(cfg, email)
                                : unsubscribeHtml(cfg, email, payload))
                            .onErrorResume(error -> Mono.just(errorPage("退订服务暂不可用",
                                "暂时无法确认退订状态，请稍后重试。"))))
                        .defaultIfEmpty(errorPage("退订页面暂不可用", "请稍后重试。"))
                        .flatMap(html -> ServerResponse.ok().contentType(MediaType.TEXT_HTML).bodyValue(html));
                });
            });
    }

    /** 退订提交：再次校验令牌，通过后落库。 */
    private Mono<ServerResponse> confirmUnsubscribe(ServerRequest request) {
        return request.bodyToMono(java.util.Map.class)
            .defaultIfEmpty(java.util.Map.of())
            .flatMap(body -> {
                var key = nz(String.valueOf(body.getOrDefault("k", "")));
                var email = nz(String.valueOf(body.getOrDefault("email", "")));
                var token = nz(String.valueOf(body.getOrDefault("token", "")));
                var resolved = key.isBlank()
                    ? unsubscribeService.verify(email, token).flatMap(ok -> Mono.just(Boolean.TRUE.equals(ok) ? email : ""))
                    : unsubscribeService.resolveEmail(key);
                return resolved.flatMap(target -> {
                    if (target.isBlank()) {
                        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(new ErrorResponse("退订链接无效，请重新打开邮件底部的退订入口"));
                    }
                    return signupExists(target).flatMap(exists -> {
                        if (!exists) {
                            // 报名已被后台删除：旧邮件里的退订按钮不再允许操作，也不落退订记录
                            return ServerResponse.status(400).contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(new ErrorResponse("该邮箱的报名记录已被删除，无需退订"));
                        }
                        return unsubscribeService.unsubscribe(target, "mail")
                            .flatMap(done -> Boolean.TRUE.equals(done)
                                ? ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                                    .bodyValue(new OkView(true, "退订成功"))
                                : ServerResponse.status(500).contentType(MediaType.APPLICATION_JSON)
                                    .bodyValue(new ErrorResponse("退订失败，请稍后重试")));
                    });
                });
            })
            .onErrorResume(error -> ServerResponse.status(500).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse("退订失败，请稍后重试")));
    }

    /** 拼出退订确认页 HTML：文案全部来自后台设置，二次提醒在前端两步切换。 */
    private String unsubscribeHtml(GoodnightSetting.BasicConfig cfg, String email, String payload) {
        var title = notBlank(cfg.getUnsubscribePageTitle(), "确认退订晚安计划");
        var bodyHtml = notBlank(cfg.getUnsubscribePageBody(),
            "<p>你正在退订晚安计划邮件。</p>")
            .replace("{email}", escapeHtml(maskEmail(email)));
        var confirmText = notBlank(cfg.getUnsubscribeConfirmButton(), "确认退订");
        var cancelText = notBlank(cfg.getUnsubscribeCancelButton(), "先不退订");
        var warnTitle = notBlank(cfg.getUnsubscribeWarnTitle(), "再确认一次");
        var warnBody = notBlank(cfg.getUnsubscribeWarnBody(),
            "<p>退订后你将不再收到晚安计划的任何邮件。</p>");
        var finalText = notBlank(cfg.getUnsubscribeFinalButton(), "我确定，退订");
        var doneTitle = notBlank(cfg.getUnsubscribeDoneTitle(), "已退订");
        var doneBody = notBlank(cfg.getUnsubscribeDoneBody(), "<p>愿你今晚依然好眠。</p>");
        var api = "/apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/unsubscribe";
        return """
<!DOCTYPE html>
<html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="color-scheme" content="light only">
<title>%s</title>
<style>
*{box-sizing:border-box}
body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;
 background:#1b1c30;color:#f0e8d8;font-family:-apple-system,BlinkMacSystemFont,'PingFang SC','Microsoft YaHei',sans-serif;padding:20px}
.card{width:100%%;max-width:420px;background:#2a2b44;border:1px solid rgba(245,240,230,.16);
 border-radius:16px;padding:32px 26px;text-align:center;box-shadow:0 20px 50px -30px rgba(0,0,0,.7)}
h1{font-size:21px;margin:0 0 18px;color:#f4dfae;font-weight:600}
.desc{font-size:14px;line-height:1.9;color:#ded6c6;text-align:left;margin:0 0 24px}
.desc b{color:#f4dfae}
.row{display:flex;gap:10px;justify-content:center;flex-wrap:wrap}
button{font:inherit;font-size:14px;padding:10px 20px;border-radius:8px;cursor:pointer;border:1px solid transparent}
.primary{background:#f4dfae;color:#2a2b44;font-weight:600}
.ghost{background:transparent;color:#ded6c6;border-color:rgba(245,240,230,.35)}
.hidden{display:none}
.tip{font-size:12px;color:#a89f8f;margin-top:20px}
</style></head><body>
<div class="card">
  <h1 id="ttl">%s</h1>
  <div class="desc" id="desc">%s</div>
  <div class="row" id="step1">
    <button class="ghost" onclick="location.href='/'">%s</button>
    <button class="primary" onclick="showWarn()">%s</button>
  </div>
  <div class="row hidden" id="step2">
    <button class="ghost" onclick="location.href='/'">%s</button>
    <button class="primary" onclick="doUnsubscribe()">%s</button>
  </div>
  <div class="tip" id="tip">全国高校自媒体联盟 · 晚安计划</div>
</div>
<script>
var warnTitle=%s, warnBody=%s, doneTitle=%s, doneBody=%s;
var payload=%s, api=%s;
function esc(s){return String(s).replace(/[&<>]/g,function(c){return {'&':'&amp;','<':'&lt;','>':'&gt;'}[c]});}
function showWarn(){
 document.getElementById('ttl').textContent=warnTitle;
 document.getElementById('desc').innerHTML=warnBody;
 document.getElementById('step1').className='row hidden';
 document.getElementById('step2').className='row';
}
function doUnsubscribe(){
 var btn=document.getElementById('step2').querySelector('.primary');
 btn.disabled=true; btn.textContent='处理中…';
 fetch(api,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(payload)})
  .then(function(r){return r.json()})
  .then(function(d){
    if(d&&d.ok===true){
      document.getElementById('ttl').textContent=doneTitle;
      document.getElementById('desc').innerHTML=doneBody;
      document.getElementById('step2').className='row hidden';
    }else{
      btn.disabled=false; btn.textContent=%s;
      document.getElementById('tip').textContent=(d&&d.message)?d.message:'退订失败，请稍后重试';
    }
  }).catch(function(){btn.disabled=false; btn.textContent=%s; document.getElementById('tip').textContent='网络异常，请稍后重试';});
}
</script>
</body></html>
""".formatted(
            escapeHtml(title), escapeHtml(title), bodyHtml, escapeHtml(cancelText),
            escapeHtml(confirmText), escapeHtml(cancelText), escapeHtml(finalText),
            jsonString(warnTitle), jsonString(warnBody), jsonString(doneTitle),
            jsonString(doneBody), payload, jsonString(api),
            jsonString(confirmText), jsonString(finalText));
    }

    /**
     * 已退订状态页：同一邮箱重复打开旧邮件里的退订链接（或刚确认退订后刷新）时，
     * 直接显示「已退订」，不再反复要求二次确认，避免误以为退订没有生效。
     */
    private String unsubscribeDoneHtml(GoodnightSetting.BasicConfig cfg, String email) {
        var doneTitle = notBlank(cfg.getUnsubscribeDoneTitle(), "已退订");
        var doneBody = notBlank(cfg.getUnsubscribeDoneBody(), "<p>愿你今晚依然好眠。</p>")
            .replace("{email}", escapeHtml(maskEmail(email)));
        return """
<!DOCTYPE html>
<html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="color-scheme" content="light only">
<title>%s</title>
<style>
*{box-sizing:border-box}
body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;
 background:#1b1c30;color:#f0e8d8;font-family:-apple-system,BlinkMacSystemFont,'PingFang SC','Microsoft YaHei',sans-serif;padding:20px}
.card{width:100%%;max-width:420px;background:#2a2b44;border:1px solid rgba(245,240,230,.16);
 border-radius:16px;padding:32px 26px;text-align:center;box-shadow:0 20px 50px -30px rgba(0,0,0,.7)}
h1{font-size:21px;margin:0 0 18px;color:#f4dfae;font-weight:600}
.desc{font-size:14px;line-height:1.9;color:#ded6c6;text-align:left;margin:0 0 24px}
.back{display:inline-block;font-size:14px;padding:10px 20px;border-radius:8px;text-decoration:none;
 background:#f4dfae;color:#2a2b44;font-weight:600}
.tip{font-size:12px;color:#a89f8f;margin-top:20px}
</style></head><body>
<div class="card">
  <h1>%s</h1>
  <div class="desc">%s</div>
  <a class="back" href="/">返回晚安计划首页</a>
  <div class="tip">全国高校自媒体联盟 · 晚安计划</div>
</div>
</body></html>
""".formatted(escapeHtml(doneTitle), escapeHtml(doneTitle), doneBody);
    }

    private static Mono<ServerResponse> htmlResponse(String title, String message) {
        return ServerResponse.ok().contentType(MediaType.TEXT_HTML)
            .bodyValue(errorPage(title, message));
    }

    private static String errorPage(String title, String message) {
        return """
<!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>%s</title><style>
body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#1b1c30;color:#f0e8d8;font-family:sans-serif;padding:20px}
.card{max-width:420px;background:#2a2b44;border-radius:16px;padding:32px;text-align:center}
h1{font-size:20px;color:#f4dfae}p{line-height:1.9;color:#ded6c6}
</style></head><body><div class="card"><h1>%s</h1><p>%s</p></div></body></html>
""".formatted(escapeHtml(title), escapeHtml(title), escapeHtml(message));
    }

    private static String jsonString(String value) {
        var v = value == null ? "" : value;
        var sb = new StringBuilder("\"");
        for (int i = 0; i < v.length(); i++) {
            var c = v.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c == '<' || c == '>' || c == '\u2028' || c == '\u2029') {
                        // 防止 </script> 或行分隔符截断内联脚本块
                        sb.append(String.format("\\u%04x", (int) c));
                    } else if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private static String escapeHtml(String value) {
        var v = value == null ? "" : value;
        return v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&#39;");
    }

    public record ConfigView(boolean signupOpen, List<String> allowedSchools,
                             String notAllowedMessage,
                             int totalQuota, int totalUsed,
                             int perSchoolQuota, Map<String, Integer> perSchoolUsed,
                             Map<String, String> texts,
                             String quotaMode, Map<String, Integer> schoolQuotas,
                             String quotaFullMessage, String schoolQuotaFullMessage,
                             String signupStartAt, String signupEndAt, String signupWindowMessage,
                             String signupState, int marqueeDuration) {}
    public record EmailRequest(String email, String school, String wall) {}
    /** 查询本人寄语返回：wish=本人寄语，editable=报名窗口是否仍开放（决定能否改）。 */
    public record WishView(String wish, boolean editable) {}

    /** 邮箱报名状态：刻意只回布尔，避免公开接口泄露报名者信息。 */
    public record EmailCheckView(boolean registered) {}

    /** 已报名邮箱域名：只有域名，不含任何具体邮箱。 */
    public record EmailDomainsView(java.util.List<String> domains) {}
    /** 修改本人寄语请求：凭一次性验证码确认归属。 */
    public record WishUpdateRequest(String email, String code, String wish) {}
    public record SignupRequest(String email, String code, String nickname,
                                String school, String wall, String wish, String deviceId,
                                Boolean exchangeSelected) {}
    public record OkView(boolean ok, String message, int rank, int total) {
        /** 兼容发送验证码 / 退订等不需要名次的返回 */
        public OkView(boolean ok, String message) {
            this(ok, message, 0, 0);
        }
    }
    public record ErrorResponse(String message) {}
    public record CaptchaView(String token, String svg) {}
    public record WaitlistRequest(String email, String emailConfirm, String captcha, String captchaToken) {}

    /** 限流专用异常：转换成 429，不再让 Halo 报通用 500。 */
    static class TooManyRequestsException extends RuntimeException {
        TooManyRequestsException(String message) { super(message); }
    }

    static class SchoolNotAllowedException extends RuntimeException {
        SchoolNotAllowedException(String message) { super(message); }
    }
    static class QuotaFullException extends RuntimeException {
        QuotaFullException(String message) { super(message); }
    }
    static class DeviceDuplicateException extends RuntimeException {
        DeviceDuplicateException(String message) { super(message); }
    }
    static class SignupClosedException extends RuntimeException {
        SignupClosedException() { super("报名暂未开放，请稍后再来"); }
        SignupClosedException(String message) { super(message); }
    }
}
