package run.halo.goodnight;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.mcpserver.api.McpToolDefinition;
import run.halo.mcpserver.api.McpToolProvider;
import run.halo.mcpserver.api.McpToolResult;

/** 晚安计划只读 MCP 工具：查询报名、晚安信、统计、退订、等候名单与配置。 */
final class GoodnightMcpReadToolProvider implements McpToolProvider {

    private final ReactiveExtensionClient client;
    private final GoodnightSettingStore settingStore;
    private final UnsubscribeService unsubscribeService;

    GoodnightMcpReadToolProvider(ReactiveExtensionClient client,
                                 GoodnightSettingStore settingStore,
                                 UnsubscribeService unsubscribeService) {
        this.client = client;
        this.settingStore = settingStore;
        this.unsubscribeService = unsubscribeService;
    }

    @Override
    public Flux<McpToolDefinition> tools() {
        return Flux.just(
            listSignups(),
            signupStats(),
            listLetters(),
            sendStats(),
            listWaitlist(),
            listUnsubscribes(),
            checkEmail(),
            emailDomains(),
            getConfig()
        );
    }

    private McpToolDefinition listSignups() {
        return McpToolSupport.tool(
            "list_signups",
            "List goodnight-plan signups. Optional school filter and limit (max 500). Returns email, nickname, school, wish, status.",
            "列出报名者",
            McpToolSupport.stringSchema("school", "limit"),
            true)
            .handler(inv -> {
                var school = McpToolSupport.str(inv.arguments(), "school");
                var lim = parseLimit(inv.arguments(), 100, 500);
                return client.listAll(Signup.class, null, null).collectList()
                    .map(all -> {
                        var filtered = all.stream()
                            .filter(s -> school.isEmpty() || school.equals(
                                McpToolSupport.nz(s.getSpec() == null ? null : s.getSpec().getSchool())))
                            .limit(lim)
                            .toList();
                        return McpToolSupport.okResult(
                            "total", all.size(), "count", filtered.size(),
                            "signups", McpToolSupport.signupsView(filtered));
                    });
            })
            .build();
    }

    private McpToolDefinition signupStats() {
        return McpToolSupport.tool(
            "signup_stats",
            "Aggregate signup counts by school and by status.",
            "报名统计",
            McpToolSupport.emptySchema(),
            true)
            .handler(inv -> client.listAll(Signup.class, null, null).collectList().map(all -> {
                var bySchool = new LinkedHashMap<String, Integer>();
                var byStatus = new LinkedHashMap<String, Integer>();
                for (var s : all) {
                    var spec = s.getSpec();
                    if (spec == null) continue;
                    var school = McpToolSupport.nz(spec.getSchool());
                    if (!school.isEmpty()) bySchool.merge(school, 1, Integer::sum);
                    var status = McpToolSupport.nz(spec.getStatus());
                    byStatus.merge(status.isEmpty() ? "unknown" : status, 1, Integer::sum);
                }
                return McpToolSupport.okResult(
                    "total", all.size(), "by_school", bySchool, "by_status", byStatus);
            }))
            .build();
    }

    private McpToolDefinition listLetters() {
        return McpToolSupport.tool(
            "list_letters",
            "List scheduled goodnight letters with their send time, enabled state and last send outcome.",
            "列出晚安信任务",
            McpToolSupport.emptySchema(),
            true)
            .handler(inv -> client.listAll(GoodnightLetter.class, null, null).collectList().map(all -> {
                var items = all.stream().map(l -> {
                    var m = new LinkedHashMap<String, Object>();
                    var spec = l.getSpec();
                    var status = l.getStatus();
                    m.put("name", l.getMetadata() == null ? "" : l.getMetadata().getName());
                    if (spec != null) {
                        m.put("title", McpToolSupport.nz(spec.getTitle()));
                        m.put("enabled", spec.isEnabled());
                        m.put("send_at", McpToolSupport.nz(spec.getSendAt()));
                        m.put("html", spec.isHtml());
                    }
                    if (status != null) {
                        m.put("sent", status.isSent());
                        m.put("last_sent_count", status.getLastSentCount());
                        m.put("last_failed_count", status.getLastFailedCount());
                        m.put("message", McpToolSupport.nz(status.getMessage()));
                    }
                    return (Map<String, Object>) m;
                }).toList();
                return McpToolSupport.okResult("count", items.size(), "letters", items);
            }))
            .build();
    }

    private McpToolDefinition sendStats() {
        return McpToolSupport.tool(
            "send_stats",
            "Get goodnight email delivery statistics: total sent/failed and counts by school.",
            "发送统计",
            McpToolSupport.emptySchema(),
            true)
            .handler(inv -> Mono.zip(
                client.listAll(SendRecord.class, null, null).collectList(),
                client.listAll(Signup.class, null, null).collectList())
                .map(tuple -> {
                    var bySchool = new LinkedHashMap<String, Integer>();
                    int sent = 0, failed = 0;
                    for (var r : tuple.getT1()) {
                        var s = r.getSpec();
                        if (s == null) continue;
                        if (s.isSuccess()) {
                            sent++;
                            var school = McpToolSupport.nz(s.getSchool());
                            if (!school.isEmpty()) bySchool.merge(school, 1, Integer::sum);
                        } else {
                            failed++;
                        }
                    }
                    return McpToolSupport.okResult(
                        "sent", sent, "failed", failed,
                        "signups", tuple.getT2().size(), "by_school", bySchool);
                }))
            .build();
    }

    private McpToolDefinition listWaitlist() {
        return McpToolSupport.tool(
            "list_waitlist",
            "List the goodnight waitlist (people who signed up after quota was full).",
            "列出等候名单",
            McpToolSupport.emptySchema(),
            true)
            .handler(inv -> client.listAll(GoodnightWaitlist.class, null, null).collectList().map(all -> {
                var items = all.stream().map(w -> {
                    var m = new LinkedHashMap<String, Object>();
                    var spec = w.getSpec();
                    m.put("name", w.getMetadata() == null ? "" : w.getMetadata().getName());
                    if (spec != null) {
                        m.put("email", McpToolSupport.nz(spec.getEmail()));
                        m.put("created_at", McpToolSupport.nz(spec.getCreatedAt()));
                        m.put("source", McpToolSupport.nz(spec.getSource()));
                    }
                    return (Map<String, Object>) m;
                }).toList();
                return McpToolSupport.okResult("count", items.size(), "waitlist", items);
            }))
            .build();
    }

    private McpToolDefinition listUnsubscribes() {
        return McpToolSupport.tool(
            "list_unsubscribes",
            "List emails that unsubscribed from goodnight emails.",
            "列出退订名单",
            McpToolSupport.emptySchema(),
            true)
            .handler(inv -> client.listAll(Unsubscribe.class, null, null).collectList().map(all -> {
                var emails = all.stream().map(u -> u.getSpec() == null ? "" :
                    McpToolSupport.nz(u.getSpec().getEmail())).filter(e -> !e.isEmpty()).toList();
                return McpToolSupport.okResult("count", emails.size(), "emails", emails);
            }))
            .build();
    }

    private McpToolDefinition checkEmail() {
        return McpToolSupport.tool(
            "check_email_registered",
            "Check whether an email already has a goodnight signup. Returns only a boolean, no personal details.",
            "查邮箱是否报名",
            McpToolSupport.stringSchema("email"),
            true)
            .handler(inv -> {
                var email = McpToolSupport.str(inv.arguments(), "email").toLowerCase(Locale.ROOT);
                if (email.isEmpty()) return Mono.just(McpToolSupport.error("INVALID_ARGUMENT", "email is required"));
                return client.listAll(Signup.class, null, null).collectList()
                    .map(all -> McpToolSupport.okResult("email", email,
                        "registered", all.stream().anyMatch(s -> s.getSpec() != null
                            && email.equals(McpToolSupport.nz(s.getSpec().getEmail()).toLowerCase(Locale.ROOT)))));
            })
            .build();
    }

    private McpToolDefinition emailDomains() {
        return McpToolSupport.tool(
            "email_domains",
            "List distinct email domains among goodnight signups.",
            "列出报名邮箱域名",
            McpToolSupport.emptySchema(),
            true)
            .handler(inv -> client.listAll(Signup.class, null, null).collectList().map(all -> {
                var domains = all.stream().map(s -> s.getSpec() == null ? "" :
                    McpToolSupport.nz(s.getSpec().getEmail()))
                    .filter(e -> e.contains("@"))
                    .map(e -> e.substring(e.indexOf('@') + 1).toLowerCase(Locale.ROOT))
                    .distinct().sorted().toList();
                return McpToolSupport.okResult("domains", domains);
            }))
            .build();
    }

    private McpToolDefinition getConfig() {
        return McpToolSupport.tool(
            "get_config",
            "Read goodnight-plan public settings (signup window, allowed schools, mail subject, marquee duration). No secrets.",
            "读取晚安计划配置",
            McpToolSupport.emptySchema(),
            true)
            .handler(inv -> settingStore.get().map(cfg -> McpToolSupport.okResult(
                "signup_open", cfg.isSignupOpen(),
                "signup_start_at", McpToolSupport.nz(cfg.getSignupStartAt()),
                "signup_end_at", McpToolSupport.nz(cfg.getSignupEndAt()),
                "allowed_schools", cfg.getAllowedSchools() == null ? List.of() : cfg.getAllowedSchools(),
                "mail_subject", McpToolSupport.nz(cfg.getMailSubject()),
                "marquee_duration", cfg.getMarqueeDuration())))
            .build();
    }

    static int parseLimit(Map<String, Object> args, int defaultVal, int max) {
        var v = McpToolSupport.str(args, "limit");
        if (v.isEmpty()) return defaultVal;
        try {
            var n = Integer.parseInt(v);
            return Math.max(1, Math.min(max, n));
        } catch (NumberFormatException e) {
            return defaultVal;
        }
    }
}
