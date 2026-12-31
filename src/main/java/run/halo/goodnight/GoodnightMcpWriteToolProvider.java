package run.halo.goodnight;

import java.util.LinkedHashMap;
import java.util.Map;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.mcpserver.api.McpToolDefinition;
import run.halo.mcpserver.api.McpToolProvider;
import run.halo.mcpserver.api.McpToolResult;
import org.springframework.data.domain.Sort;

/**
 * 晚安计划写操作 MCP 工具。
 *
 * <p>全部为对外发送或数据变更类动作，标注为「非只读、可能有副作用」。调用者必须拥有
 * 「晚安计划管理」角色（{@code role-template-goodnight-manage}），由 {@link GoodnightMcpAuth}
 * 在 permission 回调与 handler 执行前双重校验；群发、删除、恢复退订等高危操作还要求显式
 * 传 {@code confirm=CONFIRM} 二次确认。</p>
 */
final class GoodnightMcpWriteToolProvider implements McpToolProvider {

    private final ReactiveExtensionClient client;
    private final GoodnightSendExecutor sendExecutor;
    private final GoodnightMailService mailService;
    private final SignupReceiptMailService receiptMailService;
    private final GoodnightLetterBodyStore bodyStore;
    private final GoodnightManualSendService manualSendService;
    private final GoodnightMcpAuth auth;

    GoodnightMcpWriteToolProvider(ReactiveExtensionClient client,
                                  GoodnightSendExecutor sendExecutor,
                                  GoodnightMailService mailService,
                                  SignupReceiptMailService receiptMailService,
                                  GoodnightLetterBodyStore bodyStore,
                                  ExtensionClient extensionClient,
                                  GoodnightResendService resendService,
                                  GoodnightMcpAuth auth) {
        this.client = client;
        this.sendExecutor = sendExecutor;
        this.mailService = mailService;
        this.receiptMailService = receiptMailService;
        this.bodyStore = bodyStore;
        this.manualSendService = new GoodnightManualSendService(extensionClient, bodyStore, sendExecutor, resendService);
        this.auth = auth;
    }

    @Override
    public Flux<McpToolDefinition> tools() {
        return Flux.just(
            testMail(),
            mailToSignup(),
            sendToAll(),
            sendLetterNow(),
            upsertLetter(),
            deleteSignup(),
            deleteWaitlist(),
            restoreUnsubscribe()
        ).map(def -> McpToolSupport.guarded(def, auth::canManage,
            "当前 MCP 访问密钥对应账号缺少晚安计划管理权限（role-template-goodnight-manage）"));
    }

    /** 高危操作二次确认：必须显式传 confirm=CONFIRM，防止模型误触发不可逆群发/删除。 */
    private static boolean confirmed(Map<String, Object> args) {
        return "CONFIRM".equals(McpToolSupport.str(args, "confirm"));
    }

    private static McpToolResult needConfirm(String action) {
        return McpToolSupport.error("CONFIRMATION_REQUIRED",
            "This is a high-risk action (" + action + "). Re-run with argument confirm=CONFIRM to proceed.");
    }

    private McpToolDefinition testMail() {
        return McpToolSupport.tool(
            "test_mail",
            "Send a test email to an address to verify the mail channel. Sends a real email.",
            "发送测试邮件",
            McpToolSupport.stringSchema("email", "confirm"),
            false)
            .handler(inv -> {
                var email = McpToolSupport.str(inv.arguments(), "email");
                if (email.isEmpty()) return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "email is required"));
                if (!confirmed(inv.arguments())) return Mono.just(needConfirm("sending a test email"));
                return mailService.sendTest(email, null)
                    .flatMap(ok -> Boolean.TRUE.equals(ok)
                        ? Mono.just(McpToolSupport.okResult("sent", true, "email", email))
                        : Mono.<McpToolResult>just(McpToolSupport.error("SEND_FAILED", "mail channel unavailable")));
            })
            .build();
    }

    private McpToolDefinition mailToSignup() {
        return McpToolSupport.tool(
            "mail_to_signup",
            "Send a custom HTML email to one signup by name. Sends a real email; use with care.",
            "给报名者发信",
            McpToolSupport.stringSchema("signup_name", "subject", "html", "confirm"),
            false)
            .handler(inv -> {
                var name = McpToolSupport.str(inv.arguments(), "signup_name");
                var subject = McpToolSupport.str(inv.arguments(), "subject");
                var html = McpToolSupport.str(inv.arguments(), "html");
                if (name.isEmpty() || html.isEmpty()) {
                    return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "signup_name and html are required"));
                }
                if (!confirmed(inv.arguments())) return Mono.just(needConfirm("sending mail to a signup"));
                return client.fetch(Signup.class, name)
                    .flatMap(s -> {
                        var email = s.getSpec() == null ? "" : McpToolSupport.nz(s.getSpec().getEmail());
                        if (email.isEmpty()) return Mono.just(McpToolSupport.error("NOT_FOUND", "signup has no email"));
                        return receiptMailService.sendRaw(email,
                            s.getSpec() == null ? null : s.getSpec().getSchool(), subject, html)
                            .flatMap(ok -> Boolean.TRUE.equals(ok)
                                ? Mono.just(McpToolSupport.okResult("sent", true,
                                    "email", McpToolSupport.maskEmail(email)))
                                : Mono.<McpToolResult>just(McpToolSupport.error("SEND_FAILED", "delivery failed")));
                    })
                    .switchIfEmpty(Mono.just(McpToolSupport.error("NOT_FOUND", "signup not found")));
            })
            .build();
    }

    private McpToolDefinition sendToAll() {
        return McpToolSupport.tool(
            "send_to_all",
            "Broadcast a real email to ALL current signups (HTML body). Irreversible; requires explicit key authorization.",
            "群发给全部报名者",
            McpToolSupport.stringSchema("subject", "html", "confirm"),
            false)
            .handler(inv -> {
                var subject = McpToolSupport.str(inv.arguments(), "subject");
                var html = McpToolSupport.str(inv.arguments(), "html");
                if (html.isEmpty()) return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "html is required"));
                if (!confirmed(inv.arguments())) return Mono.just(needConfirm("broadcast to all signups"));
                return sendExecutor.sendToAll(subject, html, true)
                    .map(r -> McpToolSupport.okResult("sent", r.sent(), "failed", r.failed(), "total", r.total()));
            })
            .build();
    }

    private McpToolDefinition sendLetterNow() {
        return McpToolSupport.tool(
            "send_letter_now",
            "Immediately send an existing scheduled letter by name. Sends real emails; the letter is auto-disabled after sending.",
            "立即发送指定晚安信",
            McpToolSupport.stringSchema("name", "confirm"),
            false)
            .handler(inv -> {
                var name = McpToolSupport.str(inv.arguments(), "name");
                if (name.isEmpty()) return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "name is required"));
                if (!confirmed(inv.arguments())) return Mono.just(needConfirm("sending a scheduled letter now"));
                // 与后台「立即发送」共用占用-发送-写回流程：并发/重复调用会被拒绝，发完标记已发送并取消定时
                return manualSendService.sendNow(name)
                    .map(r -> McpToolSupport.okResult("sent", r.sent(), "failed", r.failed(), "total", r.total()))
                    .onErrorResume(IllegalArgumentException.class,
                        e -> Mono.just(McpToolSupport.error("NOT_FOUND", "letter not found")))
                    .onErrorResume(IllegalStateException.class,
                        e -> Mono.just(McpToolSupport.error("CONFLICT",
                            McpToolSupport.nz(e.getMessage()).isEmpty() ? "letter is currently being sent" : e.getMessage())));
            })
            .build();
    }

    private McpToolDefinition upsertLetter() {
        return McpToolSupport.tool(
            "upsert_letter",
            "Create or update a scheduled letter. Provide name to update an existing one; omit name to create. Fields: title, send_at (yyyy-MM-ddTHH:mm), mail_subject, mail_body, enabled (true/false), html (true/false).",
            "创建或更新晚安信",
            McpToolSupport.stringSchema("name", "title", "send_at", "mail_subject", "mail_body", "enabled", "html"),
            false)
            .handler(inv -> {
                var args = inv.arguments();
                var name = McpToolSupport.str(args, "name");
                var title = McpToolSupport.str(args, "title");
                var sendAt = McpToolSupport.str(args, "send_at");
                if (title.isEmpty() || sendAt.isEmpty()) {
                    return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "title and send_at are required"));
                }
                Mono<GoodnightLetter> base = name.isEmpty()
                    ? Mono.just(newLetter())
                    : client.fetch(GoodnightLetter.class, name)
                        .switchIfEmpty(Mono.just(newLetter()));
                return base.flatMap(letter -> {
                    var spec = letter.getSpec();
                    spec.setTitle(title);
                    spec.setSendAt(sendAt);
                    var msub = McpToolSupport.str(args, "mail_subject");
                    if (!msub.isEmpty()) spec.setMailSubject(msub);
                    var body = McpToolSupport.str(args, "mail_body");
                    if (!body.isEmpty()) spec.setMailBody(body);
                    var enabled = McpToolSupport.str(args, "enabled");
                    if (!enabled.isEmpty()) spec.setEnabled(Boolean.parseBoolean(enabled));
                    var html = McpToolSupport.str(args, "html");
                    if (!html.isEmpty()) spec.setHtml(Boolean.parseBoolean(html));
                    boolean createNew = letter.getMetadata() == null;
                    if (createNew) {
                        var meta = new Metadata();
                        meta.setName(name.isEmpty()
                            ? "gn-letter-" + java.util.UUID.randomUUID().toString().replace("-", "")
                            : name);
                        letter.setMetadata(meta);
                    }
                    // 大正文外置后再写 CRD，避免 R2DBC 更新超大行时 OOM
                    return Mono.fromCallable(() -> {
                        bodyStore.offload(letter);
                        return letter;
                    }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                        .flatMap(saved -> createNew ? client.create(saved) : client.update(saved));
                }).map(saved -> {
                    sendExecutor.invalidatePreviewCache();
                    return McpToolSupport.okResult(
                        "name", saved.getMetadata() == null ? "" : saved.getMetadata().getName(),
                        "saved", true);
                });
            })
            .build();
    }

    private static GoodnightLetter newLetter() {
        var letter = new GoodnightLetter();
        letter.setSpec(new GoodnightLetter.Spec());
        return letter;
    }

    private McpToolDefinition deleteSignup() {
        return McpToolSupport.tool(
            "delete_signup",
            "Delete a signup by name. Destructive and irreversible.",
            "删除报名记录",
            McpToolSupport.stringSchema("name", "confirm"),
            false)
            .handler(inv -> {
                var name = McpToolSupport.str(inv.arguments(), "name");
                if (name.isEmpty()) return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "name is required"));
                if (!confirmed(inv.arguments())) return Mono.just(needConfirm("deleting a signup"));
                return client.fetch(Signup.class, name)
                    .flatMap(s -> client.delete(s).thenReturn(McpToolSupport.okResult("deleted", true, "name", name)))
                    .switchIfEmpty(Mono.just(McpToolSupport.error("NOT_FOUND", "signup not found")));
            })
            .build();
    }

    private McpToolDefinition deleteWaitlist() {
        return McpToolSupport.tool(
            "delete_waitlist",
            "Delete a waitlist entry by name. Destructive and irreversible.",
            "删除等候名单条目",
            McpToolSupport.stringSchema("name", "confirm"),
            false)
            .handler(inv -> {
                var name = McpToolSupport.str(inv.arguments(), "name");
                if (name.isEmpty()) return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "name is required"));
                if (!confirmed(inv.arguments())) return Mono.just(needConfirm("deleting a waitlist entry"));
                return client.fetch(GoodnightWaitlist.class, name)
                    .flatMap(w -> client.delete(w).thenReturn(McpToolSupport.okResult("deleted", true, "name", name)))
                    .switchIfEmpty(Mono.just(McpToolSupport.error("NOT_FOUND", "waitlist entry not found")));
            })
            .build();
    }

    private McpToolDefinition restoreUnsubscribe() {
        return McpToolSupport.tool(
            "restore_unsubscribe",
            "Restore an email that unsubscribed, so it can receive goodnight mail again.",
            "恢复退订邮箱",
            McpToolSupport.stringSchema("email", "confirm"),
            false)
            .handler(inv -> {
                var email = McpToolSupport.str(inv.arguments(), "email");
                if (email.isEmpty()) return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "email is required"));
                if (!confirmed(inv.arguments())) return Mono.just(needConfirm("restoring an unsubscribed email"));
                var lower = email.toLowerCase(java.util.Locale.ROOT);
                return client.listAll(Unsubscribe.class, null, Sort.unsorted()).collectList()
                    .flatMap(all -> {
                        var hit = all.stream()
                            .filter(u -> u.getSpec() != null && lower.equals(
                                McpToolSupport.nz(u.getSpec().getEmail()).toLowerCase(java.util.Locale.ROOT)))
                            .findFirst();
                        return hit.isPresent()
                            ? client.delete(hit.get()).thenReturn(McpToolSupport.okResult("restored", true,
                                "email", McpToolSupport.maskEmail(email)))
                            : Mono.just(McpToolSupport.okResult("restored", false,
                                "email", McpToolSupport.maskEmail(email),
                                "note", "email was not on the unsubscribe list"));
                    });
            })
            .build();
    }
}
