package run.halo.goodnight;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 发信执行器：拉取报名者 → 排除退订 → （可选）交换分发 → 批量发信 → 回写状态。
 * 定时任务与后台「立即发送」共用，避免两套逻辑。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GoodnightSendExecutor {

    private final ReactiveExtensionClient reactiveClient;
    private final ExtensionClient client;
    private final GoodnightMailService mailService;
    private final UnsubscribeService unsubscribeService;
    private final ExchangeDistributionService distributionService;
    private final GoodnightSetting setting;

    public record Result(int sent, int failed, int total) {}

    /** 给全部报名者发同一封信。subject/body 为空时回退默认内容（普通模式，套信封外壳）。 */
    public Mono<Result> sendToAll(String subject, String body) {
        return sendToAll(subject, body, false);
    }

    /** 给全部报名者发同一封信；rawHtml=true 时按完整 HTML 原样发送。 */
    public Mono<Result> sendToAll(String subject, String body, boolean rawHtml) {
        return recipients().flatMap(signups -> send(signups, subject, body, rawHtml, null));
    }

    /**
     * 按任务的交换分发规则发信。
     *
     * <p>exchange 模式下从信件池为每位收件人分配一封信（定向优先、其余轮询），
     * 每封信按自己的署名与正文替换占位符；其余情况与 sendToAll 一致。</p>
     */
    public Mono<Result> sendLetter(GoodnightLetter letter) {
        var spec = letter.getSpec();
        if (spec == null) {
            return Mono.just(new Result(0, 0, 0));
        }
        return recipients().flatMap(signups -> {
            if (!"multi".equalsIgnoreCase(spec.getDistributionMode())) {
                return send(signups, spec.getMailSubject(), spec.getMailBody(), spec.isHtml(), null);
            }
            return distributionService.build(signups, spec)
                .flatMap(plan -> {
                    if (plan.byEmail().isEmpty()) {
                        // 没有有效信件时回落任务默认正文，避免这一晚一封都发不出去
                        return send(signups, spec.getMailSubject(), spec.getMailBody(), spec.isHtml(), null);
                    }
                    return sendWithPlan(signups, plan, spec.isHtml());
                });
        });
    }

    /** 拉取有效报名并排除全部退订邮箱。 */
    private Mono<List<Signup>> recipients() {
        return Mono.zip(
                reactiveClient.listAll(Signup.class, null, null)
                    .filter(s -> s.getSpec() != null && s.getSpec().getEmail() != null)
                    .collectList(),
                unsubscribeService.unsubscribedEmails())
            .map(tuple -> {
                var unsubscribed = tuple.getT2();
                return tuple.getT1().stream()
                    .filter(s -> !unsubscribed.contains(normalize(s.getSpec().getEmail())))
                    .toList();
            });
    }

    /** 统一发信：同一正文给所有人，按邮箱去重，逐封替换占位符。 */
    private Mono<Result> send(List<Signup> signups, String subject, String body,
                              boolean rawHtml, Map<String, String> unused) {
        if (signups.isEmpty()) {
            return Mono.just(new Result(0, 0, 0));
        }
        Map<String, Signup.SignupSpec> emailToSpec = new LinkedHashMap<>();
        for (var s : signups) {
            var email = normalize(s.getSpec().getEmail());
            emailToSpec.putIfAbsent(email, s.getSpec());
        }
        var bodyText = body == null ? "" : body;
        var title = subject == null || subject.isBlank() ? "今晚，也祝你晚安 · 全国高校自媒体联盟" : subject;
        // 普通模式沿用旧三参签名（兼容既有调用与测试）；HTML 模式走四参原样发送。
        var sendMono = rawHtml
            ? mailService.sendBatch(signups, title, bodyText, true)
            : mailService.sendBatch(signups, title, bodyText);
        return sendMono
            .flatMap(sendResult -> finish(signups, sendResult.outcomes(),
                sendResult.sent(), sendResult.failed(), "", "", ""));
    }

    /** 按分发计划发信：每封可能主题/正文/署名不同，逐封单独发送。 */
    private Mono<Result> sendWithPlan(List<Signup> signups, ExchangeDistributionService.Plan plan,
                                      boolean rawHtml) {
        if (signups.isEmpty()) {
            return Mono.just(new Result(0, 0, 0));
        }
        var byEmail = plan.byEmail();
        var outcomes = new LinkedHashMap<String, Boolean>();
        return Mono.defer(() -> Mono.fromCallable(() -> {
                for (var entry : byEmail.entrySet()) {
                    var email = entry.getKey();
                    var snapshot = entry.getValue();
                    var spec = signups.stream()
                        .filter(s -> s.getSpec() != null && email.equals(normalize(s.getSpec().getEmail())))
                        .map(Signup::getSpec).findFirst().orElse(null);
                    var subject = snapshot.subject().isBlank()
                        ? "今晚，也祝你晚安 · 全国高校自媒体联盟" : snapshot.subject();
                    var body = snapshot.body().replace("{{SOURCE}}", snapshot.sourceText());
                    try {
                        var ok = Boolean.TRUE.equals(
                            mailService.sendBatch(List.of(specOf(email, signups)), subject, body, rawHtml)
                                .map(r -> r.sent() > 0).block());
                        outcomes.put(email, ok);
                    } catch (Exception e) {
                        log.warn("晚安信派发失败（{}）: {}", email, e.toString());
                        outcomes.put(email, false);
                    }
                }
                return outcomes;
            }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))
            .flatMap(all -> finish(signups, all,
                (int) all.values().stream().filter(v -> Boolean.TRUE.equals(v)).count(),
                (int) all.values().stream().filter(v -> !Boolean.TRUE.equals(v)).count(),
                "", "", ""));
    }

    private static Signup specOf(String email, List<Signup> signups) {
        return signups.stream()
            .filter(s -> s.getSpec() != null && email.equals(normalize(s.getSpec().getEmail())))
            .findFirst().orElse(new Signup());
    }

    /** 回写报名者状态与时间；只把真正投递成功的标 SENT，失败者保留 FAILED 供补发。 */
    private Mono<Result> finish(List<Signup> signups, Map<String, Boolean> outcomes,
                                int sent, int failed, String taskName, String subject, String letterTitle) {
        return Mono.fromCallable(() -> {
            var sentAt = Instant.now().toString();
            for (var signup : signups) {
                if (signup.getMetadata() == null) {
                    continue;
                }
                client.fetch(Signup.class, signup.getMetadata().getName()).ifPresent(fresh -> {
                    var spec = fresh.getSpec();
                    if (spec == null || spec.getEmail() == null) {
                        return;
                    }
                    var ok = Boolean.TRUE.equals(outcomes.get(normalize(spec.getEmail())));
                    if (ok) {
                        spec.setStatus("SENT");
                        spec.setSentAt(sentAt);
                        spec.setFailReason(null);
                    } else {
                        spec.setStatus("FAILED");
                        spec.setFailReason("邮件投递失败，请检查发信配置后重试");
                    }
                    client.update(fresh);
                    // 落库发信记录：统计每天发信量与参与次数（成功/失败都记）
                    try {
                        var record = new SendRecord();
                        var md = new run.halo.app.extension.Metadata();
                        md.setName(java.util.UUID.randomUUID().toString());
                        md.setCreationTimestamp(Instant.now());
                        record.setMetadata(md);
                        var rs = new SendRecord.Spec();
                        rs.setEmail(normalize(spec.getEmail()));
                        rs.setNickname(spec.getNickname() == null ? "" : spec.getNickname());
                        rs.setTaskName(taskName == null ? "" : taskName);
                        rs.setSubject(subject == null ? "" : subject);
                        rs.setLetterTitle(letterTitle == null ? "" : letterTitle);
                        rs.setSentAt(sentAt);
                        rs.setSuccess(ok);
                        record.setSpec(rs);
                        client.create(record);
                    } catch (Exception e) {
                        log.warn("发信记录落库失败（{}）: {}", spec.getEmail(), e.toString());
                    }
                });
            }
            return new Result(sent, failed, signups.size());
        }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic());
    }

    private static String normalize(String email) {
        return email == null ? "" : email.trim().toLowerCase(java.util.Locale.ROOT);
    }

}
