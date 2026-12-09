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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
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

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        var tag = "api.plugin.halo.run/v1alpha1/GoodnightPublic";
        return route()
            .GET("/plugins/PluginGoodnight/config", this::getConfig,
                builder -> builder.operationId("GetGoodnightConfig")
                    .description("报名开关、参与校墙白名单与提示文案（公开）")
                    .tag(tag))
            .POST("/plugins/PluginGoodnight/send-code", this::sendCode,
                builder -> builder.operationId("SendGoodnightCode")
                    .description("发送报名邮箱验证码（公开）")
                    .tag(tag))
            .POST("/plugins/PluginGoodnight/signups", this::createSignup,
                builder -> builder.operationId("CreateGoodnightSignup")
                    .description("提交晚安计划报名（公开）")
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

    /** 公开配置：下发白名单、开关与名额余量，不含任何隐私信息（不回显报名者邮箱/设备）。 */
    private Mono<ServerResponse> getConfig(ServerRequest request) {
        return Mono.zip(setting.get(),
                client.listAll(Signup.class, null, null).collectList())
            .map(tuple -> {
                var cfg = tuple.getT1();
                var signups = tuple.getT2();
                var allowed = cfg.getAllowedSchools() == null
                    ? List.<String>of() : cfg.getAllowedSchools();
                var totalUsed = signups.size();
                var perSchoolUsed = new java.util.HashMap<String, Integer>();
                for (var s : signups) {
                    if (s.getSpec() != null && s.getSpec().getSchool() != null) {
                        perSchoolUsed.merge(s.getSpec().getSchool(), 1, Integer::sum);
                    }
                }
                var windowError = signupWindowError(cfg);
                return new ConfigView(cfg.isSignupOpen() && windowError == null, allowed, notBlank(
                        cfg.getNotAllowedMessage(),
                        "您在的学校未参与，请联系您学校的校墙加入！"),
                    cfg.getTotalQuota(), totalUsed, cfg.getPerSchoolQuota(), perSchoolUsed,
                    GoodnightTexts.merge(cfg.getTexts()),
                    isPerSchool(cfg) ? "perSchool" : "total",
                    cfg.getSchoolQuotas() == null ? Map.<String, Integer>of() : cfg.getSchoolQuotas(),
                    notBlank(cfg.getQuotaFullMessage(), "本次晚安计划报名名额已满，感谢你的热情支持！"),
                    notBlank(cfg.getSchoolQuotaFullMessage(),
                        "你所在学校的报名名额已满，请联系你学校的校墙申请增加名额。"),
                    nz(cfg.getSignupStartAt()), nz(cfg.getSignupEndAt()),
                    windowError == null ? "" : windowError,
                    signupState(cfg));
            })
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(view))
            .onErrorResume(error -> ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ConfigView(true, List.of(),
                    "您在的学校未参与，请联系您学校的校墙加入！", 0, 0, 0, Map.of(),
                    GoodnightTexts.defaults(), "total", Map.of(),
                    "本次晚安计划报名名额已满，感谢你的热情支持！",
                    "你所在学校的报名名额已满，请联系你学校的校墙申请增加名额。",
                    "", "", "", "open")));
    }

    private Mono<ServerResponse> sendCode(ServerRequest request) {
        return withRateLimit(request, request.bodyToMono(EmailRequest.class)
            .flatMap(body -> {
                var email = body.email() == null ? "" : body.email().trim();
                if (!isEmail(email)) {
                    return Mono.error(new IllegalArgumentException("请填写正确的邮箱地址"));
                }
                var school = body.school() == null ? "" : body.school().trim();
                // 前置校验收制在发码之前：名额满/学校未参与时直接拦截，不发送验证码邮件，减轻邮件负担
                var probe = new SignupRequest(email, null, null, school, null, null, null);
                return ensureSignupOpen(probe)
                    .then(ensureSchoolAllowed(probe, request))
                    .then(ensureQuotaAvailable(probe))
                    .then(Mono.defer(() -> codeService.sendCode(email, school)));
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
                .bodyValue(new ErrorResponse(e.getMessage()))));
    }

    private Mono<ServerResponse> createSignup(ServerRequest request) {
        return withRateLimit(request, request.bodyToMono(SignupRequest.class)
            .flatMap(this::ensureSignupOpen)
            .flatMap(this::validateFields)
            .flatMap(body -> ensureSchoolAllowed(body, request))
            .flatMap(body -> ensureNotDuplicate(body).thenReturn(body))
            .flatMap(body -> ensureDeviceAllowed(body).thenReturn(body))
            .flatMap(body -> ensureQuotaAvailable(body).thenReturn(body))
            .flatMap(this::verifyCode)
            .flatMap(body -> {
                var ip = clientIp(request);
                // locate 返回 Mono<Location>，必须用 flatMap 订阅内层 create；
                // 用 map 只会把 Mono<Signup> 当成值返回，外层提前成功但报名从未落库。
                return ipLocationService.locate(ip)
                    .flatMap(loc -> client.create(toEntity(body, ip, loc.province(), loc.city())));
            })
            .flatMap(signup -> client.listAll(Signup.class, null, null)
                .collectList()
                .map(all -> new OkView(true, "报名成功", rankOf(all, signup), all.size())))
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
            }));
    }

    /** 校墙白名单准入：名单为空表示不限制；非空时学校全称必须精确命中。 */
    private Mono<SignupRequest> ensureSchoolAllowed(SignupRequest body, ServerRequest request) {
        return setting.get().flatMap(cfg -> {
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
        return Mono.just(new SignupRequest(email, body.code(), nickname, school, wall, wish, deviceId));
    }

    /** 验证码校验放在最后：前面准入都通过才消费验证码，用户体验更好。 */
    private Mono<SignupRequest> verifyCode(SignupRequest body) {
        if (!codeService.verify(body.email(), body.code() == null ? "" : body.code())) {
            return Mono.error(new IllegalArgumentException("验证码错误或已过期，请重新获取"));
        }
        return Mono.just(body);
    }

    /** 同一邮箱只允许报名一次（大小写归一，与验证码/落库口径一致）。 */
    private Mono<Void> ensureNotDuplicate(SignupRequest body) {
        var options = ListOptions.builder()
            .andQuery(equal("spec.email", normalizeEmail(body.email())))
            .build();
        return client.listAll(Signup.class, options, null)
            .collectList()
            .flatMap(existing -> existing.isEmpty()
                ? Mono.empty()
                : Mono.error(new IllegalArgumentException("该邮箱已报名，请勿重复提交")));
    }

    /** 同一设备去重：开关开启时，deviceId 已存在即拒绝。 */
    private Mono<Void> ensureDeviceAllowed(SignupRequest body) {
        return setting.get().flatMap(cfg -> {
            if (!cfg.isDeviceDedupe() || StringUtils.isBlank(body.deviceId())) {
                return Mono.empty();
            }
            var options = ListOptions.builder()
                .andQuery(equal("spec.deviceId", body.deviceId()))
                .build();
            return client.listAll(Signup.class, options, null)
                .collectList()
                .flatMap(existing -> existing.isEmpty()
                    ? Mono.<Void>empty()
                    : Mono.error(new DeviceDuplicateException(notBlank(
                        cfg.getDeviceDuplicateMessage(), "该设备已报名，请勿重复提交！"))));
        });
    }

    /** 名额模式：perSchool=按各校名额（总名额失效）；其余按总名额。 */
    private static boolean isPerSchool(GoodnightSetting.BasicConfig cfg) {
        return "perSchool".equalsIgnoreCase(cfg.getQuotaMode());
    }

    /**
     * 名额校验：两种模式互斥。
     * <ul>
     *   <li>total：只校验总名额，超限用 quotaFullMessage；</li>
     *   <li>perSchool：只校验该校名额（单独配置优先、回落全局每校名额），
     *       超限用 schoolQuotaFullMessage（引导联系校墙/申请加名额）。</li>
     * </ul>
     */
    private Mono<Void> ensureQuotaAvailable(SignupRequest body) {
        return setting.get().flatMap(cfg -> {
            final boolean perSchool = isPerSchool(cfg);
            final String school = body.school();
            final int limit;
            if (perSchool) {
                int quota = cfg.getPerSchoolQuota();
                var overrides = cfg.getSchoolQuotas();
                if (school != null && overrides != null && overrides.containsKey(school)) {
                    var specific = overrides.get(school);
                    quota = specific == null ? 0 : specific;
                }
                limit = quota;
            } else {
                limit = cfg.getTotalQuota();
            }
            if (limit <= 0) {
                return Mono.empty(); // 不限
            }
            return client.listAll(Signup.class, null, null).collectList().flatMap(all -> {
                long used;
                if (perSchool && school != null) {
                    used = all.stream()
                        .filter(s -> s.getSpec() != null && school.equals(s.getSpec().getSchool()))
                        .count();
                } else if (!perSchool) {
                    used = all.size();
                } else {
                    return Mono.empty();
                }
                if (used >= limit) {
                    String msg = perSchool
                        ? notBlank(cfg.getSchoolQuotaFullMessage(),
                            "你所在学校的报名名额已满，请联系你学校的校墙申请增加名额。")
                        : notBlank(cfg.getQuotaFullMessage(),
                            "本次晚安计划报名名额已满，感谢你的热情支持！");
                    return Mono.<Void>error(new QuotaFullException(msg));
                }
                return Mono.empty();
            });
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
        signup.setSpec(spec);
        return signup;
    }

    private <T> Mono<T> withRateLimit(ServerRequest request, Mono<T> source) {
        var name = "goodnight-ip-" + clientIp(request);
        RateLimiter limiter = rateLimiterRegistry.rateLimiter(name, RATE_CONFIG);
        return source.transformDeferred(RateLimiterOperator.of(limiter))
            .onErrorResume(io.github.resilience4j.ratelimiter.RequestNotPermitted.class,
                e -> Mono.error(new IllegalArgumentException("操作过于频繁，请稍后再试")));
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

    /** 退订确认页：令牌校验通过后渲染「确认 → 二次提醒 → 完成」的前端页面。 */
    private Mono<ServerResponse> unsubscribePage(ServerRequest request) {
        var email = nz(request.queryParam("email").orElse(""));
        var token = nz(request.queryParam("token").orElse(""));
        return unsubscribeService.verify(email, token)
            .flatMap(ok -> {
                if (!Boolean.TRUE.equals(ok)) {
                    return ServerResponse.ok().contentType(MediaType.TEXT_HTML)
                        .bodyValue(errorPage("退订链接无效", "链接已失效或邮箱不匹配，请从邮件底部的退订入口重新打开。"));
                }
                return setting.get().map(cfg -> unsubscribeHtml(cfg, email, token))
                    .flatMap(html -> ServerResponse.ok().contentType(MediaType.TEXT_HTML).bodyValue(html));
            });
    }

    /** 退订提交：再次校验令牌，通过后落库。 */
    private Mono<ServerResponse> confirmUnsubscribe(ServerRequest request) {
        return request.bodyToMono(java.util.Map.class)
            .defaultIfEmpty(java.util.Map.of())
            .flatMap(body -> {
                var email = nz(String.valueOf(body.getOrDefault("email", "")));
                var token = nz(String.valueOf(body.getOrDefault("token", "")));
                return unsubscribeService.verify(email, token)
                    .flatMap(ok -> {
                        if (!Boolean.TRUE.equals(ok)) {
                            return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(new ErrorResponse("退订链接无效，请重新打开邮件底部的退订入口"));
                        }
                        return unsubscribeService.unsubscribe(email, "mail")
                            .flatMap(done -> Boolean.TRUE.equals(done)
                                ? ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                                    .bodyValue(new OkView(true, "退订成功"))
                                : ServerResponse.status(500).contentType(MediaType.APPLICATION_JSON)
                                    .bodyValue(new ErrorResponse("退订失败，请稍后重试")));
                    });
            })
            .onErrorResume(error -> ServerResponse.status(500).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse("退订失败，请稍后重试")));
    }

    /** 拼出退订确认页 HTML：文案全部来自后台设置，二次提醒在前端两步切换。 */
    private String unsubscribeHtml(GoodnightSetting.BasicConfig cfg, String email, String token) {
        var title = notBlank(cfg.getUnsubscribePageTitle(), "确认退订晚安计划");
        var bodyHtml = notBlank(cfg.getUnsubscribePageBody(),
            "<p>你正在退订 <b>{email}</b> 的晚安计划邮件。</p>")
            .replace("{email}", escapeHtml(email));
        var confirmText = notBlank(cfg.getUnsubscribeConfirmButton(), "确认退订");
        var cancelText = notBlank(cfg.getUnsubscribeCancelButton(), "先不退订");
        var warnTitle = notBlank(cfg.getUnsubscribeWarnTitle(), "再确认一次");
        var warnBody = notBlank(cfg.getUnsubscribeWarnBody(),
            "<p>退订后你将不再收到晚安计划的任何邮件。</p>");
        var finalText = notBlank(cfg.getUnsubscribeFinalButton(), "我确定，退订");
        var doneTitle = notBlank(cfg.getUnsubscribeDoneTitle(), "已退订");
        var doneBody = notBlank(cfg.getUnsubscribeDoneBody(), "<p>愿你今晚依然好眠。</p>");
        var payload = "{"
            + "\"email\":" + jsonString(email) + ","
            + "\"token\":" + jsonString(token)
            + "}";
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
    <button class="ghost" onclick="location.href='https://nucma.cn'">%s</button>
    <button class="primary" onclick="showWarn()">%s</button>
  </div>
  <div class="row hidden" id="step2">
    <button class="ghost" onclick="location.href='https://nucma.cn'">%s</button>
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
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    /** 报名名次：按创建时间升序数出「自己是第几个」。时间为空时退化为总数。 */
    private static int rankOf(List<Signup> all, Signup me) {
        var meTs = me.getMetadata() == null ? null : me.getMetadata().getCreationTimestamp();
        if (meTs == null) {
            return Math.max(1, all.size());
        }
        int rank = 0;
        for (var s : all) {
            var ts = s.getMetadata() == null ? null : s.getMetadata().getCreationTimestamp();
            if (ts != null && (ts.isBefore(meTs) || ts.equals(meTs))) {
                rank++;
            }
        }
        return Math.max(1, rank);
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
                             String signupState) {}
    public record EmailRequest(String email, String school) {}
    public record SignupRequest(String email, String code, String nickname,
                                String school, String wall, String wish, String deviceId) {}
    public record OkView(boolean ok, String message, int rank, int total) {
        /** 兼容发送验证码 / 退订等不需要名次的返回 */
        public OkView(boolean ok, String message) {
            this(ok, message, 0, 0);
        }
    }
    public record ErrorResponse(String message) {}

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
