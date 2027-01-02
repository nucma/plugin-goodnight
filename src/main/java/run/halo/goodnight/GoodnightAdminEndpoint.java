package run.halo.goodnight;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.index.query.Queries;
import run.halo.app.plugin.ApiVersion;

/**
 * 晚安计划管理动作端点（需登录，权限由 roleTemplate.yaml 控制）：
 *
 * <ul>
 *   <li>GET  /signups/-/export.csv → 导出全部报名内容为 CSV（带 BOM，防中文乱码与公式注入）</li>
 *   <li>POST /mail/test → 发测试邮件到指定邮箱，验证通知链路</li>
 * </ul>
 *
 * <p>报名的增删改查走 Halo 为标准扩展自动生成的 CRD 端点，这里只放「动作」。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ApiVersion("goodnight.plugin.halo.run/v1alpha1")
public class GoodnightAdminEndpoint implements CustomEndpoint {

    private static final DateTimeFormatter FORMATTER =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));

    private final GoodnightSendExecutor executor;
    private final GoodnightMailService mailService;
    private final GoodnightSettingStore settingStore;
    private final SignupReceiptMailService receiptMailService;
    private final ReactiveExtensionClient extensionClient;
    private final ExtensionClient client;
    private final MailboxCleanupService mailboxCleanupService;
    private final GoodnightSendLock sendLock;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        var tag = "goodnight.plugin.halo.run/v1alpha1/GoodnightAdmin";
        return route()
            .GET("/signups/-/export.csv", this::exportCsv,
                builder -> builder.operationId("ExportGoodnightSignups")
                    .description("导出晚安计划报名内容为 CSV")
                    .tag(tag))
            .GET("/signups/-/search", this::searchSignups,
                builder -> builder.operationId("SearchGoodnightSignups")
                    .description("按关键词/状态对全部报名做服务端筛选并分页返回")
                    .tag(tag))
            .GET("/signups/-/suggest", this::suggestSignupValues,
                builder -> builder.operationId("SuggestGoodnightSignupValues")
                    .description("服务端联想定向选项（邮箱/学校/校墙），单次流式扫描并限条返回")
                    .tag(tag))
            .POST("/mail/test", this::testMail,
                builder -> builder.operationId("TestGoodnightMail")
                    .description("发送测试邮件验证通知链路")
                    .tag(tag))
            .POST("/signups/-/mail", this::mailToSignup,
                builder -> builder.operationId("MailGoodnightSignup")
                    .description("给指定已报名者单独发一封邮件")
                    .tag(tag))
            .GET("/settings", this::getSettings,
                builder -> builder.operationId("GetGoodnightSettings")
                    .description("读取晚安计划全部配置")
                    .tag(tag))
            .PUT("/settings", this::saveSettings,
                builder -> builder.operationId("SaveGoodnightSettings")
                    .description("保存晚安计划全部配置")
                    .tag(tag))
            .GET("/settings/text-labels", this::getTextLabels,
                builder -> builder.operationId("GetGoodnightTextLabels")
                    .description("前台文案项的中文说明")
                    .tag(tag))
            .GET("/settings/text-defaults", this::getTextDefaults,
                builder -> builder.operationId("GetGoodnightTextDefaults")
                    .description("前台文案的系统默认值，供后台「还原默认」使用")
                    .tag(tag))
            // 发信邮箱容量自动清理：查看上次检查结果 / 手动触发一次检查清理
            .GET("/mailbox/status", this::getMailboxStatus,
                builder -> builder.operationId("GetGoodnightMailboxStatus")
                    .description("读取各发信邮箱容量占用与自动清理记录")
                    .tag(tag))
            .POST("/mailbox/cleanup", this::triggerMailboxCleanup,
                builder -> builder.operationId("TriggerGoodnightMailboxCleanup")
                    .description("立即检查所有启用发信邮箱，超过 900MB 时彻底清理已删除/垃圾箱与已发送")
                    .tag(tag))
            .GET("/mailbox/messages", this::getMailboxMessages,
                builder -> builder.operationId("GetGoodnightMailboxMessages")
                    .description("实时只读列出已删除/垃圾箱与已发送里的邮件明细，供查看与勾选")
                    .tag(tag))
            .POST("/mailbox/delete", this::deleteMailboxMessages,
                builder -> builder.operationId("DeleteGoodnightMailboxMessages")
                    .description("按勾选的文件夹与 UID 彻底删除指定邮件（仅限已删除/已发送白名单）")
                    .tag(tag))
            // 大正文分片上传：避免单次请求超过 Halo 10MB 缓冲上限（第五晚 9.6MB、纯文字版 14MB）
            .POST("/letter-bodies/-/upload/init", this::initBodyUpload,
                builder -> builder.operationId("InitGoodnightLetterBodyUpload")
                    .description("初始化大正文分片上传")
                    .tag(tag))
            .POST("/letter-bodies/-/upload/chunk", this::uploadBodyChunk,
                builder -> builder.operationId("UploadGoodnightLetterBodyChunk")
                    .description("上传一个正文字符分片")
                    .tag(tag))
            .POST("/letter-bodies/-/upload/finish", this::finishBodyUpload,
                builder -> builder.operationId("FinishGoodnightLetterBodyUpload")
                    .description("合并分片并写入正文外置存储，返回可保存的正文引用")
                    .tag(tag))
            .GET("/letters", this::listLetters,
                builder -> builder.operationId("ListGoodnightLetters")
                    .description("列出全部定时晚安信任务（轻量元数据，大正文保留外置引用）")
                    .tag(tag))
            .GET("/letters/-/detail", this::getLetterDetail,
                builder -> builder.operationId("GetGoodnightLetterDetail")
                    .description("按需读取单条定时晚安信任务完整正文")
                    .tag(tag))
            .POST("/letters", this::createLetter,
                builder -> builder.operationId("CreateGoodnightLetter")
                    .description("新增一条定时晚安信任务")
                    .tag(tag))
            .PATCH("/letters/{name}/enabled", this::toggleLetterEnabled,
                builder -> builder.operationId("ToggleGoodnightLetterEnabled")
                    .description("仅切换任务启停状态，不覆盖未保存的任务正文与配置")
                    .tag(tag))
            .DELETE("/letters/{name}", this::deleteLetter,
                builder -> builder.operationId("DeleteGoodnightLetter")
                    .description("删除一条定时晚安信任务")
                    .tag(tag))
            .POST("/letters/{name}/test", this::testLetter,
                builder -> builder.operationId("TestGoodnightLetter")
                    .description("按指定任务内容发一封测试邮件到指定邮箱")
                    .tag(tag))
            .GET("/letters/{name}/preview", this::previewLetter,
                builder -> builder.operationId("PreviewGoodnightLetter")
                    .description("预览本任务会发给多少人，以及每人收到哪一封")
                    .tag(tag))
            .POST("/letters/{name}/upload-body", this::uploadLetterBody,
                builder -> builder.operationId("UploadGoodnightLetterBody")
                    .description("上传 HTML/TXT 并解析为定时信正文")
                    .tag(tag))
            .POST("/letters/{name}/upload-test", this::testUploadedBody,
                builder -> builder.operationId("TestUploadedGoodnightLetterBody")
                    .description("上传后试发到 admin/support 两个邮箱")
                    .tag(tag))
            .POST("/letters/{name}/upload-channel", this::setUploadedChannel,
                builder -> builder.operationId("SetUploadedGoodnightLetterChannel")
                    .description("上传后选择回落 Halo 或关闭本次发信")
                    .tag(tag))
            .POST("/letters/{name}/send-now", this::sendLetterNow,
                builder -> builder.operationId("SendGoodnightLetterNow")
                    .description("立即发送这条定时信并取消定时、标记已发送")
                    .tag(tag))
            .GET("/unsubscribes", this::listUnsubscribes,
                builder -> builder.operationId("ListUnsubscribes")
                    .description("列出已退订邮箱")
                    .tag(tag))
            .POST("/unsubscribes/-/restore", this::removeUnsubscribe,
                builder -> builder.operationId("RemoveUnsubscribe")
                    .description("移出退订名单（恢复发信）")
                    .tag(tag))
            .GET("/stats", this::getSendStats,
                builder -> builder.operationId("GetGoodnightSendStats")
                    .description("发信统计：仅聚合计数，不含报名者 PII 明细")
                    .tag(tag))
            .GET("/stats/-/members", this::getStatsMembers,
                builder -> builder.operationId("GetGoodnightStatsMembers")
                    .description("按学校分页读取统计成员明细（仅 manage 角色可读）")
                    .tag(tag))
            .DELETE("/stats", this::clearSendStats,
                builder -> builder.operationId("ClearGoodnightSendStats")
                    .description("清除全部发信统计记录（不影响报名与名额）")
                    .tag(tag))
            .GET("/stats/-/failures.csv", this::exportFailuresCsv,
                builder -> builder.operationId("ExportGoodnightFailures")
                    .description("导出全部发信失败名单，便于补发")
                    .tag(tag))
            .GET("/failures", this::listFailureCandidates,
                builder -> builder.operationId("ListGoodnightFailureCandidates")
                    .description("查询待补发的发信失败名单（按邮箱去重、排除退订）")
                    .tag(tag))
            .POST("/failures/resend", this::startResendFailures,
                builder -> builder.operationId("StartGoodnightResendFailures")
                    .description("异步补发失败人员，每封随机间隔 3–5 秒")
                    .tag(tag))
            .GET("/failures/resend", this::getResendProgress,
                builder -> builder.operationId("GetGoodnightResendProgress")
                    .description("查询失败补发进度")
                    .tag(tag))
            .POST("/failures/cancel", this::cancelResendFailures,
                builder -> builder.operationId("CancelGoodnightResendFailures")
                    .description("取消正在进行的失败补发")
                    .tag(tag))
            .GET("/waitlist", this::listWaitlist,
                builder -> builder.operationId("ListGoodnightWaitlist")
                    .description("列出候补通知邮箱")
                    .tag(tag))
            .DELETE("/waitlist/{name}", this::deleteWaitlist,
                builder -> builder.operationId("DeleteGoodnightWaitlist")
                    .description("删除候补通知邮箱")
                    .tag(tag))
            .GET("/waitlist/-/export.csv", this::exportWaitlistCsv,
                builder -> builder.operationId("ExportGoodnightWaitlist")
                    .description("导出候补通知邮箱 CSV")
                    .tag(tag))
            .POST("/waitlist/-/send", this::sendWaitlist,
                builder -> builder.operationId("SendGoodnightWaitlist")
                    .description("手动给候补名单群发报名开放通知")
                    .tag(tag))
            .PUT("/signups/{name}/exchange-consent", this::setExchangeConsent,
                builder -> builder.operationId("SetGoodnightExchangeConsent")
                    .description("站长补录/撤销单条报名的卡池公开同意（存量 null 按未同意）")
                    .tag(tag))
            .POST("/signups/-/exchange-consent/batch", this::batchExchangeConsent,
                builder -> builder.operationId("BatchSetGoodnightExchangeConsent")
                    .description("批量补录/撤销卡池公开同意（仅按 scope=SENT/ALL 过滤，并记录审计日志）")
                    .tag(tag))
            .POST("/send-lock/reset", this::resetSendLock,
                builder -> builder.operationId("ResetGoodnightSendLock")
                    .description("人工重置损坏或过期的发信租约（活跃批次不可重置）")
                    .tag(tag))
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("goodnight.plugin.halo.run/v1alpha1");
    }

    /** 站长补录/撤销存量的交换寄语公开同意（HALO-138/236/282/325）：仅改 consent，不触碰其它报名字段。 */
    private Mono<ServerResponse> setExchangeConsent(ServerRequest request) {
        var name = request.pathVariable("name");
        return request.bodyToMono(ExchangeConsentRequest.class)
            .flatMap(body -> {
                // HALO-325：空 body / null 不能按 false 撤销；spec 缺失不新建覆盖
                if (body == null || body.exchangeSelected() == null) {
                    return badRequest("必须明确传入 exchangeSelected（true 或 false）");
                }
                return extensionClient.fetch(Signup.class, name)
                    .flatMap(signup -> {
                        var spec = signup.getSpec();
                        if (spec == null) {
                            return Mono.error(new IllegalArgumentException("报名数据不完整，缺少 spec，无法修改同意状态"));
                        }
                        Boolean before = spec.getExchangeSelected();
                        if (java.util.Objects.equals(before, body.exchangeSelected())) {
                            return Mono.just(signup);
                        }
                        spec.setExchangeSelected(body.exchangeSelected());
                        return extensionClient.update(signup)
                            .doOnSuccess(updated -> log.info(
                                "[audit][exchange-consent] single name={} before={} after={}",
                                name, before, body.exchangeSelected()));
                    })
                    .flatMap(updated -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(new OkView(true)))
                    .switchIfEmpty(Mono.defer(() -> ServerResponse.status(404)
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(new ErrorMessage("报名记录不存在"))))
                    .onErrorResume(e -> consentErrorResponse(e, "修改同意状态"));
            })
            .switchIfEmpty(Mono.defer(() -> badRequest("请求体不能为空")));
    }

    /** 批量补录/撤销卡池公开同意（HALO-353/325）：仅改 exchangeSelected，逐条写审计日志。 */
    private Mono<ServerResponse> batchExchangeConsent(ServerRequest request) {
        return request.bodyToMono(BatchExchangeConsentRequest.class)
            .flatMap(body -> {
                if (body == null || body.exchangeSelected() == null) {
                    return badRequest("必须明确传入 exchangeSelected（true 或 false）");
                }
                String scope = body.scope() == null ? "SENT" : body.scope().trim().toUpperCase(java.util.Locale.ROOT);
                if (!scope.equals("SENT") && !scope.equals("ALL")) {
                    return badRequest("scope 只支持 SENT 或 ALL");
                }
                var options = run.halo.app.extension.ListOptions.builder();
                if (scope.equals("SENT")) {
                    options.andQuery(Queries.equal("spec.status", "SENT"));
                }
                var query = options.build();
                return extensionClient.countBy(Signup.class, query).defaultIfEmpty(0L)
                    .flatMap(total -> batchConsentPages(query, total, 0, body.exchangeSelected(), 0, 0, 0))
                    .flatMap(result -> {
                        log.info("[audit][exchange-consent] batch scope={} target={} scanned={} updated={} failed={}",
                            scope, body.exchangeSelected(), result.scanned(), result.updated(), result.failed());
                        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(result);
                    })
                    .onErrorResume(e -> consentErrorResponse(e, "批量补录同意"));
            })
            .switchIfEmpty(Mono.defer(() -> badRequest("请求体不能为空")));
    }

    private record BatchConsentResult(boolean ok, long scanned, long updated, long failed) {}

    private Mono<BatchConsentResult> batchConsentPages(
        run.halo.app.extension.ListOptions query, long total, int page,
        boolean target, long scanned, long updated, long failed) {
        if (page > 200 || scanned >= total) {
            return Mono.just(new BatchConsentResult(true, scanned, updated, failed));
        }
        return extensionClient.listBy(Signup.class, query,
                PageRequestImpl.of(page, 100, Sort.unsorted()))
            .map(result -> result.getItems())
            .flatMap(items -> Flux.fromIterable(items)
                .concatMap(signup -> {
                    var spec = signup.getSpec();
                    if (spec == null || java.util.Objects.equals(spec.getExchangeSelected(), target)) {
                        return Mono.just(new long[] {1, 0, 0});
                    }
                    Boolean before = spec.getExchangeSelected();
                    spec.setExchangeSelected(target);
                    return extensionClient.update(signup)
                        .doOnSuccess(v -> log.info(
                            "[audit][exchange-consent] batch name={} before={} after={}",
                            signup.getMetadata() == null ? "" : signup.getMetadata().getName(),
                            before, target))
                        .map(v -> new long[] {1, 1, 0})
                        .onErrorResume(e -> {
                            log.warn("[audit][exchange-consent] batch failed name={}: {}",
                                signup.getMetadata() == null ? "" : signup.getMetadata().getName(),
                                e.toString());
                            return Mono.just(new long[] {1, 0, 1});
                        });
                })
                .reduce(new long[] {0, 0, 0}, (a, b) -> new long[] {
                    a[0] + b[0], a[1] + b[1], a[2] + b[2]})
                .flatMap(acc -> batchConsentPages(query, total, page + 1, target,
                    scanned + acc[0], updated + acc[1], failed + acc[2])));
    }

    private Mono<ServerResponse> badRequest(String message) {
        return ServerResponse.badRequest().contentType(MediaType.APPLICATION_JSON)
            .bodyValue(new ErrorMessage(message));
    }

    private Mono<ServerResponse> consentErrorResponse(Throwable e, String action) {
        String msg = String.valueOf(e.getMessage());
        String lower = msg.toLowerCase(java.util.Locale.ROOT);
        boolean conflict = msg.contains("409") || msg.contains("OptimisticLock")
            || msg.contains("Conflict") || lower.contains("optimistic lock")
            || msg.contains("VersionMismatch");
        if (e instanceof IllegalArgumentException) {
            return badRequest(msg);
        }
        if (conflict) {
            return ServerResponse.status(409).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage(action + "失败：记录已被其他人修改，请刷新后重试"));
        }
        log.warn("{}失败", action, e);
        return ServerResponse.status(500).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(new ErrorMessage(action + "失败：" + msg));
    }

    public record ExchangeConsentRequest(Boolean exchangeSelected) {}

    public record BatchExchangeConsentRequest(Boolean exchangeSelected, String scope) {}

    /** 损坏租约人工重置通道（HALO-045）：仅当本 JVM 无活跃批次且远端租约已失效/损坏时生效。 */
    private Mono<ServerResponse> resetSendLock(ServerRequest request) {
        return Mono.fromCallable(sendLock::resetLease)
            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
            .flatMap(ok -> ok
                ? ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new OkView(true))
                : ServerResponse.status(409).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorMessage("发信锁仍在使用或不可重置，请等待当前批次结束")));
    }

    /** 由 GoodnightSignupService 提供全量报名（注入在下方构造）。 */
    private final GoodnightSignupService signupService;
    private final GoodnightResendService resendService;
    private final GoodnightLetterBodyStore bodyStore;

    private GoodnightLetter hydrateSafe(GoodnightLetter letter) {
        if (letter == null) return null;
        return java.util.Optional.ofNullable(bodyStore.hydrate(letter)).orElse(letter);
    }

    private Mono<GoodnightLetter> offloadAsync(GoodnightLetter letter) {
        return Mono.fromCallable(() -> {
            bodyStore.offload(letter);
            return letter;
        }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }

    // ===== 大正文分片上传（绕过 Halo 单次请求 10MB 缓冲上限） =====

    private Path bodyUploadRoot() {
        Path dir = bodyStore.directory();
        Path parent = dir == null ? null : dir.getParent();
        if (parent == null) {
            parent = Path.of(System.getProperty("user.home"), ".halo2");
        }
        return parent.resolve("goodnight-uploads");
    }

    /** 上传正文总大小上限（字符数）：足够容纳几十 MB 的 HTML，同时挡住无限灌盘。 */
    static final int MAX_UPLOAD_CHARS = 20_000_000;
    /** 分片合并后的最大字节数。 */
    static final long MAX_UPLOAD_BYTES = 40L * 1024 * 1024;

    private static void requireAllowedUploadName(String fileName) {
        var lower = fileName == null ? "" : fileName.trim().toLowerCase(java.util.Locale.ROOT);
        if (!(lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".txt"))) {
            throw new IllegalArgumentException("只支持 .html / .htm / .txt 文件");
        }
    }

    private static String requireUploadId(String uploadId) {
        if (uploadId == null || !uploadId.matches("[0-9a-fA-F-]{36}")) {
            throw new IllegalArgumentException("上传会话无效");
        }
        return uploadId;
    }

    private static void deleteDirQuietly(Path dir) {
        if (dir == null) return;
        try (var stream = Files.walk(dir)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 临时分片清理失败不影响主流程
                }
            });
        } catch (Exception ignored) {
            // 同上
        }
    }

    /** 上传会话计数与建目录的互斥锁：保证并发 init 不突破 20 个上限（HALO-214）。 */
    private static final java.util.concurrent.locks.ReentrantLock UPLOAD_INIT_LOCK =
        new java.util.concurrent.locks.ReentrantLock();

    /** 会话“最后活动时间”：以 meta.txt 为准（分片上传时刷新），不因建目录/清理时序误判进行中会话。 */
    private static long uploadSessionLastActive(Path dir) {
        try {
            var meta = dir.resolve("meta.txt");
            return Files.isRegularFile(meta)
                ? Files.getLastModifiedTime(meta).toMillis()
                : Files.getLastModifiedTime(dir).toMillis();
        } catch (IOException e) {
            return Long.MAX_VALUE; // 读不到就绝不删，避免误删
        }
    }

    /** 只清理 24 小时未活动的残留分片目录，避免中断的上传长期占盘或误删进行中会话。 */
    private static void cleanupOldBodyUploads(Path root, Path keep) {
        long cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000;
        try (var stream = Files.list(root)) {
            stream.filter(Files::isDirectory)
                .filter(p -> !p.equals(keep))
                .filter(p -> uploadSessionLastActive(p) < cutoff)
                .forEach(GoodnightAdminEndpoint::deleteDirQuietly);
        } catch (Exception ignored) {
            // 目录不存在或读取失败时忽略
        }
    }

    private Mono<ServerResponse> initBodyUpload(ServerRequest request) {
        return request.bodyToMono(ChunkInitRequest.class)
            .flatMap(body -> Mono.fromCallable(() -> {
                int total = body.totalChunks();
                if (total < 1 || total > 200) {
                    throw new IllegalArgumentException("分片数量无效");
                }
                String id = java.util.UUID.randomUUID().toString();
                if (body.fileName() != null && !body.fileName().isBlank()) {
                    requireAllowedUploadName(body.fileName());
                }
                Path root = bodyUploadRoot();
                Files.createDirectories(root);
                Path dir = root.resolve(id);
                // 计数、过期清理与建目录在同一把锁内原子完成
                UPLOAD_INIT_LOCK.lock();
                try {
                    cleanupOldBodyUploads(root, dir);
                    try (var existingDirs = Files.list(root)) {
                        long sessions = existingDirs.filter(Files::isDirectory).count();
                        if (sessions >= 20) {
                            throw new IllegalArgumentException("同时进行的上传会话过多，请稍后重试");
                        }
                    }
                    Files.createDirectories(dir);
                    try {
                        if (Files.getFileStore(dir).supportsFileAttributeView("posix")) {
                            Files.setPosixFilePermissions(dir,
                                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
                        }
                    } catch (Exception ignored) {
                        // 非 POSIX 文件系统忽略
                    }
                    Files.writeString(dir.resolve("meta.txt"), String.valueOf(total), StandardCharsets.UTF_8);
                } finally {
                    UPLOAD_INIT_LOCK.unlock();
                }
                return new ChunkInitView(id);
            }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(view))
            .onErrorResume(IllegalArgumentException.class, error -> ServerResponse.badRequest()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage(error.getMessage() == null ? "上传初始化失败" : error.getMessage())))
            .onErrorResume(error -> {
                log.warn("初始化正文分片上传失败", error);
                return ServerResponse.status(500).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorMessage("上传初始化失败，请稍后重试"));
            });
    }

    private Mono<ServerResponse> uploadBodyChunk(ServerRequest request) {
        return request.bodyToMono(ChunkRequest.class)
            .flatMap(body -> Mono.fromCallable(() -> {
                String id = requireUploadId(body.uploadId());
                int index = body.index();
                String content = body.content() == null ? "" : body.content();
                if (index < 0 || index > 999) {
                    throw new IllegalArgumentException("分片序号无效");
                }
                if (content.length() > 1_500_000) {
                    throw new IllegalArgumentException("单个分片过大");
                }
                Path dir = bodyUploadRoot().resolve(id);
                if (!Files.isDirectory(dir)) {
                    throw new IllegalArgumentException("上传会话不存在或已过期");
                }
                // 分片总数以 init 写入的 meta.txt 为准，拒绝超界序号；累计字节不超过会话总量上限，防止灌盘
                int totalParts;
                try {
                    totalParts = Integer.parseInt(Files.readString(dir.resolve("meta.txt"), StandardCharsets.UTF_8).trim());
                } catch (Exception e) {
                    throw new IllegalArgumentException("上传会话已损坏，请重新上传");
                }
                if (index >= totalParts) {
                    throw new IllegalArgumentException("分片序号超出本次上传范围");
                }
                Path part = dir.resolve(String.format(java.util.Locale.ROOT, "%04d.part", index));
                long usedBytes = 0L;
                try (var files = Files.list(dir)) {
                    var parts = files.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".part"))
                        .toList();
                    int existing = 0;
                    for (var p : parts) {
                        usedBytes += Files.size(p);
                        existing++;
                    }
                    if (existing >= totalParts && !Files.exists(part)) {
                        throw new IllegalArgumentException("分片数量已达上限");
                    }
                }
                long incomingBytes = content.getBytes(StandardCharsets.UTF_8).length;
                long replacedBytes = Files.isRegularFile(part) ? Files.size(part) : 0L;
                if (usedBytes - replacedBytes + incomingBytes > MAX_UPLOAD_BYTES) {
                    throw new IllegalArgumentException("正文总大小超过上限（40MB）");
                }
                Path tmp = dir.resolve(part.getFileName() + ".tmp-" + java.util.UUID.randomUUID());
                Files.writeString(tmp, content, StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, part, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(tmp);
                }
                // 刷新会话活动时间，避免长批次上传进行中被 24h 清理误判为过期
                Files.setLastModifiedTime(dir.resolve("meta.txt"), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));
                return new ChunkAckView(true, index);
            }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(view))
            .onErrorResume(IllegalArgumentException.class, error -> ServerResponse.badRequest()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage(error.getMessage() == null ? "分片上传失败" : error.getMessage())))
            .onErrorResume(error -> {
                log.warn("上传正文分片失败", error);
                return ServerResponse.status(500).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorMessage("分片上传失败，请稍后重试"));
            });
    }

    private Mono<ServerResponse> finishBodyUpload(ServerRequest request) {
        return request.bodyToMono(ChunkFinishRequest.class)
            .flatMap(body -> Mono.fromCallable(() -> {
                String id = requireUploadId(body.uploadId());
                Path dir = bodyUploadRoot().resolve(id);
                if (!Files.isDirectory(dir)) {
                    throw new IllegalArgumentException("上传会话不存在或已过期");
                }
                int total;
                try {
                    total = Integer.parseInt(Files.readString(dir.resolve("meta.txt"), StandardCharsets.UTF_8).trim());
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("上传会话已损坏，请重新上传");
                }
                // 纯流式拼接分片到临时文件，全程固定 64KB 缓冲，绝不拼 StringBuilder（10M 字符正文拼 String 会产生上百 MB 临时堆对象）
                Path merged = dir.resolve("merged-body.tmp");
                byte[] buf = new byte[64 * 1024];
                long mergedBytes = 0L;
                try (var out = new java.io.BufferedOutputStream(Files.newOutputStream(merged), 64 * 1024)) {
                    for (int i = 0; i < total; i++) {
                        Path part = dir.resolve(String.format(java.util.Locale.ROOT, "%04d.part", i));
                        if (!Files.isRegularFile(part)) {
                            throw new IllegalArgumentException("分片不完整（缺少第 " + (i + 1) + " 片），请重新上传");
                        }
                        try (var in = new java.io.BufferedInputStream(Files.newInputStream(part), 64 * 1024)) {
                            int n;
                            while ((n = in.read(buf)) != -1) {
                                mergedBytes += n;
                                if (mergedBytes > MAX_UPLOAD_BYTES) {
                                    throw new IllegalArgumentException("正文超过上传大小上限");
                                }
                                out.write(buf, 0, n);
                            }
                        }
                    }
                }
                String sample;
                try (var r = Files.newBufferedReader(merged, StandardCharsets.UTF_8)) {
                    char[] head = new char[600];
                    int len = 0;
                    int n;
                    while (len < head.length
                        && (n = r.read(head, len, head.length - len)) != -1) {
                        len += n;
                    }
                    sample = new String(head, 0, len);
                }
                Path toStore = merged;
                if (!isHtmlContent(sample)) {
                    Path converted = dir.resolve("parsed-body.tmp");
                    writePlainTextHtmlFile(merged, converted);
                    toStore = converted;
                }
                String stored = bodyStore.storeFile(toStore);
                long length = countUtf16CharsFile(toStore);
                deleteDirQuietly(dir);
                return new ChunkFinishView(stored, (int) Math.min(Integer.MAX_VALUE, length));
            }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(view))
            .onErrorResume(IllegalArgumentException.class, error -> ServerResponse.badRequest()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage(error.getMessage() == null ? "正文合并失败" : error.getMessage())))
            .onErrorResume(IllegalStateException.class, error -> ServerResponse.status(500)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage(error.getMessage() == null ? "正文保存失败，请稍后重试" : error.getMessage())))
            .onErrorResume(error -> {
                log.warn("合并正文分片失败", error);
                return ServerResponse.status(500).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorMessage("正文合并失败，请稍后重试"));
            });
    }

    /**
     * 列出全部定时晚安信任务（轻量版）：大正文保留 gnbody: 引用不内联还原，
     * 避免几十个任务各几 MB 正文叠加成几十 MB 响应把列表/保存后的刷新拖到假死。
     * 展开某条任务时前端再调 /letters/-/detail 按需拉取该条完整正文。
     */
    private Mono<ServerResponse> listLetters(ServerRequest request) {
        return extensionClient.listAll(GoodnightLetter.class, null, Sort.unsorted())
            .map(l -> toLetterView(l, false))
            .collectList()
            .flatMap(list -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(list));
    }

    /** 按需拉取单条任务完整正文（副本上还原，不改动 CRD 缓存对象）。 */
    private Mono<ServerResponse> getLetterDetail(ServerRequest request) {
        String name = request.queryParam("name").orElse("").trim();
        if (name.isEmpty()) {
            return ServerResponse.badRequest().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("缺少任务 name"));
        }
        return extensionClient.fetch(GoodnightLetter.class, name)
            .flatMap(letter -> Mono.fromCallable(() -> toLetterView(letter, true))
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(view))
            .switchIfEmpty(ServerResponse.status(404).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("任务不存在")));
    }

    /** 后台视图：有 letters 时正文只随 letters 返回一次；hydrate=false 时保留 gnbody: 引用。 */
    LetterView toLetterView(GoodnightLetter letter, boolean hydrate) {
        var spec = letter.getSpec();
        var status = letter.getStatus();
        var rawLetters = spec == null || spec.getLetters() == null
            ? java.util.List.<GoodnightLetter.Letter>of() : spec.getLetters();
        var letters = new java.util.ArrayList<GoodnightLetter.Letter>(rawLetters.size());
        for (var item : rawLetters) {
            if (item == null) {
                continue;
            }
            var copy = new GoodnightLetter.Letter();
            copy.setTitle(nz(item.getTitle()));
            copy.setSubject(nz(item.getSubject()));
            String rawBody = item.getBody();
            copy.setBody(hydrate ? bodyStore.resolveBody(rawBody) : nz(rawBody));
            copy.setUploadedFileName(nz(item.getUploadedFileName()));
            copy.setSourceNickname(nz(item.getSourceNickname()));
            copy.setSourceProvince(nz(item.getSourceProvince()));
            copy.setSourceCity(nz(item.getSourceCity()));
            copy.setEnabled(item.isEnabled());
            letters.add(copy);
        }
        return new LetterView(
            letter.getMetadata() == null ? "" : letter.getMetadata().getName(),
            spec == null ? "" : nz(spec.getTitle()),
            spec != null && spec.isEnabled(),
            spec == null ? "" : nz(spec.getSendAt()),
            spec == null ? "" : nz(spec.getMailSubject()),
            spec == null || !letters.isEmpty() ? ""
                : (hydrate ? bodyStore.resolveBody(spec.getMailBody()) : nz(spec.getMailBody())),
            spec != null && spec.isHtml(),
            spec == null ? "manual" : nz(spec.getBodySource()),
            spec == null ? "" : nz(spec.getUploadedFileName()),
            spec != null && spec.isDedicatedSender(),
            status != null && status.isSent(),
            status == null ? "" : nz(status.getMessage()),
            status == null || status.getNextRunAt() == null ? "" : status.getNextRunAt(),
            status == null || status.getLastRunAt() == null ? "" : status.getLastRunAt(),
            effectiveDistributionMode(spec),
            letters,
            spec == null || spec.getAssignByEmail() == null
                ? java.util.Map.of() : spec.getAssignByEmail(),
            spec == null || spec.getAssignBySchool() == null
                ? java.util.Map.of() : spec.getAssignBySchool());
    }

    /** 新增或更新一条任务：带 name 且已存在则更新，否则新建。 */
    private Mono<ServerResponse> createLetter(ServerRequest request) {
        return request.bodyToMono(LetterSaveRequest.class)
            .flatMap(body -> {
                var name = body.name() == null || body.name().isBlank()
                    ? null : body.name().trim();
                if (name == null) {
                    name = "gn-letter-" + java.util.UUID.randomUUID().toString().replace("-", "");
                }
                var finalName = name;
                var spec = new GoodnightLetter.Spec();
                spec.setTitle(body.title() == null ? "" : body.title());
                spec.setEnabled(body.enabled());
                spec.setSendAt(body.sendAt() == null ? "" : body.sendAt().trim());
                spec.setMailSubject(body.subject() == null ? "" : body.subject());
                spec.setMailBody(body.body() == null ? "" : body.body());
                spec.setHtml(body.html());
                spec.setBodySource(body.bodySource() == null || body.bodySource().isBlank()
                    ? "manual" : body.bodySource());
                spec.setUploadedFileName(body.uploadedFileName() == null
                    ? "" : body.uploadedFileName());
                spec.setDedicatedSender(body.dedicatedSender());
                spec.setDistributionMode(body.distributionMode() == null
                    ? "all" : (body.distributionMode().isBlank() ? "all" : body.distributionMode()));
                spec.setLetters(body.letters() == null
                    ? new java.util.ArrayList<>() : body.letters());
                spec.setAssignByEmail(body.assignByEmail() == null
                    ? new java.util.LinkedHashMap<>() : body.assignByEmail());
                spec.setAssignBySchool(body.assignBySchool() == null
                    ? new java.util.LinkedHashMap<>() : body.assignBySchool());
                // 有启用信时以第一封启用信为准同步任务级主题/正文：
                // 发信实际用第一封启用信的内容，旧字段必须跟着走，清空第一封正文才算真正清空。
                // 没有启用信时不回退禁用信，保留请求里的任务级主题/正文。
                var first = firstEnabledLetter(spec);
                if (first != null) {
                    var firstTitle = first.getTitle() != null && !first.getTitle().isBlank()
                        ? first.getTitle() : nz(first.getSubject());
                    if (!firstTitle.isBlank()) {
                        spec.setMailSubject(firstTitle);
                    } else if (body.subject() == null || body.subject().isBlank()) {
                        spec.setMailSubject("");
                    }
                    spec.setMailBody(nz(first.getBody()));
                }
                Mono<GoodnightLetter> saved = extensionClient
                    .fetch(GoodnightLetter.class, finalName)
                    .flatMap(existing -> {
                        existing.setSpec(spec);
                        return offloadAsync(existing).flatMap(extensionClient::update);
                    })
                    .switchIfEmpty(Mono.defer(() -> {
                        var letter = new GoodnightLetter();
                        var metadata = new run.halo.app.extension.Metadata();
                        metadata.setName(finalName);
                        letter.setMetadata(metadata);
                        letter.setSpec(spec);
                        letter.setStatus(new GoodnightLetter.Status());
                        return offloadAsync(letter).flatMap(extensionClient::create);
                    }));
                return saved.flatMap(letter -> {
                    executor.invalidatePreviewCache();
                    // 保存接口只回 name（几十字节），不要把几 MB 的完整正文塞进响应再下载一遍
                    return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(new LetterCreatedView(finalName));
                });
            });
    }

    /** 仅切换启用状态：重取最新对象只改 spec.enabled，绝不覆盖管理员正在编辑的其它字段（HALO-041）。 */
    private Mono<ServerResponse> toggleLetterEnabled(ServerRequest request) {
        var name = request.pathVariable("name");
        return request.bodyToMono(LetterEnabledRequest.class)
            .flatMap(body -> extensionClient.fetch(GoodnightLetter.class, name)
                .flatMap(fresh -> {
                    var spec = fresh.getSpec();
                    if (spec == null) {
                        return Mono.error(new IllegalArgumentException("任务配置为空"));
                    }
                    spec.setEnabled(Boolean.TRUE.equals(body.enabled()));
                    return extensionClient.update(fresh);
                })
                .doOnNext(updated -> executor.invalidatePreviewCache())
                .thenReturn(new OkView(true))
                .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(view))
                .switchIfEmpty(ServerResponse.status(404).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorMessage("任务不存在"))));
    }

    /** 取第一封启用信；没有启用信返回 null（不回退到禁用信）。 */
    private static GoodnightLetter.Letter firstEnabledLetter(GoodnightLetter.Spec spec) {
        var letters = spec.getLetters();
        if (letters == null || letters.isEmpty()) {
            return null;
        }
        for (var l : letters) {
            if (l != null && l.isEnabled()) {
                return l;
            }
        }
        return null;
    }

    /** 取第一封启用信；没有启用信时取第一封非空信；都没有返回 null。 */
    private static GoodnightLetter.Letter firstLetter(GoodnightLetter.Spec spec) {
        var letters = spec.getLetters();
        if (letters == null || letters.isEmpty()) {
            return null;
        }
        GoodnightLetter.Letter firstNonNull = null;
        for (var l : letters) {
            if (l == null) {
                continue;
            }
            if (l.isEnabled()) {
                return l;
            }
            if (firstNonNull == null) {
                firstNonNull = l;
            }
        }
        return firstNonNull;
    }

    /** 按任务当前内容发一封测试邮件到运营指定的邮箱（不落库、不改任务状态）。 */
    private Mono<ServerResponse> testLetter(ServerRequest request) {
        var name = request.pathVariable("name");
        return extensionClient.fetch(GoodnightLetter.class, name)
            .map(this::hydrateSafe)
            .flatMap(letter -> request.bodyToMono(LetterTestRequest.class)
                .defaultIfEmpty(new LetterTestRequest(null, null, null))
                .flatMap(body -> {
                    var spec = letter.getSpec();
                    if (spec == null) {
                        return Mono.just(false);
                    }
                    // 测试也要看第一封信的真实内容，而不是后台已隐藏的任务级兜底正文。
                    var first = spec.getLetters() == null ? null : spec.getLetters().stream()
                        .filter(l -> l != null && l.isEnabled())
                        .findFirst().orElse(null);
                    var previewSubject = spec.getMailSubject();
                    var previewBody = spec.getMailBody();
                    if (first != null) {
                        if (first.getTitle() != null && !first.getTitle().isBlank()) {
                            previewSubject = first.getTitle();
                        } else if (first.getSubject() != null && !first.getSubject().isBlank()) {
                            previewSubject = first.getSubject();
                        }
                        if (first.getBody() != null && !first.getBody().isBlank()) {
                            previewBody = first.getBody();
                        }
                    }
                    final String testSubject = previewSubject;
                    final String testBody = previewBody;
                    return mailService.sendLetterTest(body.email(), body.school(), body.name(),
                        testSubject, testBody, spec.isHtml(), spec.isDedicatedSender());
                }))
            .flatMap(ok -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new OkView(Boolean.TRUE.equals(ok))))
            .switchIfEmpty(ServerResponse.status(404).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("任务不存在")));
    }

    private Mono<ServerResponse> previewLetter(ServerRequest request) {
        var name = request.pathVariable("name");
        return extensionClient.fetch(GoodnightLetter.class, name)
            .map(this::hydrateSafe)
            .flatMap(executor::preview)
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(view))
            .switchIfEmpty(ServerResponse.status(404).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("任务不存在")));
    }

    /**
     * 上传 HTML/TXT 文件正文：解析后写入任务，并把任务切到「独立 SMTP、禁止回落 Halo」。
     * 按内容识别 HTML（.txt 里也可能是 HTML），纯文本才按行转成 <p>；含标记时原样保留。
     */
    private Mono<ServerResponse> uploadLetterBody(ServerRequest request) {
        var name = request.pathVariable("name");
        return request.bodyToMono(BodyUploadRequest.class)
            .flatMap(body -> extensionClient.fetch(GoodnightLetter.class, name)
                .flatMap(letter -> {
                    var spec = letter.getSpec();
                    if (spec == null) {
                        return Mono.error(new IllegalArgumentException("任务配置为空"));
                    }
                    var fileName = body.fileName() == null ? "" : body.fileName().trim();
                    requireAllowedUploadName(fileName);
                    var raw = body.content() == null ? "" : body.content();
                    if (raw.length() > MAX_UPLOAD_CHARS) {
                        return Mono.error(new IllegalArgumentException("正文超过上传大小上限"));
                    }
                    var parsed = parseUploadedBody(fileName, raw);
                    spec.setMailBody(parsed);
                    spec.setHtml(true);
                    spec.setBodySource("upload");
                    spec.setUploadedFileName(fileName);
                    spec.setDedicatedSender(true);
                    // 同步写进第一封启用信：发信实际读第一封信的正文，不能只改任务级旧字段
                    var letters = spec.getLetters();
                    if (letters == null) {
                        letters = new java.util.ArrayList<>();
                        spec.setLetters(letters);
                    }
                    GoodnightLetter.Letter target = null;
                    for (var l : letters) {
                        if (l != null && l.isEnabled()) {
                            target = l;
                            break;
                        }
                    }
                    if (target == null) {
                        target = firstLetter(spec);
                    }
                    if (target == null) {
                        target = new GoodnightLetter.Letter();
                        target.setEnabled(true);
                        letters.add(0, target);
                    }
                    target.setBody(parsed);
                    target.setUploadedFileName(fileName);
                    return offloadAsync(letter)
                        .flatMap(extensionClient::update)
                        .flatMap(updated -> {
                            executor.invalidatePreviewCache();
                            return Mono.just(new BodyUploadView(fileName, parsed.length(), true));
                        });
                }))
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(view))
            .switchIfEmpty(ServerResponse.status(404).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("任务不存在")))
            .onErrorResume(IllegalArgumentException.class, error -> ServerResponse.badRequest()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage(error.getMessage() == null ? "上传正文失败" : error.getMessage())));
    }

    /** 上传后立即试发：admin + support 两封，返回各自是否发出（仅表示投递到 SMTP，不代表对方已收到）。 */
    private Mono<ServerResponse> testUploadedBody(ServerRequest request) {
        var name = request.pathVariable("name");
        return extensionClient.fetch(GoodnightLetter.class, name)
            .map(this::hydrateSafe)
            .flatMap(letter -> {
                var spec = letter.getSpec();
                if (spec == null) {
                    return Mono.just(new UploadTestView(false, false));
                }
                var dedicated = spec.isDedicatedSender();
                var subject = spec.getMailSubject();
                var body = spec.getMailBody();
                var html = spec.isHtml();
                return mailService.sendLetterTest("admin@nucma.cn", null, "管理员",
                        subject, body, html, dedicated)
                    .flatMap(adminOk -> mailService.sendLetterTest("support@nucma.cn", null, "运维",
                            subject, body, html, dedicated)
                        .map(supportOk -> new UploadTestView(adminOk, supportOk)));
            })
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(view))
            .switchIfEmpty(ServerResponse.status(404).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("任务不存在")));
    }

    /** 切换上传正文的通道：halo=允许回落 Halo 通知中心；close=关闭本次发信并回到手填。 */
    private Mono<ServerResponse> setUploadedChannel(ServerRequest request) {
        var name = request.pathVariable("name");
        return request.bodyToMono(ChannelRequest.class)
            .flatMap(body -> extensionClient.fetch(GoodnightLetter.class, name)
                .flatMap(letter -> {
                    var spec = letter.getSpec();
                    if (spec == null) {
                        return Mono.error(new IllegalArgumentException("任务配置为空"));
                    }
                    var mode = body.mode() == null ? "" : body.mode().trim();
                    if ("halo".equalsIgnoreCase(mode)) {
                        spec.setDedicatedSender(false);
                    } else if ("close".equalsIgnoreCase(mode)) {
                        spec.setEnabled(false);
                        spec.setDedicatedSender(false);
                        spec.setBodySource("manual");
                    } else {
                        return Mono.error(new IllegalArgumentException("未知通道模式：" + mode));
                    }
                    return offloadAsync(letter)
                        .flatMap(extensionClient::update)
                        .doOnSuccess(updated -> executor.invalidatePreviewCache())
                        .thenReturn(true);
                }))
            .flatMap(ok -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new OkView(true)))
            .switchIfEmpty(ServerResponse.status(404).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("任务不存在")));
    }

    /** 立即发送这条定时信：按任务当前配置发一次，随后取消定时并标记已发送。 */
    private Mono<ServerResponse> sendLetterNow(ServerRequest request) {
        var name = request.pathVariable("name");
        // 与 MCP send_letter_now 共用占用-发送-写回流程，避免两条入口重复群发
        return new GoodnightManualSendService(client, bodyStore, executor, resendService).sendNow(name)
            .map(result -> new SendResultView(result.sent(), result.failed(), result.total()))
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(view))
            .onErrorResume(IllegalStateException.class, error -> ServerResponse.status(409)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage(error.getMessage() == null ? "任务状态冲突" : error.getMessage())))
            .onErrorResume(IllegalArgumentException.class, error -> ServerResponse.badRequest()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage(error.getMessage() == null ? "任务不存在" : error.getMessage())))
            .onErrorResume(error -> ServerResponse.status(500)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("发送失败，请稍后重试")));
    }

    /**
     * 解析上传正文：先去 UTF-8 BOM，再按「内容」判断格式，不只看扩展名。
     * 用户给的 .txt 有可能是从 .html 改后缀来的，只要里面有 HTML 标记就按 HTML 原样保留；
     * 纯文本才逐行转义并包成 <p>。
     */
    private static long countUtf16CharsFile(Path path) throws java.io.IOException {
        char[] buf = new char[32 * 1024];
        long count = 0;
        try (var r = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            int n;
            while ((n = r.read(buf)) != -1) {
                count += n;
            }
        }
        return count;
    }

    /** 流式把纯文本逐行转成 <p>...</p> HTML（与 parseUploadedBody 规则一致，不把整篇读成字符串）。 */
    private static void writePlainTextHtmlFile(Path inPath, Path outPath) throws java.io.IOException {
        try (var r = Files.newBufferedReader(inPath, StandardCharsets.UTF_8);
             var w = new java.io.BufferedWriter(
                 new java.io.OutputStreamWriter(Files.newOutputStream(outPath), StandardCharsets.UTF_8), 32 * 1024)) {
            String line = r.readLine();
            if (line != null && line.startsWith("\uFEFF")) {
                line = line.substring(1);
            }
            while (line != null) {
                String safe = line.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
                w.write("<p>");
                w.write(safe.isEmpty() ? "<br>" : safe);
                w.write("</p>");
                line = r.readLine();
            }
        }
    }

    private static String parseUploadedBody(String fileName, String raw) {
        var text = raw.startsWith("\uFEFF") ? raw.substring(1) : raw;
        if (isHtmlContent(text)) {
            return text;
        }
        var out = new StringBuilder();
        for (var line : text.split("\\R", -1)) {
            var safe = line.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
            out.append("<p>").append(safe.isEmpty() ? "<br>" : safe).append("</p>");
        }
        return out.toString();
    }

    /** 内容级 HTML 识别：doctype/html/head/body/常见块级或内联标签/注释/实体。 */
    private static boolean isHtmlContent(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        var head = text.substring(0, Math.min(600, text.length())).toLowerCase(java.util.Locale.ROOT);
        if (head.contains("<!doctype html") || head.contains("<html") || head.contains("<head")
            || head.contains("<body") || head.contains("<!--")) {
            return true;
        }
        var htmlTags = java.util.List.of("<div", "<p", "<br", "<h1", "<h2", "<h3", "<h4", "<h5",
            "<h6", "<ul", "<ol", "<li", "<table", "<tr", "<td", "<img", "<a ", "<a>",
            "<span", "<strong", "<b>", "<em", "<style", "<section", "<article", "<center");
        for (var tag : htmlTags) {
            if (text.toLowerCase(java.util.Locale.ROOT).contains(tag)) {
                return true;
            }
        }
        return text.contains("&nbsp;") || text.contains("&lt;") || text.contains("&gt;")
            || text.contains("&amp;");
    }

    /** 删除一条任务。 */
    private Mono<ServerResponse> deleteLetter(ServerRequest request) {
        var name = request.pathVariable("name");
        return extensionClient.fetch(GoodnightLetter.class, name)
            .flatMap(letter -> extensionClient.delete(letter)
                .doOnSuccess(v -> executor.invalidatePreviewCache()))
            .then(ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new OkView(true)))
            .switchIfEmpty(ServerResponse.status(404).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("任务不存在")));
    }

    /** 候补名单：独立存储，不混进报名列表。 */
    private Mono<ServerResponse> listWaitlist(ServerRequest request) {
        return extensionClient.listAll(GoodnightWaitlist.class, null, Sort.unsorted())
            .map(item -> {
                var spec = item.getSpec();
                return new WaitlistView(item.getMetadata() == null ? "" : item.getMetadata().getName(),
                    spec == null ? "" : nz(spec.getEmail()),
                    spec == null ? "" : nz(spec.getCreatedAt()),
                    spec == null ? "" : nz(spec.getSource()),
                    // HALO-021：统一 verified=null 口径（存量按已确认），仅 FALSE 表示待确认
                    Boolean.FALSE.equals(spec == null ? null : spec.getVerified()));
            })
            .collectList()
            .flatMap(list -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(list));
    }

    private Mono<ServerResponse> deleteWaitlist(ServerRequest request) {
        var name = request.pathVariable("name");
        return extensionClient.fetch(GoodnightWaitlist.class, name)
            .flatMap(extensionClient::delete)
            .then(ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new OkView(true)))
            .switchIfEmpty(ServerResponse.status(404).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("候补记录不存在")));
    }

    private Mono<ServerResponse> exportWaitlistCsv(ServerRequest request) {
        // 默认只导已确认邮箱（HALO-021）；传 ?all=true 可导出全量并带「已确认」列区分
        boolean includeUnverified = Boolean.parseBoolean(request.queryParam("all").orElse("false"));
        return extensionClient.listAll(GoodnightWaitlist.class, null, Sort.unsorted()).collectList()
            .map(items -> {
                var sb = new StringBuilder();
                sb.append('\ufeff');
                sb.append("邮箱,登记时间,来源,已确认\n");
                for (var item : items) {
                    var spec = item.getSpec();
                    if (spec == null) continue;
                    boolean verified = !Boolean.FALSE.equals(spec.getVerified());
                    if (!includeUnverified && !verified) continue;
                    sb.append(csv(spec.getEmail())).append(',')
                        .append(csv(spec.getCreatedAt())).append(',')
                        .append(csv(spec.getSource())).append(',')
                        .append(verified ? "是" : "否").append('\n');
                }
                return sb.toString();
            })
            .flatMap(body -> ServerResponse.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=goodnight-waitlist.csv")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .bodyValue(body));
    }

    /** 手动群发候补通知：按邮箱去重，沿用插件 SMTP / Halo 回退链路，不写报名状态。 */
    private Mono<ServerResponse> sendWaitlist(ServerRequest request) {
        return request.bodyToMono(WaitlistSendRequest.class)
            .flatMap(body -> extensionClient.listAll(GoodnightWaitlist.class, null, Sort.unsorted())
                .collectList()
                .flatMap(items -> {
                    var emails = new java.util.LinkedHashSet<String>();
                    for (var item : items) {
                        var spec = item.getSpec();
                        if (spec == null || spec.getEmail() == null || spec.getEmail().isBlank()) continue;
                        // 未点击确认链接的新登记邮箱不进入可群发名单；null=升级前存量按已确认处理
                        if (Boolean.FALSE.equals(spec.getVerified())) continue;
                        emails.add(spec.getEmail().trim().toLowerCase(java.util.Locale.ROOT));
                    }
                    if (emails.isEmpty()) {
                        return Mono.just(new SendResultView(0, 0, 0));
                    }
                    var signups = emails.stream().map(email -> {
                        var signup = new Signup();
                        var spec = new Signup.SignupSpec();
                        spec.setEmail(email);
                        spec.setNickname("同学");
                        signup.setSpec(spec);
                        return signup;
                    }).toList();
                    return mailService.sendBatch(signups,
                            body.subject() == null || body.subject().isBlank()
                                ? "晚安计划下一轮报名开放通知" : body.subject().trim(),
                            body.body() == null ? "" : body.body(),
                            Boolean.TRUE.equals(body.html()))
                        .map(result -> new SendResultView(result.sent(), result.failed(), emails.size()));
                }))
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(view));
    }

    /**
     * 服务端全量搜索与分页：关键词覆盖称呼/邮箱/学校/校墙，状态精确匹配。
     * Halo 通用 CRD 列表只能按页返回且无子串搜索，分页筛选由服务端基于全量快照完成，
     * 避免前端「搜索只覆盖当前页」的误导（HALO-041）。
     */
    private Mono<ServerResponse> searchSignups(ServerRequest request) {
        var keyword = nz(request.queryParam("keyword").orElse("")).trim().toLowerCase(java.util.Locale.ROOT);
        var status = nz(request.queryParam("status").orElse("")).trim().toUpperCase(java.util.Locale.ROOT);
        int page;
        int size;
        try {
            page = Math.max(0, Integer.parseInt(request.queryParam("page").orElse("0")));
            size = Math.min(200, Math.max(1, Integer.parseInt(request.queryParam("size").orElse("20"))));
        } catch (NumberFormatException e) {
            return ServerResponse.badRequest().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("分页参数无效"));
        }
        // 走 Halo 索引查询 + DB 分页：countBy/listBy，不再全表 listAll（HALO-025/291）
        var options = searchOptions(keyword, status);
        // HALO-240：稳定按 metadata.name 排序，并发增删时分页不重不漏；total 与页同源
        return Mono.zip(
                extensionClient.countBy(Signup.class, options).defaultIfEmpty(0L),
                extensionClient.listBy(Signup.class, options,
                        PageRequestImpl.of(page, size, Sort.by(Sort.Order.asc("metadata.name"))))
                    .map(result -> result.getItems()))
            .map(tuple -> new SignupSearchView(tuple.getT2(), tuple.getT1(), page, size))
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(view));
    }

    private static run.halo.app.extension.ListOptions searchOptions(String keyword, String status) {
        var builder = run.halo.app.extension.ListOptions.builder();
        if (!status.isEmpty()) {
            builder.andQuery(Queries.equal("spec.status", status));
        }
        if (!keyword.isEmpty()) {
            var lower = keyword.toLowerCase(java.util.Locale.ROOT);
            builder.andQuery(Queries.or(
                Queries.contains("spec.nickname", lower),
                Queries.contains("spec.email", lower),
                Queries.contains("spec.school", lower),
                Queries.contains("spec.wall", lower)));
        }
        return builder.build();
    }

    /**
     * 定向选项服务端联想（HALO-041/025）：单次流式扫描、按关键词匹配并去重限条，
     * 不再把全量报名列表一次性塞进浏览器。
     */
    private Mono<ServerResponse> suggestSignupValues(ServerRequest request) {
        var field = nz(request.queryParam("field").orElse("email")).trim().toLowerCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("email", "school", "wall", "nickname").contains(field)) {
            return ServerResponse.badRequest().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("field 参数无效"));
        }
        var keyword = nz(request.queryParam("keyword").orElse("")).trim().toLowerCase(java.util.Locale.ROOT);
        int limit;
        try {
            limit = Math.min(100, Math.max(1, Integer.parseInt(request.queryParam("limit").orElse("50"))));
        } catch (NumberFormatException e) {
            return ServerResponse.badRequest().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("limit 参数无效"));
        }
        // HALO-291：索引 contains 支持中间子串，按字段升序 DB 分页直到去重后凑满 limit 才截断
        var indexField = "spec." + field;
        var query = keyword.isEmpty()
            ? Queries.all(indexField)
            : Queries.contains(indexField, keyword);
        var options = run.halo.app.extension.ListOptions.builder().andQuery(query).build();
        return collectSuggestValues(options, indexField, field, 0, 100, limit,
                new java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER))
            .map(values -> new SuggestView(new java.util.ArrayList<>(values).stream().limit(limit).toList()))
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(view));
    }

    private Mono<java.util.TreeSet<String>> collectSuggestValues(
        run.halo.app.extension.ListOptions options, String indexField, String field,
        int page, int pageSize, int limit, java.util.TreeSet<String> values) {
        if (values.size() >= limit || page >= 50) {
            return Mono.just(values);
        }
        return extensionClient.listBy(Signup.class, options,
                PageRequestImpl.of(page, pageSize, Sort.by(Sort.Order.asc(indexField))))
            .map(result -> result.getItems())
            .flatMap(items -> {
                for (var s : items) {
                    var spec = s.getSpec();
                    if (spec == null) continue;
                    String value = switch (field) {
                        case "email" -> nz(spec.getEmail());
                        case "school" -> nz(spec.getSchool());
                        case "wall" -> nz(spec.getWall());
                        case "nickname" -> nz(spec.getNickname());
                        default -> "";
                    };
                    if (!value.isEmpty()) values.add(value);
                }
                if (items.size() < pageSize) {
                    return Mono.just(values);
                }
                return collectSuggestValues(options, indexField, field, page + 1, pageSize, limit, values);
            });
    }

    public record SuggestView(java.util.List<String> values) {}

    private Mono<ServerResponse> exportCsv(ServerRequest request) {
        return signupService.listAllForExport()
            .map(signups -> {
                var sb = new StringBuilder();
                sb.append('\ufeff'); // UTF-8 BOM，Excel 打开中文不乱码
                sb.append("邮箱,称呼,学校,校墙,晚安内容,状态,提交时间,发信时间,IP,省份,城市,入选交换,设备标识\n");
                for (var signup : signups) {
                    var spec = signup.getSpec();
                    if (spec == null) {
                        continue;
                    }
                    sb.append(csv(spec.getEmail())).append(',')
                        .append(csv(spec.getNickname())).append(',')
                        .append(csv(spec.getSchool())).append(',')
                        .append(csv(spec.getWall())).append(',')
                        .append(csv(spec.getWish())).append(',')
                        .append(csv(statusText(spec.getStatus()))).append(',')
                        .append(csv(formatTime(signup.getMetadata().getCreationTimestamp())))
                        .append(',').append(csv(spec.getSentAt())).append(',')
                        .append(csv(spec.getIp())).append(',')
                        .append(csv(spec.getProvince())).append(',')
                        .append(csv(spec.getCity())).append(',')
                        .append(Boolean.TRUE.equals(spec.getExchangeSelected()) ? "是" : "否").append(',')
                        .append(csv(spec.getDeviceId())).append('\n');
                }
                return sb.toString();
            })
            .flatMap(csv -> ServerResponse.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                    "attachment; filename=goodnight-signups.csv")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .bodyValue(csv));
    }

    private Mono<ServerResponse> testMail(ServerRequest request) {
        return request.bodyToMono(TestMailRequest.class)
            .flatMap(body -> mailService.sendTest(body.email(), body.school()))
            .flatMap(ok -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new OkView(Boolean.TRUE.equals(ok))));
    }

    private Mono<ServerResponse> getMailboxStatus(ServerRequest request) {
        return mailboxCleanupService.viewAsync()
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(view));
    }

    private Mono<ServerResponse> getMailboxMessages(ServerRequest request) {
        String accountId = request.queryParam("accountId").orElse("");
        int limit = request.queryParam("limit")
            .map(s -> {
                try {
                    return Integer.parseInt(s);
                } catch (Exception e) {
                    return 200;
                }
            })
            .orElse(200);
        String sort = request.queryParam("sort").orElse("oldest");
        return mailboxCleanupService.listMessages(accountId, limit, sort)
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(view));
    }

    private Mono<ServerResponse> deleteMailboxMessages(ServerRequest request) {
        return request.bodyToMono(MailboxCleanupService.MailboxDeleteBody.class)
            .flatMap(body -> mailboxCleanupService.deleteSelectedMessages(body.accountId(), body.items()))
            .flatMap(result -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(result))
            .switchIfEmpty(ServerResponse.badRequest().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("请求体不能为空")));
    }

    private Mono<ServerResponse> triggerMailboxCleanup(ServerRequest request) {
        return request.bodyToMono(MailboxCleanupRequest.class)
            .defaultIfEmpty(new MailboxCleanupRequest(null, false))
            .onErrorReturn(new MailboxCleanupRequest(null, false))
            .flatMap(body -> {
                boolean force = Boolean.TRUE.equals(body.force());
                String accountId = body.accountId() == null ? null : body.accountId().trim();
                if (accountId != null && accountId.isEmpty()) {
                    accountId = null;
                }
                var started = mailboxCleanupService.triggerAsync(force, accountId);
                var message = started
                    ? (force ? "已开始手动清理，完成后自动刷新" : "已开始检查，请稍候刷新状态")
                    : "正在检查中，请稍候";
                return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new MailboxTriggerView(started, message));
            });
    }

    /** 后台：给指定已报名者单独发一封邮件（主题与正文由操作者填写）。 */
    private Mono<ServerResponse> mailToSignup(ServerRequest request) {
        return request.bodyToMono(SignupMailRequest.class)
            .flatMap(body -> extensionClient.fetch(Signup.class, body.signupName())
                .flatMap(signup -> receiptMailService.sendRaw(
                    signup.getSpec() == null ? null : signup.getSpec().getEmail(),
                    signup.getSpec() == null ? null : signup.getSpec().getSchool(),
                    body.subject(), body.html()))
                .flatMap(ok -> ok
                    ? ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(new OkView(true))
                    : ServerResponse.status(503).contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(new OkView(false))))
            .switchIfEmpty(ServerResponse.status(404).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new OkView(false)));
    }

    /** 敏感凭据回显掩码：非明文，避免 GET /settings 把授权码、SMTP 密码、签名密钥泄露出去。 */
    private static final String CONSOLE_CODE_MASK = "******";

    private Mono<ServerResponse> getSettings(ServerRequest request) {
        return settingStore.get()
            .map(cfg -> {
                // 文案补齐默认值，后台打开即可看到全部可编辑项
                cfg.setTexts(GoodnightTexts.merge(cfg.getTexts()));
                // 敏感字段只回显掩码（保存时收到掩码会保留原值）
                if (cfg.getConsoleCode() != null && !cfg.getConsoleCode().isEmpty()) {
                    cfg.setConsoleCode(CONSOLE_CODE_MASK);
                }
                if (cfg.getUnsubscribeSecret() != null && !cfg.getUnsubscribeSecret().isEmpty()) {
                    cfg.setUnsubscribeSecret(CONSOLE_CODE_MASK);
                }
                if (cfg.getMailAccounts() != null) {
                    for (var account : cfg.getMailAccounts()) {
                        if (account.getPassword() != null && !account.getPassword().isEmpty()) {
                            account.setPassword(CONSOLE_CODE_MASK);
                        }
                    }
                }
                return cfg;
            })
            .flatMap(cfg -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(cfg));
    }

    private Mono<ServerResponse> saveSettings(ServerRequest request) {
        return request.bodyToMono(GoodnightSetting.BasicConfig.class)
            .flatMap(incoming -> {
                var code = incoming.getConsoleCode() == null ? "" : incoming.getConsoleCode().trim();
                if (!code.isEmpty() && !CONSOLE_CODE_MASK.equals(code) && code.length() < 8) {
                    return Mono.error(new IllegalArgumentException("发信台授权码至少 8 位"));
                }
                if (incoming.getMailAccounts() != null) {
                    for (var account : incoming.getMailAccounts()) {
                        if (account == null) {
                            continue;
                        }
                        var host = account.getHost() == null ? "" : account.getHost().trim();
                        if (!host.isEmpty() && !host.matches("[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?")) {
                            return Mono.error(new IllegalArgumentException("SMTP 服务器地址格式无效"));
                        }
                        if (account.getPort() < 1 || account.getPort() > 65535) {
                            return Mono.error(new IllegalArgumentException("SMTP 端口需在 1-65535 之间"));
                        }
                    }
                }
                boolean hasMask = CONSOLE_CODE_MASK.equals(incoming.getConsoleCode())
                    || CONSOLE_CODE_MASK.equals(incoming.getUnsubscribeSecret())
                    || (incoming.getMailAccounts() != null && incoming.getMailAccounts().stream()
                        .anyMatch(a -> CONSOLE_CODE_MASK.equals(a.getPassword())));
                if (!hasMask) {
                    return Mono.just(incoming);
                }
                // 前端回显的是掩码：原样保留已存凭据，避免"改别的字段顺手清空口令/密钥"。
                return settingStore.get()
                    .map(old -> {
                        if (CONSOLE_CODE_MASK.equals(incoming.getConsoleCode())) {
                            incoming.setConsoleCode(old.getConsoleCode());
                        }
                        if (CONSOLE_CODE_MASK.equals(incoming.getUnsubscribeSecret())) {
                            incoming.setUnsubscribeSecret(old.getUnsubscribeSecret());
                        }
                        if (incoming.getMailAccounts() != null && old.getMailAccounts() != null) {
                            var oldPasswords = new java.util.HashMap<String, String>();
                            for (var acc : old.getMailAccounts()) {
                                if (acc.getId() != null) {
                                    oldPasswords.put(acc.getId(), acc.getPassword());
                                }
                            }
                            for (var acc : incoming.getMailAccounts()) {
                                if (CONSOLE_CODE_MASK.equals(acc.getPassword())) {
                                    acc.setPassword(oldPasswords.get(acc.getId()));
                                }
                            }
                        }
                        return incoming;
                    });
            })
            .flatMap(incoming -> settingStore.get()
                .map(old -> new Object[]{incoming, old})
                // 授权码变更后立即吊销所有已登录的发信台会话，旧码签发的 token 不再可用
                .flatMap(pair -> {
                    var next = (GoodnightSetting.BasicConfig) pair[0];
                    var old = (GoodnightSetting.BasicConfig) pair[1];
                    var codeChanged = next.getConsoleCode() != null && old.getConsoleCode() != null
                        && !next.getConsoleCode().equals(old.getConsoleCode());
                    return settingStore.save(next)
                        .doOnSuccess(saved -> {
                            if (codeChanged) {
                                GoodnightConsoleEndpoint.revokeAllSessions();
                            }
                        });
                }))
            .flatMap(cfg -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new OkView(true)))
            .onErrorResume(IllegalArgumentException.class, error -> ServerResponse.badRequest()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage(error.getMessage() == null ? "设置无效" : error.getMessage())));
    }

    private Mono<ServerResponse> getTextLabels(ServerRequest request) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
            .bodyValue(GoodnightTexts.labels());
    }

    private Mono<ServerResponse> getTextDefaults(ServerRequest request) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
            .bodyValue(GoodnightTexts.defaults());
    }


    /* ---------- 发信统计 ---------- */

    /** 清空发信统计：只删 SendRecord，不动报名、名额和候补名单。 */
    private Mono<ServerResponse> clearSendStats(ServerRequest request) {
        return extensionClient.listAll(SendRecord.class, null, Sort.unsorted())
            .concatMap(extensionClient::delete)
            .then()
            .doOnSuccess(v -> statsCache.set(null))
            .then(ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new OkView(true)));
    }

    private Mono<ServerResponse> listFailureCandidates(ServerRequest request) {
        var sourceType = request.queryParam("sourceType").orElse("letter");
        var letterName = request.queryParam("letterName").orElse("");
        var includeAll = request.queryParam("includeAll")
            .map(v -> "true".equalsIgnoreCase(v) || "1".equals(v)).orElse(false);
        return resendService.listFailures(sourceType, letterName, includeAll)
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(view))
            .onErrorResume(error -> {
                log.warn("查询失败补发名单异常: {}", error.toString());
                return ServerResponse.status(500).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorMessage("读取失败名单失败，请稍后重试"));
            });
    }

    private Mono<ServerResponse> startResendFailures(ServerRequest request) {
        return request.bodyToMono(GoodnightResendService.ResendRequest.class)
            .flatMap(resendService::start)
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(view))
            .onErrorResume(IllegalStateException.class, error -> ServerResponse.status(409)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage(error.getMessage() == null ? "补发任务状态冲突" : error.getMessage())))
            .onErrorResume(IllegalArgumentException.class, error -> ServerResponse.badRequest()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage(error.getMessage() == null ? "补发参数无效" : error.getMessage())))
            .onErrorResume(error -> {
                log.warn("启动失败补发异常: {}", error.toString());
                return ServerResponse.status(500).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ErrorMessage("启动补发失败，请查看插件日志"));
            });
    }

    private Mono<ServerResponse> getResendProgress(ServerRequest request) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
            .bodyValue(resendService.progress());
    }

    private Mono<ServerResponse> cancelResendFailures(ServerRequest request) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
            .bodyValue(resendService.cancel());
    }

    private Mono<ServerResponse> exportFailuresCsv(ServerRequest request) {
        var options = run.halo.app.extension.ListOptions.builder()
            .andQuery(Queries.equal("spec.success", false))
            .build();
        return pagedAll(SendRecord.class, options).collectList()
            .map(records -> {
                var sb = new StringBuilder();
                sb.append('\ufeff');
                sb.append("邮箱,称呼,学校,任务,主题,信件,时间\n");
                for (var record : records) {
                    var spec = record.getSpec();
                    if (spec == null || spec.isSuccess()) continue;
                    sb.append(csv(spec.getEmail())).append(',')
                        .append(csv(spec.getNickname())).append(',')
                        .append(csv(spec.getSchool())).append(',')
                        .append(csv(spec.getTaskName())).append(',')
                        .append(csv(spec.getSubject())).append(',')
                        .append(csv(spec.getLetterTitle())).append(',')
                        .append(csv(spec.getSentAt())).append('\n');
                }
                return sb.toString();
            })
            .flatMap(csv -> ServerResponse.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                    "attachment; filename=goodnight-failures.csv")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .bodyValue(csv));
    }

    /** 统计聚合短缓存：大名单下重复刷新不再反复全量聚合（HALO-025）。 */
    private static final long STATS_CACHE_TTL_MS = 30_000L;
    private record CachedStats(StatsView view, long expiresAt) {}
    private final java.util.concurrent.atomic.AtomicReference<CachedStats> statsCache =
        new java.util.concurrent.atomic.AtomicReference<>();

    /** 按 Halo DB 分页逐页读取，替代 listAll 全表流式扫描（HALO-025）。 */
    private <E extends run.halo.app.extension.Extension> Flux<E> pagedAll(Class<E> type) {
        return pagedAll(type, null);
    }

    private <E extends run.halo.app.extension.Extension> Flux<E> pagedAll(
        Class<E> type, run.halo.app.extension.ListOptions options) {
        int pageSize = 500;
        return extensionClient.countBy(type, options)
            .flatMapMany(total -> {
                int pages = (int) Math.min(Integer.MAX_VALUE, (total + pageSize - 1) / pageSize);
                return Flux.range(0, pages)
                    .concatMap(page -> extensionClient.listBy(type, options,
                            PageRequestImpl.of(page, pageSize, Sort.unsorted()))
                        .flatMapMany(result -> Flux.fromIterable(result.getItems())));
            });
    }

    private Mono<ServerResponse> getSendStats(ServerRequest request) {
        var cached = statsCache.get();
        if (cached != null && cached.expiresAt() > System.currentTimeMillis()) {
            return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(cached.view());
        }
        var acc = new SendStatsAccumulator();
        return pagedAll(Signup.class)
            .doOnNext(acc::addSignup)
            .thenMany(pagedAll(SendRecord.class))
            .doOnNext(acc::addRecord)
            .then(Mono.fromSupplier(acc::view))
            .doOnNext(view -> statsCache.set(new CachedStats(view,
                System.currentTimeMillis() + STATS_CACHE_TTL_MS)))
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(view));
    }

    /** 发信统计流式累加器：结构与原先 collectList 后计算的口径完全一致。 */
    private static final class SendStatsAccumulator {
        private final java.util.Map<String, Integer> byDay = new java.util.LinkedHashMap<>();
        private final java.util.Map<String, Integer> byUser = new java.util.LinkedHashMap<>();
        private final java.util.Map<String, String> emailSchool = new java.util.LinkedHashMap<>();
        private final java.util.Map<String, Integer> signupCount = new java.util.LinkedHashMap<>();
        private final java.util.Map<String, java.util.Set<String>> successEmailsBySchool =
            new java.util.LinkedHashMap<>();
        private final java.util.Set<String> allSuccessEmails = new java.util.HashSet<>();
        private int totalFailed;
        private int totalRecords;

        void addSignup(Signup signup) {
            var spec = signup.getSpec();
            if (spec == null) return;
            var school = nz(spec.getSchool());
            if (school.isEmpty()) return;
            signupCount.merge(school, 1, Integer::sum);
            var email = lower(spec.getEmail());
            if (!email.isEmpty()) emailSchool.putIfAbsent(email, school);
        }

        void addRecord(SendRecord record) {
            var s = record.getSpec();
            if (s == null) return;
            totalRecords++;
            if (s.isSuccess()) {
                var email = lower(s.getEmail());
                if (!email.isEmpty()) allSuccessEmails.add(email);
                var school = nz(s.getSchool());
                if (school.isEmpty()) school = emailSchool.getOrDefault(email, "");
                if (!school.isEmpty() && !email.isEmpty()) {
                    successEmailsBySchool.computeIfAbsent(school, k -> new java.util.HashSet<>())
                        .add(email);
                }
                var day = s.getSentAt() == null || s.getSentAt().length() < 10
                    ? "" : s.getSentAt().substring(0, 10);
                byDay.merge(day, 1, Integer::sum);
                var key = nz(s.getNickname()) + " <" + nz(s.getEmail()) + ">";
                byUser.merge(key, 1, Integer::sum);
            } else {
                totalFailed++;
            }
        }

        StatsView view() {
            var days = byDay.entrySet().stream()
                .sorted(java.util.Comparator.<java.util.Map.Entry<String, Integer>, String>comparing(
                    e -> e.getKey()).reversed())
                .map(e -> new DayStat(e.getKey(), e.getValue()))
                .toList();
            var users = byUser.entrySet().stream()
                .sorted(java.util.Comparator.<java.util.Map.Entry<String, Integer>, Integer>comparing(
                    e -> e.getValue()).reversed())
                .map(e -> new UserStat(e.getKey(), e.getValue()))
                .toList();
            var successBySchool = new java.util.LinkedHashMap<String, Integer>();
            successEmailsBySchool.forEach((k, v) -> successBySchool.put(k, v.size()));
            int totalSent = allSuccessEmails.size();
            var schoolNames = new java.util.LinkedHashSet<String>();
            schoolNames.addAll(signupCount.keySet());
            schoolNames.addAll(successBySchool.keySet());
            var bySchool = schoolNames.stream().map(school -> new SchoolStatView(school,
                    signupCount.getOrDefault(school, 0),
                    successBySchool.getOrDefault(school, 0)))
                .sorted(java.util.Comparator.<SchoolStatView, String>comparing(SchoolStatView::school))
                .toList();
            return new StatsView(totalSent, totalFailed, totalRecords, days, users, bySchool);
        }
    }

    /**
     * 统计成员明细（manage 专属，按学校分页懒加载）：view 只能拿聚合统计，无法批量窃取邮箱/昵称 PII。
     * 单遍流式扫描同时累计总数与当前页，避免双遍全表（HALO-233/015/149/025）。
     */
    private Mono<ServerResponse> getStatsMembers(ServerRequest request) {
        var school = nz(request.queryParam("school").orElse("")).trim();
        int page;
        int size;
        try {
            page = Math.max(0, Integer.parseInt(request.queryParam("page").orElse("0")));
            size = Math.min(200, Math.max(1, Integer.parseInt(request.queryParam("size").orElse("200"))));
        } catch (NumberFormatException e) {
            return ServerResponse.badRequest().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("分页参数无效"));
        }
        // HALO-025：total 与可展示行口径一致（只统计有学校+邮箱的索引行），稳定按 metadata.name 排序
        var builder = run.halo.app.extension.ListOptions.builder()
            .andQuery(Queries.all("spec.school"))
            .andQuery(Queries.all("spec.email"));
        if (!school.isEmpty()) {
            builder.andQuery(Queries.equal("spec.school", school.toLowerCase(java.util.Locale.ROOT)));
        }
        var options = builder.build();
        return Mono.zip(
                extensionClient.countBy(Signup.class, options).defaultIfEmpty(0L),
                extensionClient.listBy(Signup.class, options,
                        PageRequestImpl.of(page, size, Sort.by(Sort.Order.asc("metadata.name"))))
                    .map(result -> result.getItems()))
            .map(tuple -> new StatsMembersView(
                tuple.getT2().stream()
                    .map(MemberPageAccumulator::toView)
                    .filter(java.util.Objects::nonNull)
                    .toList(),
                tuple.getT1(), page, size))
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(view));
    }

    private static final class MemberPageAccumulator {
        private MemberPageAccumulator() {}

        static MemberStatView toView(Signup signup) {
            var spec = signup.getSpec();
            if (spec == null) return null;
            var school = nz(spec.getSchool());
            var email = lower(spec.getEmail());
            if (school.isEmpty() || email.isEmpty()) return null;
            return new MemberStatView(school, nz(spec.getNickname()), email, nz(spec.getStatus()));
        }
    }

    /* ---------- 退订名单 ---------- */

    private Mono<ServerResponse> listUnsubscribes(ServerRequest request) {
        return extensionClient.listAll(Unsubscribe.class, null, Sort.unsorted())
            .filter(u -> u.getSpec() != null && !nz(u.getSpec().getEmail()).isBlank())
            .map(u -> {
                var s = u.getSpec();
                return new UnsubscribeView(nz(s.getEmail()),
                    nz(s.getUnsubscribedAt()), nz(s.getSource()));
            })
            .collectList()
            .flatMap(list -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(list));
    }

    private Mono<ServerResponse> removeUnsubscribe(ServerRequest request) {
        return request.bodyToMono(UnsubscribeRemoveRequest.class)
            .flatMap(body -> {
                var email = nz(body.email()).trim().toLowerCase(java.util.Locale.ROOT);
                if (email.isEmpty()) {
                    return Mono.just(false);
                }
                return extensionClient.listAll(Unsubscribe.class, null, Sort.unsorted())
                    .filter(u -> u.getSpec() != null
                        && email.equals(nz(u.getSpec().getEmail()).trim().toLowerCase(java.util.Locale.ROOT)))
                    .collectList()
                    .flatMap(list -> {
                        if (list.isEmpty()) {
                            return Mono.just(true);
                        }
                        return Flux.fromIterable(list)
                            .flatMap(extensionClient::delete)
                            .then(Mono.just(true));
                    });
            })
            .flatMap(ok -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new OkView(Boolean.TRUE.equals(ok))));
    }

    private static String sname(Signup signup) {
        return signup.getMetadata() == null ? "" : signup.getMetadata().getName();
    }

    /** 后台展示的分发方式按当前信件数算，旧任务里的旧标记不生效。 */
    private static String effectiveDistributionMode(GoodnightLetter.Spec spec) {
        if (spec == null || spec.getLetters() == null) return "all";
        var enabled = spec.getLetters().stream().filter(l -> l != null && l.isEnabled()).count();
        return enabled > 1 ? "multi" : "all";
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    /** CSV 转义：引号加倍，并对公式注入字符加前缀，防 Excel 打开时执行公式。 */
    private static String csv(String value) {
        if (value == null) {
            return "";
        }
        var s = value.replace("\"", "\"\"");
        // 前导空白/制表符也能绕过 Excel 公式判定，先去空白再判断首字符
        String probe = s.replaceAll("^[\\s\\u00A0\\u3000]+", "");
        if (!probe.isEmpty() && "=+-@\t\r".indexOf(probe.charAt(0)) >= 0) {
            s = "'" + s;
        }
        return "\"" + s + "\"";
    }

    private static String statusText(String status) {
        if ("SENT".equals(status)) {
            return "已发信";
        }
        if ("FAILED".equals(status)) {
            return "发信失败";
        }
        return "待处理";
    }

    private static String lower(String value) {
        return value == null ? "" : value.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private static String formatTime(java.time.Instant instant) {
        return instant == null ? "" : FORMATTER.format(instant);
    }

    public record SendResultView(int sent, int failed, int total) {}
    public record TestMailRequest(String email, String school) {}
    /** 后台单独发信：按 signupName 取报名记录的邮箱与学校，主题与 html 由操作者填写。 */
    public record SignupMailRequest(String signupName, String subject, String html) {}
    public record LetterView(String name, String title, boolean enabled, String sendAt,
                             String subject, String body, boolean html, String bodySource,
                             String uploadedFileName, boolean dedicatedSender, boolean sent,
                             String message, String nextRunAt, String lastRunAt,
                             String distributionMode, java.util.List<GoodnightLetter.Letter> letters,
                             java.util.Map<String, Integer> assignByEmail,
                             java.util.Map<String, Integer> assignBySchool) {}
    public record LetterSaveRequest(String name, String title, boolean enabled, String sendAt,
                                    String subject, String body, boolean html, String bodySource,
                                    String uploadedFileName, boolean dedicatedSender,
                                    String distributionMode, java.util.List<GoodnightLetter.Letter> letters,
                                    java.util.Map<String, Integer> assignByEmail,
                                    java.util.Map<String, Integer> assignBySchool) {}
    public record LetterCreatedView(String name) {}
    public record LetterTestRequest(String email, String school, String name) {}
    public record BodyUploadRequest(String fileName, String content) {}
    public record BodyUploadView(String fileName, int length, boolean dedicatedSender) {}
    public record ChunkInitRequest(int totalChunks, String fileName) {}
    public record ChunkInitView(String uploadId) {}
    public record ChunkRequest(String uploadId, int index, String content) {}
    public record ChunkAckView(boolean ok, int index) {}
    public record ChunkFinishRequest(String uploadId, String fileName) {}
    public record ChunkFinishView(String body, int length) {}
    public record UploadTestView(boolean admin, boolean support) {}
    public record ChannelRequest(String mode) {}
    public record WaitlistView(String name, String email, String createdAt, String source,
                               boolean pendingConfirmation) {}
    public record WaitlistSendRequest(String subject, String body, Boolean html) {}
    public record DayStat(String day, int sent) {}
    public record UserStat(String user, int count) {}
    public record StatsView(int totalSent, int totalFailed, int totalRecords,
                            java.util.List<DayStat> byDay, java.util.List<UserStat> byUser,
                            java.util.List<SchoolStatView> bySchool) {}
    public record StatsMembersView(java.util.List<MemberStatView> items, long total, int page, int size) {}
    public record SchoolStatView(String school, int signups, int sent) {}
    public record UnsubscribeView(String email, String unsubscribedAt, String source) {}
    public record UnsubscribeRemoveRequest(String email) {}
    public record SignupSearchView(java.util.List<Signup> items, long total, int page, int size) {}
    public record LetterEnabledRequest(Boolean enabled) {}
    public record MemberStatView(String school, String nickname, String email, String status) {}
    public record ErrorMessage(String message) {}
    public record OkView(boolean ok) {}
    public record MailboxTriggerView(boolean started, String message) {}
    public record MailboxCleanupRequest(String accountId, Boolean force) {}
}
