package run.halo.goodnight;

import java.util.LinkedHashMap;
import java.util.Map;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.mcpserver.api.McpToolDefinition;
import run.halo.mcpserver.api.McpToolProvider;
import run.halo.mcpserver.api.McpToolResult;

/**
 * 晚安计划写操作 MCP 工具。
 *
 * <p>全部为对外发送或数据变更类动作，标注为「非只读、可能有副作用」。实际能否调用由
 * MCP Server 的访问密钥逐工具白名单把关；本 Provider 的 permission 回调直接放行，
 * 因为领域权限已由密钥授权覆盖。</p>
 */
final class GoodnightMcpWriteToolProvider implements McpToolProvider {

    private final ReactiveExtensionClient client;
    private final GoodnightSendExecutor sendExecutor;
    private final GoodnightMailService mailService;
    private final SignupReceiptMailService receiptMailService;
    private final GoodnightLetterBodyStore bodyStore;

    GoodnightMcpWriteToolProvider(ReactiveExtensionClient client,
                                  GoodnightSendExecutor sendExecutor,
                                  GoodnightMailService mailService,
                                  SignupReceiptMailService receiptMailService,
                                  GoodnightLetterBodyStore bodyStore) {
        this.client = client;
        this.sendExecutor = sendExecutor;
        this.mailService = mailService;
        this.receiptMailService = receiptMailService;
        this.bodyStore = bodyStore;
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
        );
    }

    private McpToolDefinition testMail() {
        return McpToolSupport.tool(
            "test_mail",
            "Send a test email to an address to verify the mail channel. Sends a real email.",
            "发送测试邮件",
            McpToolSupport.stringSchema("email"),
            false)
            .handler(inv -> {
                var email = McpToolSupport.str(inv.arguments(), "email");
                if (email.isEmpty()) return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "email is required"));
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
            McpToolSupport.stringSchema("signup_name", "subject", "html"),
            false)
            .handler(inv -> {
                var name = McpToolSupport.str(inv.arguments(), "signup_name");
                var subject = McpToolSupport.str(inv.arguments(), "subject");
                var html = McpToolSupport.str(inv.arguments(), "html");
                if (name.isEmpty() || html.isEmpty()) {
                    return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "signup_name and html are required"));
                }
                return client.fetch(Signup.class, name)
                    .flatMap(s -> {
                        var email = s.getSpec() == null ? "" : McpToolSupport.nz(s.getSpec().getEmail());
                        if (email.isEmpty()) return Mono.just(McpToolSupport.error("NOT_FOUND", "signup has no email"));
                        return receiptMailService.sendRaw(email,
                            s.getSpec() == null ? null : s.getSpec().getSchool(), subject, html)
                            .flatMap(ok -> Boolean.TRUE.equals(ok)
                                ? Mono.just(McpToolSupport.okResult("sent", true, "email", email))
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
            McpToolSupport.stringSchema("subject", "html"),
            false)
            .handler(inv -> {
                var subject = McpToolSupport.str(inv.arguments(), "subject");
                var html = McpToolSupport.str(inv.arguments(), "html");
                if (html.isEmpty()) return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "html is required"));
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
            McpToolSupport.stringSchema("name"),
            false)
            .handler(inv -> {
                var name = McpToolSupport.str(inv.arguments(), "name");
                if (name.isEmpty()) return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "name is required"));
                return client.fetch(GoodnightLetter.class, name)
                    .flatMap(letter -> sendExecutor.sendLetter(letter)
                        .map(r -> McpToolSupport.okResult("sent", r.sent(), "failed", r.failed(), "total", r.total())))
                    .switchIfEmpty(Mono.just(McpToolSupport.error("NOT_FOUND", "letter not found")));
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
            McpToolSupport.stringSchema("name"),
            false)
            .handler(inv -> {
                var name = McpToolSupport.str(inv.arguments(), "name");
                if (name.isEmpty()) return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "name is required"));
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
            McpToolSupport.stringSchema("name"),
            false)
            .handler(inv -> {
                var name = McpToolSupport.str(inv.arguments(), "name");
                if (name.isEmpty()) return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "name is required"));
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
            McpToolSupport.stringSchema("email"),
            false)
            .handler(inv -> {
                var email = McpToolSupport.str(inv.arguments(), "email");
                if (email.isEmpty()) return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "email is required"));
                var lower = email.toLowerCase(java.util.Locale.ROOT);
                return client.listAll(Unsubscribe.class, null, null).collectList()
                    .flatMap(all -> {
                        var hit = all.stream()
                            .filter(u -> u.getSpec() != null && lower.equals(
                                McpToolSupport.nz(u.getSpec().getEmail()).toLowerCase(java.util.Locale.ROOT)))
                            .findFirst();
                        return hit.isPresent()
                            ? client.delete(hit.get()).thenReturn(McpToolSupport.okResult("restored", true, "email", email))
                            : Mono.just(McpToolSupport.okResult("restored", false, "email", email,
                                "note", "email was not on the unsubscribe list"));
                    });
            })
            .build();
    }
}
