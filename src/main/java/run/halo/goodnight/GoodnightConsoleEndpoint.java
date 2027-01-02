package run.halo.goodnight;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.ApiVersion;

/**
 * 发信台公开网关：独立于 Halo 后台的在线网页，输入授权码验证后进入。
 *
 * <p>端点：
 * <ul>
 *   <li>GET  /plugins/PluginGoodnight/console            → 发信台网页（HTML）</li>
 *   <li>POST /plugins/PluginGoodnight/console/login      → 校验授权码，返回会话 token</li>
 *   <li>GET  /plugins/PluginGoodnight/console/signups    → 报名列表（需 token）</li>
 *   <li>GET  /plugins/PluginGoodnight/console/stats      → 统计（需 token）</li>
 *   <li>GET  /plugins/PluginGoodnight/console/content    → 读取群发内容（需 token）</li>
 *   <li>PUT  /plugins/PluginGoodnight/console/content    → 保存群发内容（需 token）</li>
 *   <li>POST /plugins/PluginGoodnight/console/send       → 立即群发（需 token）</li>
 * </ul>
 * 会话 token 存内存，重启失效；授权码来自后台设置 consoleCode，留空则禁止登录。
 * 登录有按 IP 的失败计数与临时锁定（见 {@link LoginGuard}），防授权码暴力破解。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ApiVersion("api.plugin.halo.run/v1alpha1")
public class GoodnightConsoleEndpoint implements CustomEndpoint {

    private static final Duration TOKEN_TTL = Duration.ofHours(6);
    private static final String TOKEN_HEADER = "X-GN-Token";

    private final GoodnightSetting setting;
    private final GoodnightSettingStore settingStore;
    private final GoodnightSignupService signupService;
    private final GoodnightSendExecutor sendExecutor;
    private final ReactiveExtensionClient extensionClient;
    private final LoginGuard loginGuard;
    private final GoodnightCronGuard cronGuard;

    /** token -> 过期时间（静态保存，设置页改授权码时可一次性吊销全部旧会话）。 */
    private static final Map<String, Instant> SESSIONS = new ConcurrentHashMap<>();

    /** 吊销全部发信台会话（授权码变更时调用）。 */
    public static void revokeAllSessions() {
        SESSIONS.clear();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.plugin.halo.run/v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        var tag = "api.plugin.halo.run/v1alpha1/GoodnightConsole";
        return route()
            .GET("/plugins/PluginGoodnight/console", this::page,
                builder -> builder.operationId("GoodnightConsolePage")
                    .description("发信台网页").tag(tag))
            .POST("/plugins/PluginGoodnight/console/login", this::login,
                builder -> builder.operationId("GoodnightConsoleLogin")
                    .description("校验授权码进入发信台").tag(tag))
            .POST("/plugins/PluginGoodnight/console/logout", this::logout,
                builder -> builder.operationId("GoodnightConsoleLogout")
                    .description("退出登录并吊销当前会话 token").tag(tag))
            .GET("/plugins/PluginGoodnight/console/signups", this::signups,
                builder -> builder.operationId("GoodnightConsoleSignups")
                    .description("报名列表").tag(tag))
            .GET("/plugins/PluginGoodnight/console/stats", this::stats,
                builder -> builder.operationId("GoodnightConsoleStats")
                    .description("报名统计").tag(tag))
            .GET("/plugins/PluginGoodnight/console/content", this::getContent,
                builder -> builder.operationId("GoodnightConsoleGetContent")
                    .description("读取群发内容").tag(tag))
            .PUT("/plugins/PluginGoodnight/console/content", this::saveContent,
                builder -> builder.operationId("GoodnightConsoleSaveContent")
                    .description("保存群发内容").tag(tag))
            .POST("/plugins/PluginGoodnight/console/send", this::send,
                builder -> builder.operationId("GoodnightConsoleSend")
                    .description("立即群发").tag(tag))
            .GET("/plugins/PluginGoodnight/console/schedule", this::getSchedule,
                builder -> builder.operationId("GoodnightConsoleGetSchedule")
                    .description("读取定时发信设置").tag(tag))
            .PUT("/plugins/PluginGoodnight/console/schedule", this::saveSchedule,
                builder -> builder.operationId("GoodnightConsoleSaveSchedule")
                    .description("保存定时发信设置").tag(tag))
            .build();
    }

    /** 发信台网页：用插件自身的 classloader 读取 classpath 里的独立 HTML。 */
    private Mono<ServerResponse> page(ServerRequest request) {
        try (var in = GoodnightConsoleEndpoint.class.getClassLoader()
            .getResourceAsStream("console-page.html")) {
            if (in == null) {
                return ServerResponse.ok().contentType(MediaType.TEXT_HTML)
                    .bodyValue("<h1>发信台页面缺失，请重新安装插件。</h1>");
            }
            var html = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return ServerResponse.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                .contentType(MediaType.TEXT_HTML)
                .bodyValue(html);
        } catch (Exception e) {
            log.error("读取发信台页面失败", e);
            return ServerResponse.ok().contentType(MediaType.TEXT_HTML)
                .bodyValue("<h1>发信台页面加载失败。</h1>");
        }
    }

    /** 校验授权码，成功签发 token；带按 IP 的临时锁定与常量时间比较。 */
    private Mono<ServerResponse> login(ServerRequest request) {
        var ip = clientIp(request);
        var lockedFor = loginGuard.lockedSeconds(ip);
        if (lockedFor > 0) {
            return tooManyRequests("尝试次数过多，请 " + humanMinutes(lockedFor) + "后再试。");
        }
        return request.bodyToMono(LoginRequest.class)
            .defaultIfEmpty(new LoginRequest(""))
            .flatMap(body -> setting.get().flatMap(cfg -> {
                var expected = cfg.getConsoleCode();
                var input = body.code() == null ? "" : body.code().trim();
                if (expected == null || expected.isBlank()) {
                    return unauthorized("尚未设置发信台授权码，请先在后台设置。");
                }
                // 存量弱授权码强制拒绝登录（fail-closed），避免绕过后台 ≥8 位强度策略
                if (expected.trim().length() < 8) {
                    return ServerResponse.status(403).contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(new ErrorResponse("当前发信台授权码强度不足（至少 8 位），请先在后台设置中更换后再登录。"));
                }
                // 常量时间比较，避免按字符逐位比对泄露授权码前缀（时序侧信道）。
                if (!constantTimeEquals(expected.trim(), input)) {
                    var locked = loginGuard.recordFailure(ip);
                    if (locked) {
                        return tooManyRequests("连续输错次数过多，已锁定 "
                            + LoginGuard.LOCK.toMinutes() + " 分钟，请稍后再试。");
                    }
                    return unauthorized("授权码错误，请重试。");
                }
                loginGuard.recordSuccess(ip);
                var token = UUID.randomUUID().toString().replace("-", "");
                var now = Instant.now();
                if (SESSIONS.size() > 500) {
                    SESSIONS.entrySet().removeIf(e -> e.getValue() == null || !e.getValue().isAfter(now));
                }
                if (SESSIONS.size() > 500) {
                    // 只淘汰最早过期的一批，不整表清空（避免把仍在线的管理员会话一起踢掉）
                    int excess = SESSIONS.size() - 400;
                    SESSIONS.entrySet().stream()
                        .sorted(java.util.Comparator.comparing(e -> e.getValue() == null
                            ? Instant.EPOCH : e.getValue()))
                        .limit(excess)
                        .map(Map.Entry::getKey)
                        .toList()
                        .forEach(SESSIONS::remove);
                }
                SESSIONS.put(token, now.plus(TOKEN_TTL));
                return ok(new LoginView(token, TOKEN_TTL.toSeconds()));
            }));
    }

    /** 退出登录：吊销请求头携带的会话 token（无 token 也返回成功，幂等）。 */
    private Mono<ServerResponse> logout(ServerRequest request) {
        var token = request.headers().firstHeader(TOKEN_HEADER);
        if (token != null && !token.isBlank()) {
            SESSIONS.remove(token);
        }
        return ok(new OkView(true));
    }

    /** 常量时间字符串比较（长度不等时也走完整比较，降低时序差异）。 */
    private static boolean constantTimeEquals(String a, String b) {
        var left = a.getBytes(StandardCharsets.UTF_8);
        var right = b.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(left, right);
    }

    /** 取客户端 IP：可信代理读 XFF 右值，与公开端点口径一致。 */
    private static String clientIp(ServerRequest request) {
        return ClientIpUtils.of(request);
    }

    private static String humanMinutes(long seconds) {
        var minutes = Math.max(1, (seconds + 59) / 60);
        return minutes + " 分钟";
    }

    private Mono<ServerResponse> signups(ServerRequest request) {
        return requireAuth(request).flatMap(token -> signupService.listAllForExport().map(list -> {
            var rows = new java.util.ArrayList<ItemView>();
            for (var s : list) {
                var spec = s.getSpec();
                if (spec == null) {
                    continue;
                }
                rows.add(new ItemView(
                    s.getMetadata().getName(),
                    nz(spec.getNickname()), nz(spec.getEmail()), nz(spec.getSchool()),
                    nz(spec.getWall()), nz(spec.getWish()), nz(spec.getStatus()),
                    s.getMetadata().getCreationTimestamp() == null
                        ? "" : s.getMetadata().getCreationTimestamp().toString()));
            }
            return rows;
        }).flatMap(rows -> ok(rows)))
            .onErrorResume(UnauthorizedException.class, e -> unauthorized(e.getMessage()));
    }

    private Mono<ServerResponse> stats(ServerRequest request) {
        return requireAuth(request).flatMap(token -> setting.get().flatMap(cfg ->
            signupService.listAllForExport().map(list -> {
                var total = list.size();
                var sent = (int) list.stream()
                    .filter(s -> s.getSpec() != null && "SENT".equals(s.getSpec().getStatus()))
                    .count();
                return new StatsView(total, sent, total - sent, cfg.getMailSubject() == null
                    ? "" : cfg.getMailSubject());
            }).flatMap(this::ok)))
            .onErrorResume(UnauthorizedException.class, e -> unauthorized(e.getMessage()));
    }

    private Mono<ServerResponse> getContent(ServerRequest request) {
        return requireAuth(request).flatMap(token -> setting.get()
            .flatMap(cfg -> ok(new ContentView(nz(cfg.getMailSubject()), nz(cfg.getMailBody())))))
            .onErrorResume(UnauthorizedException.class, e -> unauthorized(e.getMessage()));
    }

    private Mono<ServerResponse> saveContent(ServerRequest request) {
        return requireAuth(request).flatMap(token -> request.bodyToMono(ContentView.class)
            .flatMap(body -> setting.get().flatMap(cfg -> {
                cfg.setMailSubject(body.subject() == null ? "" : body.subject());
                cfg.setMailBody(body.body() == null ? "" : body.body());
                return settingStore.save(cfg).flatMap(saved -> ok(new OkView(true)));
            })))
            .onErrorResume(UnauthorizedException.class, e -> unauthorized(e.getMessage()));
    }

    private Mono<ServerResponse> send(ServerRequest request) {
        return requireAuth(request).flatMap(token -> request.bodyToMono(SendRequest.class)
            .defaultIfEmpty(new SendRequest(null, null))
            .flatMap(body -> sendExecutor.sendToAll(body.subject(), body.body())
                .flatMap(r -> ok(new SendResultView(r.sent(), r.failed(), r.total())))))
            .onErrorResume(UnauthorizedException.class, e -> unauthorized(e.getMessage()))
            .onErrorResume(IllegalStateException.class, e -> ServerResponse.status(409)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorResponse(e.getMessage() == null ? "已有发信任务执行中" : e.getMessage())));
    }

    /** 读取定时发信设置（与后台共用同一条 GoodnightSchedule）。 */
    private Mono<ServerResponse> getSchedule(ServerRequest request) {
        return requireAuth(request)
            .flatMap(token -> extensionClient.fetch(GoodnightSchedule.class,
                    GoodnightScheduleReconciler.SCHEDULE_NAME))
            .map(task -> {
                var spec = task.getSpec();
                var status = task.getStatus();
                return new ScheduleView(
                    spec != null && spec.isEnabled(),
                    spec == null ? "" : nz(spec.getSendAt()),
                    spec == null ? "" : nz(spec.getCron()),
                    spec == null ? "" : nz(spec.getMailSubject()),
                    spec == null ? "" : nz(spec.getMailBody()),
                    status == null ? "" : nz(status.getMessage()),
                    status == null || status.getNextRunAt() == null ? "" : status.getNextRunAt(),
                    status == null || status.getLastRunAt() == null ? "" : status.getLastRunAt());
            })
            .flatMap(this::ok)
            .switchIfEmpty(Mono.defer(() -> ok(new ScheduleView(false, "", "0 0 21 * * *",
                "", "", "", "", ""))))
            .onErrorResume(UnauthorizedException.class, e -> unauthorized(e.getMessage()));
    }

    /** 保存定时发信设置；sendAt 与 cron 互斥（sendAt 优先则清空 cron）。 */
    private Mono<ServerResponse> saveSchedule(ServerRequest request) {
        return requireAuth(request)
            .flatMap(token -> request.bodyToMono(ScheduleSaveRequest.class)
                .flatMap(body -> extensionClient.fetch(GoodnightSchedule.class,
                        GoodnightScheduleReconciler.SCHEDULE_NAME)
                    .map(existing -> {
                        var spec = existing.getSpec();
                        if (spec == null) {
                            spec = new GoodnightSchedule.Spec();
                            existing.setSpec(spec);
                        }
                        spec.setEnabled(body.enabled());
                        var sendAt = body.sendAt() == null ? "" : body.sendAt().trim();
                        spec.setSendAt(sendAt);
                        spec.setCron(sendAt.isEmpty()
                            ? (body.cron() == null || body.cron().isBlank() ? "0 0 21 * * *" : body.cron())
                            : "");
                        spec.setMailSubject(body.subject() == null ? "" : body.subject());
                        spec.setMailBody(body.body() == null ? "" : body.body());
                        return existing;
                    })
                    .flatMap(extensionClient::update)
                    // 备份用户自定义 cron，避免插件升级重新应用 YAML 时被覆盖回默认值（HALO-045）
                    .flatMap(saved -> {
                        var cron = saved.getSpec() == null ? "" : saved.getSpec().getCron();
                        var sendAt = saved.getSpec() == null ? "" : saved.getSpec().getSendAt();
                        // HALO-288：sendAt 模式 cron 为空时清备份，避免重启旧 cron 复活
                        var cronForBackup = sendAt == null || sendAt.isBlank() ? cron : "";
                        return Mono.fromRunnable(() -> cronGuard.backup(cronForBackup))
                            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                            .thenReturn(saved);
                    })))
            .flatMap(saved -> ok(new OkView(true)))
            .onErrorResume(UnauthorizedException.class, e -> unauthorized(e.getMessage()));
    }

    /** 校验 token；无效/过期拒绝。 */
    private Mono<String> requireAuth(ServerRequest request) {
        var token = request.headers().firstHeader(TOKEN_HEADER);
        if (token == null || token.isBlank()) {
            return Mono.error(new UnauthorizedException("请先输入授权码登录。"));
        }
        var exp = SESSIONS.get(token);
        if (exp == null || exp.isBefore(Instant.now())) {
            SESSIONS.remove(token);
            return Mono.error(new UnauthorizedException("登录已过期，请重新输入授权码。"));
        }
        return Mono.just(token);
    }

    private Mono<ServerResponse> unauthorized(String message) {
        return ServerResponse.status(401).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(new ErrorResponse(message));
    }

    private Mono<ServerResponse> tooManyRequests(String message) {
        return ServerResponse.status(429).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(new ErrorResponse(message));
    }

    private <T> Mono<ServerResponse> ok(T body) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(body);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    public record LoginRequest(String code) {}
    public record LoginView(String token, long expiresIn) {}
    public record ItemView(String id, String nickname, String email, String school,
                           String wall, String wish, String status, String createdAt) {}
    public record StatsView(int total, int sent, int pending, String subject) {}
    public record ScheduleView(boolean enabled, String sendAt, String cron, String subject,
                               String body, String message, String nextRunAt, String lastRunAt) {}
    public record ContentView(String subject, String body) {}
    public record SendRequest(String subject, String body) {}
    public record ScheduleSaveRequest(boolean enabled, String sendAt, String cron,
                                      String subject, String body) {}
    public record SendResultView(int sent, int failed, int total) {}
    public record OkView(boolean ok) {}
    public record ErrorResponse(String message) {}

    static class UnauthorizedException extends RuntimeException {
        UnauthorizedException(String message) { super(message); }
    }
}
