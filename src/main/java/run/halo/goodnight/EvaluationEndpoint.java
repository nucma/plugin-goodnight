package run.halo.goodnight;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import io.github.resilience4j.reactor.ratelimiter.operator.RateLimiterOperator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import java.io.InputStream;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.plugin.ApiVersion;

/**
 * 晚安计划活动评价公开端点（游客可访问）。
 *
 * <ul>
 *   <li>GET  /plugins/PluginGoodnight/evaluation-form/page → 评价表单页面</li>
 *   <li>GET  /plugins/PluginGoodnight/evaluation-form      → 表单可编辑文案与选项标签</li>
 *   <li>GET  /plugins/PluginGoodnight/evaluation-form/status?deviceId= → 当前设备是否已达填写上限</li>
 *   <li>POST /plugins/PluginGoodnight/evaluations          → 校验 + 限流 + 限次 + 服务端计分 + 落库</li>
 * </ul>
 *
 * <p>评价的综合分数分析与数据明细由网站后台「晚安 → 活动评价」模块展示，不单独做后台。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ApiVersion("api.plugin.halo.run/v1alpha1")
public class EvaluationEndpoint implements CustomEndpoint {

    /** 同一 IP 每分钟最多提交 3 条评价，防刷。 */
    private static final RateLimiterConfig RATE_CONFIG = RateLimiterConfig.custom()
        .limitForPeriod(3)
        .limitRefreshPeriod(Duration.ofMinutes(1))
        .timeoutDuration(Duration.ZERO)
        .build();

    private final EvaluationService service;
    private final EvaluationFormStore formStore;
    private final IpLocationService ipLocationService;
    private final RateLimiterRegistry rateLimiterRegistry;

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.plugin.halo.run/v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        var tag = "api.plugin.halo.run/v1alpha1/Evaluation";
        return route()
            .GET("/plugins/PluginGoodnight/evaluation-form/page", this::formPage,
                builder -> builder.operationId("GetGoodnightEvaluationFormPage")
                    .description("打开活动评价表单页面").tag(tag))
            .GET("/plugins/PluginGoodnight/evaluation-form", this::formConfig,
                builder -> builder.operationId("GetGoodnightEvaluationFormConfig")
                    .description("读取活动评价表单文案与选项标签").tag(tag))
            .GET("/plugins/PluginGoodnight/evaluation-form/status", this::formStatus,
                builder -> builder.operationId("GetGoodnightEvaluationFormStatus")
                    .description("查询当前设备/IP 是否已达填写次数上限").tag(tag))
            .POST("/plugins/PluginGoodnight/evaluations", this::submit,
                builder -> builder.operationId("CreateGoodnightEvaluation")
                    .description("提交晚安计划活动评价（公开，服务端计算综合分数）").tag(tag))
            .build();
    }

    Mono<ServerResponse> formPage(ServerRequest request) {
        try {
            try (InputStream in = EvaluationEndpoint.class.getClassLoader()
                .getResourceAsStream("evaluation-form.html")) {
                if (in == null) {
                    throw new IOException("evaluation-form.html not found in plugin classpath");
                }
                var html = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                return ServerResponse.ok()
                    .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                    .bodyValue(html);
            }
        } catch (IOException e) {
            log.error("读取活动评价表单页面失败", e);
            return ServerResponse.status(500).contentType(MediaType.TEXT_PLAIN)
                .bodyValue("表单页面暂不可用");
        }
    }

    private Mono<ServerResponse> formConfig(ServerRequest request) {
        return formStore.get().flatMap(cfg -> ServerResponse.ok()
            .contentType(MediaType.APPLICATION_JSON).bodyValue(cfg));
    }

    /** 公开查询：当前设备 / IP 在当前分组里是否还能填写（只返回布尔与上限提示，不泄露数据）。 */
    private Mono<ServerResponse> formStatus(ServerRequest request) {
        var ip = ClientIpUtils.of(request);
        var deviceId = request.queryParam("deviceId").orElse("");
        return formStore.get().flatMap(cfg -> service.limitReached(cfg, ip, deviceId)
            .map(reached -> {
                var out = new LinkedHashMap<String, Object>();
                out.put("limitReached", reached);
                out.put("limitEnabled", cfg.isLimitEnabled());
                out.put("limitMax", cfg.getLimitMax());
                out.put("limitMessage", reached ? service.limitMessage(cfg, deviceId) : "");
                return out;
            })
            .flatMap(data -> ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON).bodyValue(data)));
    }

    /** 评价次数检查与落库串行化，防止并发同时通过上限检查。 */
    private static final ReactiveMutex EVAL_MUTEX = new ReactiveMutex();

    private Mono<ServerResponse> submit(ServerRequest request) {
        var ip = ClientIpUtils.of(request);
        return withRateLimit(request, formStore.get()
            .flatMap(cfg -> request.bodyToMono(EvaluationService.Request.class)
                .flatMap(body -> {
                    EvaluationService.Request valid;
                    try {
                        valid = service.validate(body, cfg);
                    } catch (IllegalArgumentException ex) {
                        return badRequest(ex.getMessage());
                    }
                    // 归属地查询放在锁外，避免外部网络耗时拖长临界区
                    return ipLocationService.locate(ip)
                        .defaultIfEmpty(new IpLocationService.Location("", ""))
                        .flatMap(loc -> EVAL_MUTEX.withLock(() ->
                            service.limitReached(cfg, ip, valid.deviceId())
                                .flatMap(reached -> {
                                    if (reached) {
                                        return ServerResponse.status(400)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .bodyValue(new ErrorResponse(
                                                service.limitMessage(cfg, valid.deviceId())));
                                    }
                                    return service.currentGroupId().flatMap(groupId -> {
                                        var entity = service.toEntity(valid, cfg, ip,
                                            loc == null ? "" : loc.province(),
                                            loc == null ? "" : loc.city(), groupId);
                                        return Mono.defer(() -> service.persist(entity))
                                            .flatMap(saved -> {
                                                var view = EvaluationService.view(saved);
                                                var receipt = new LinkedHashMap<String, Object>();
                                                receipt.put("id", view.get("id"));
                                                receipt.put("compositeScore", view.get("compositeScore"));
                                                receipt.put("scoreParts", view.get("scoreParts"));
                                                receipt.put("createdAt", view.get("createdAt"));
                                                receipt.put("groupId", view.get("groupId"));
                                                receipt.put("message", cfg.text("receiptThanks"));
                                                return ServerResponse.ok()
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .bodyValue(receipt);
                                            });
                                    });
                                })));
                })))
            .onErrorResume(IllegalArgumentException.class, e -> badRequest(e.getMessage()));
    }

    private Mono<ServerResponse> withRateLimit(ServerRequest request, Mono<ServerResponse> source) {
        var name = "goodnight-evaluation-ip-" + ClientIpUtils.of(request);
        RateLimiter limiter = rateLimiterRegistry.rateLimiter(name, RATE_CONFIG);
        return source.transformDeferred(RateLimiterOperator.of(limiter))
            .onErrorResume(io.github.resilience4j.ratelimiter.RequestNotPermitted.class,
                e -> ServerResponse.status(429).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorResponse("提交过于频繁，请稍后再试")));
    }

    private Mono<ServerResponse> badRequest(String message) {
        return ServerResponse.badRequest().contentType(MediaType.APPLICATION_JSON)
            .bodyValue(new ErrorResponse(message));
    }

    public record ErrorResponse(String message) {}
}
