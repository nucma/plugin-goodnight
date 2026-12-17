package run.halo.goodnight;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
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

    /** 预览用信件池短缓存：发信始终实时读库，只有后台「预览/刷新方案」复用 30 秒内的结果。 */
    private static final long PREVIEW_POOL_TTL_MS = 30_000;
    private record CachedPool(List<GoodnightLetter> letters, long expiresAt) {}
    private final java.util.concurrent.atomic.AtomicReference<CachedPool> previewPool =
        new java.util.concurrent.atomic.AtomicReference<>();

    /** 任务保存/删除/上传正文后主动失效，避免预览读到旧内容。 */
    public void invalidatePreviewCache() {
        previewPool.set(null);
    }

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
        var dedicated = spec.isDedicatedSender();
        // 以当前启用的信件数重新决定发送方式，旧任务里残留的 distributionMode 不再生效。
        var enabledLetters = spec.getLetters() == null ? List.<GoodnightLetter.Letter>of()
            : spec.getLetters().stream().filter(l -> l != null && l.isEnabled()).toList();
        var first = enabledLetters.isEmpty() ? null : enabledLetters.get(0);
        var effectiveMode = enabledLetters.size() > 1 ? "multi" : "all";
        var effectiveSubject = spec.getMailSubject();
        var effectiveBody = spec.getMailBody();
        if (first != null) {
            if (first.getTitle() != null && !first.getTitle().isBlank()) {
                effectiveSubject = first.getTitle();
            } else if (first.getSubject() != null && !first.getSubject().isBlank()) {
                effectiveSubject = first.getSubject();
            }
            if (first.getBody() != null && !first.getBody().isBlank()) {
                effectiveBody = first.getBody();
            }
        }
        final String subject = effectiveSubject;
        final String body = effectiveBody;
        return Mono.zip(recipients(), setting.get()).flatMap(tuple -> {
            var signups = tuple.getT1();
            var cfg = tuple.getT2();
            if (!"multi".equals(effectiveMode)) {
                return send(signups, subject, body, spec.isHtml(), dedicated, null);
            }
            var planMono = cfg != null && cfg.isShuffleLetters()
                ? orderedLetters(false).flatMap(tasks ->
                    distributionService.buildShuffled(signups, tasks, letter, spec.getMailSubject()))
                : distributionService.build(signups, spec);
            return planMono.flatMap(plan -> {
                if (plan.byEmail().isEmpty()) {
                    // 没有有效信件时回落第一封/任务默认正文，避免这一晚一封都发不出去
                    return send(signups, subject, body, spec.isHtml(), dedicated, null);
                }
                return sendWithPlan(signups, plan, spec.isHtml(), dedicated);
            });
        });
    }

    /** 发信前预览：有多少人会收到，以及每个人会收到哪一封。 */
    public record DistributionPreview(int total, String mode, List<Assignment> assignments,
                                      List<String> warnings) {
        public record Assignment(String email, String nickname, String school,
                                 int letterIndex, String letterTitle) {}
    }

    /** 生成发信方案预览，不发送任何邮件。 */
    public Mono<DistributionPreview> preview(GoodnightLetter letter) {
        var spec = letter.getSpec();
        if (spec == null) {
            return Mono.just(new DistributionPreview(0, "all", List.of(), List.of("任务配置为空")));
        }
        var enabled = spec.getLetters() == null ? List.<GoodnightLetter.Letter>of()
            : spec.getLetters().stream().filter(l -> l != null && l.isEnabled()).toList();
        var mode = enabled.size() > 1 ? "multi" : "all";
        return Mono.zip(recipients(), setting.get()).flatMap(tuple -> {
            var signups = tuple.getT1();
            var cfg = tuple.getT2();
            boolean shuffled = cfg != null && cfg.isShuffleLetters();
            var rows = new ArrayList<DistributionPreview.Assignment>();
            var warnings = checkPreview(signups.size(), enabled);
            if ("all".equals(mode)) {
                var title = enabled.isEmpty() ? "" : letterTitle(enabled.get(0));
                for (var signup : signups) {
                    rows.add(assignment(signup, 0, title));
                }
                return Mono.just(new DistributionPreview(signups.size(), mode, rows, warnings));
            }
            var planMono = shuffled
                ? orderedLetters(true).flatMap(tasks ->
                    distributionService.buildShuffled(signups, tasks, letter, spec.getMailSubject()))
                : distributionService.build(signups, spec);
            return planMono.map(plan -> {
                for (var signup : signups) {
                    var snapshot = plan.byEmail().get(normalize(signup.getSpec().getEmail()));
                    if (snapshot == null) {
                        rows.add(assignment(signup, 0, "本晚无可用信件"));
                        continue;
                    }
                    if (shuffled) {
                        rows.add(assignment(signup, Math.max(snapshot.poolIndex(), 0), snapshot.subject()));
                        continue;
                    }
                    var index = 0;
                    for (var i = 0; i < enabled.size(); i++) {
                        var one = enabled.get(i);
                        if (sameText(letterTitle(one), snapshot.subject())
                            && sameText(one.getBody(), snapshot.body())) {
                            index = i;
                            break;
                        }
                    }
                    rows.add(assignment(signup, index, letterTitle(enabled.get(index))));
                }
                return new DistributionPreview(signups.size(), mode, rows, warnings);
            });
        });
    }

    /** 发信前检查：把明显会导致发空信/显示异常的问题提前告诉管理员。 */
    private static List<String> checkPreview(int recipients, List<GoodnightLetter.Letter> enabled) {
        var warnings = new ArrayList<String>();
        if (recipients == 0) warnings.add("当前没有可接收的报名者");
        if (enabled.isEmpty()) warnings.add("没有启用的信件");
        for (var i = 0; i < enabled.size(); i++) {
            var one = enabled.get(i);
            var label = "第 " + (i + 1) + " 封";
            if (letterTitle(one).isBlank()) warnings.add(label + "没写标题");
            var body = nz(one.getBody());
            if (body.isBlank()) warnings.add(label + "正文是空的");
            if (body.length() > 100 * 1024) warnings.add(label + "正文超过 100KB，部分邮箱可能显示不全");
            if (!body.contains("{{UNSUB_URL}}")) warnings.add(label + "没有放退订链接占位符");
        }
        return warnings;
    }

    private static DistributionPreview.Assignment assignment(Signup signup, int index, String title) {
        var spec = signup.getSpec();
        return new DistributionPreview.Assignment(
            spec == null ? "" : nz(spec.getEmail()),
            spec == null ? "" : nz(spec.getNickname()),
            spec == null ? "" : nz(spec.getSchool()),
            index, title);
    }

    private static String letterTitle(GoodnightLetter.Letter letter) {
        if (letter.getTitle() != null && !letter.getTitle().isBlank()) return letter.getTitle();
        if (letter.getSubject() != null && !letter.getSubject().isBlank()) return letter.getSubject();
        return "";
    }

    private static boolean sameText(String a, String b) {
        return (a == null ? "" : a).equals(b == null ? "" : b);
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    /** 随机打乱要跨五晚取同一排列：按发送时间固定任务顺序，避免每次列表顺序漂移。 */
    private Mono<List<GoodnightLetter>> orderedLetters(boolean allowCache) {
        if (allowCache) {
            var cached = previewPool.get();
            if (cached != null && cached.expiresAt() > System.currentTimeMillis()) {
                return Mono.just(cached.letters());
            }
        }
        return reactiveClient.listAll(GoodnightLetter.class, null, null)
            .filter(letter -> letter.getSpec() != null && letter.getSpec().isEnabled())
            .sort(Comparator
                .comparing((GoodnightLetter letter) -> nz(letter.getSpec().getSendAt()))
                .thenComparing(letter -> letter.getMetadata() == null ? "" : nz(letter.getMetadata().getName())))
            .collectList()
            .doOnNext(list -> {
                if (allowCache) {
                    previewPool.set(new CachedPool(list, System.currentTimeMillis() + PREVIEW_POOL_TTL_MS));
                }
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
        return send(signups, subject, body, rawHtml, false, unused);
    }

    private Mono<Result> send(List<Signup> signups, String subject, String body,
                              boolean rawHtml, boolean dedicated, Map<String, String> unused) {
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
            ? mailService.sendBatch(signups, title, bodyText, true, dedicated)
            : mailService.sendBatch(signups, title, bodyText, false, dedicated);
        return sendMono
            .flatMap(sendResult -> finish(signups, sendResult.outcomes(),
                sendResult.sent(), sendResult.failed(), "", "", ""));
    }

    /** 按分发计划发信：每封可能主题/正文/署名不同，逐封单独发送。 */
    private Mono<Result> sendWithPlan(List<Signup> signups, ExchangeDistributionService.Plan plan,
                                      boolean rawHtml) {
        return sendWithPlan(signups, plan, rawHtml, false);
    }

    private Mono<Result> sendWithPlan(List<Signup> signups, ExchangeDistributionService.Plan plan,
                                      boolean rawHtml, boolean dedicated) {
        if (signups.isEmpty()) {
            return Mono.just(new Result(0, 0, 0));
        }
        var byEmail = plan.byEmail();
        var outcomes = new LinkedHashMap<String, Boolean>();
        // 预先按邮箱建索引：旧实现在循环里对每位收件人线性扫一遍全部报名，人数多时 O(N²)。
        var signupByEmail = new LinkedHashMap<String, Signup>();
        for (var s : signups) {
            if (s.getSpec() != null && s.getSpec().getEmail() != null) {
                signupByEmail.putIfAbsent(normalize(s.getSpec().getEmail()), s);
            }
        }
        return Mono.defer(() -> Mono.fromCallable(() -> {
                for (var entry : byEmail.entrySet()) {
                    var email = entry.getKey();
                    var snapshot = entry.getValue();
                    var signup = signupByEmail.get(email);
                    if (signup == null) {
                        signup = new Signup();
                    }
                    var subject = snapshot.subject().isBlank()
                        ? "今晚，也祝你晚安 · 全国高校自媒体联盟" : snapshot.subject();
                    var body = snapshot.body();
                    try {
                        var target = signup;
                        var ok = Boolean.TRUE.equals(
                            mailService.sendBatch(List.of(target), subject, body,
                                    rawHtml, dedicated)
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
                        rs.setSchool(spec.getSchool() == null ? "" : spec.getSchool());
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
