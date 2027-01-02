package run.halo.goodnight;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.notification.Reason;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.UserIdentity;

/**
 * 批量发信：给报名者群发晚安邮件。
 *
 * <p>发信链路：优先独立 SMTP（每个校墙用自己的发信邮箱，正文按 HTML 发送），未配置时回退
 * Halo 通知中心。逐封发送并统计成功/失败，单封失败不影响其余。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GoodnightMailService {

    /** ReasonType，与 extensions/notification.yaml 声明一致（回退链路用）。 */
    public static final String MAIL_REASON = "goodnight-mail";
    public static final String MAIL_RAW_REASON = "goodnight-mail-raw";
    static final String RECEIPT_EMAIL_ATTR = "receiptEmail";
    static final Duration SEND_TIMEOUT = Duration.ofSeconds(15);
    /** 补发单封外层超时：须大于「发信前清理最坏 90s + 大邮件 SMTP 150s」，让内层超时先生效，避免外层取消后底层 SMTP 仍在发导致误判重发。 */
    static final Duration RESEND_SINGLE_TIMEOUT = Duration.ofSeconds(260);
    /** 群发节奏：每封之间随机 3–5 秒，避免固定间隔像脚本；最后一封不等待。 */
    static final long SEND_GAP_MIN_MS = 3000;
    static final long SEND_GAP_MAX_MS = 5000;
    /** 动态分批：目标 1 小时发完，每批最多 100 人，批间最多 10 分钟，抖动 ±30 秒。 */
    static final int BATCH_MAX_SIZE = 100;
    static final long BATCH_TARGET_MS = 3_600_000;
    static final long BATCH_GAP_MAX_MS = 600_000;
    static final long BATCH_GAP_JITTER_MS = 30_000;
    static final String DEFAULT_SUBJECT = "今晚，也祝你晚安 · 全国高校自媒体联盟";

    private static final Pattern EMAIL_PATTERN =
        Pattern.compile("^[^@\\s,;]+@[^@\\s,;]+\\.[^@\\s,;]{2,}$");

    // 不用 String.formatted：正文是运营填写的 HTML，里面的 % 会被当成格式符解析
    // （CSS 渐变 0%,#xxx 曾直接抛 FormatFlagsConversionMismatchException）。
    // 用单次扫描的占位符替换，顺带避免正文里出现占位符时被二次替换。
    private static final Pattern MAIL_TOKEN = Pattern.compile("\\{\\{(TITLE|BODY)\\}\\}");
    // 运营正文里的个性化占位符，按收件报名记录逐封替换
    private static final Pattern PERSONAL_TOKEN =
        Pattern.compile("\\{\\{(NAME|SCHOOL|EMAIL|WALL|WISH|UNSUB_URL|UNSUB_TEXT|UNSUB_HINT)\\}\\}");
    private static final String MAIL_TEMPLATE = """
        <div style="max-width:640px;margin:0 auto;padding:8px;background:linear-gradient(180deg,#2b2a5e 0%,#6b4a7a 55%,#c8786a 100%);border-radius:14px;">
          <div style="background:rgba(255,255,255,.97);border-radius:10px;padding:32px 28px;">
            <div style="font-size:12px;letter-spacing:2px;color:#a99bbd;">NUCMA · 晚安计划</div>
            <h2 style="margin:14px 0 18px;font-size:21px;color:#4a3a6a;">{{TITLE}}</h2>
            <div style="margin:0;padding-top:16px;border-top:1px solid #eee;font-size:15px;line-height:1.9;color:#3b3450;">{{BODY}}</div>
            <div style="margin-top:24px;font-size:13px;color:#9a8fae;text-align:right;">—— 全国高校自媒体联盟</div>
          </div>
        </div>
        """;

    private final NotificationCenter notificationCenter;
    private final NotificationReasonEmitter notificationReasonEmitter;
    private final SmtpMailService smtpMailService;
    private final HaloMailService haloMailService;
    private final UnsubscribeService unsubscribeService;
    private final GoodnightSetting setting;

    /**
     * 批量发信结果。
     *
     * @param outcomes 邮箱（小写）→ 是否投递成功。供执行器逐人回写状态，
     *                 避免把发送失败者误标为已发信。整批异常时为空 Map。
     */
    public record SendResult(int sent, int failed, Map<String, Boolean> outcomes) {
        public SendResult(int sent, int failed) {
            this(sent, failed, Map.of());
        }
    }

    /**
     * 给一批报名者发信。subject/body 为本次邮件内容（body 支持 HTML）。
     * 返回成功/失败计数；整批失败也返回结果对象，不抛异常。
     */
    public Mono<SendResult> sendBatch(List<Signup> signups, String subject, String body) {
        return sendBatch(signups, subject, body, false);
    }

    /**
     * 给一批报名者发信。rawHtml=true 时正文按完整 HTML 原样发送，不套信封外壳；
     * 主题仍用于邮件标题（SMTP 必须有标题）。
     */
    public Mono<SendResult> sendBatch(List<Signup> signups, String subject, String body,
                                      boolean rawHtml) {
        return sendBatch(signups, subject, body, rawHtml, false);
    }

    /** 按实际人数算分批：返回批数、每批人数、批间基础休息毫秒数。 */
    static BatchPlan batchPlan(int total) {
        if (total <= 0) return new BatchPlan(0, 0, 0);
        var batches = Math.max(1, (total + BATCH_MAX_SIZE - 1) / BATCH_MAX_SIZE);
        var perBatch = (total + batches - 1) / batches;
        var gap = batches > 1
            ? Math.min(BATCH_GAP_MAX_MS, Math.max(0, (BATCH_TARGET_MS - (long) total * 4000L) / (batches - 1)))
            : 0;
        return new BatchPlan(batches, perBatch, gap);
    }

    record BatchPlan(int batches, int perBatch, long gapMs) {}

    /** 独立 SMTP 未配置时仍保留 Halo 系统邮箱通道；dedicated=true 时绝不回退通知中心模板。 */
    public Mono<SendResult> sendBatch(List<Signup> signups, String subject, String body,
                                      boolean rawHtml, boolean dedicated) {
        return sendBatch(signups, subject, body, rawHtml, dedicated, null);
    }

    /**
     * 批量发信（统一 3–5s 随机间隔，无批间 10 分钟长休息），支持逐封即时回调落库。
     *
     * <p>防双通道重复投递规则：独立 SMTP 或 Halo 系统邮箱只要有一方已配置可用，投递失败/超时一律如实记失败，
     * 不再继续往下一条 SMTP 通道或通知中心盲发（服务器可能已收信只是响应超时，换通道重发会让收件人收到两封）。
     * 仅当 Halo 系统邮箱也未配置可用时，非 dedicated 任务才保留原有通知中心回退。</p>
     *
     * @param onOutcome 每封出结果后立即回调（小写邮箱、是否成功），发生在下一封间隔等待之前
     */
    public Mono<SendResult> sendBatch(List<Signup> signups, String subject, String body,
                                      boolean rawHtml, boolean dedicated,
                                      BiConsumer<String, Boolean> onOutcome) {
        // 按邮箱去重，并记住该邮箱对应的报名信息（学校用于匹配发信账号，称呼用于抬头）
        Map<String, Signup.SignupSpec> emailToSpec = new LinkedHashMap<>();
        for (var s : signups) {
            if (s.getSpec() == null || !isEmail(s.getSpec().getEmail())) {
                continue;
            }
            var email = s.getSpec().getEmail().trim().toLowerCase(java.util.Locale.ROOT);
            emailToSpec.putIfAbsent(email, s.getSpec());
        }
        if (emailToSpec.isEmpty()) {
            return Mono.just(new SendResult(0, 0));
        }
        var bodyText = body == null ? "" : body;
        // 正文标题：只有留空才回退默认，装饰符原样进 HTML（不改动正文）。
        var title = subject == null || subject.isBlank() ? DEFAULT_SUBJECT : subject;
        var mailSubject = MailSubject.sanitizeOrDefault(title);

        var total = emailToSpec.size();
        // 预取 Halo 系统邮件是否已配置：决定两条 SMTP 通道失败后能否安全回落通知中心
        Mono<Boolean> haloConfiguredMono = haloMailService.isConfigured();
        if (haloConfiguredMono == null) haloConfiguredMono = Mono.just(true);

        // 记录每封已完成结果：整批超时/异常时据此保留真实已发数，绝不把已发者全部改写成失败
        Map<String, Boolean> completed = new java.util.concurrent.ConcurrentHashMap<>();
        return haloConfiguredMono.defaultIfEmpty(true).flatMap(haloConfigured ->
            Flux.fromIterable(emailToSpec.entrySet())
            .index()
            .concatMap(item -> {
                var index = item.getT1();
                var entry = item.getT2();
                var email = entry.getKey();
                var spec = entry.getValue();
                var school = spec == null ? null : spec.getSchool();
                // 长批次发送过程中可能有人新退订：发每一封前实时复检，已退订者直接跳过
                Mono<Boolean> unsubMono = unsubscribeService.isUnsubscribed(email);
                if (unsubMono == null) unsubMono = Mono.just(false);
                return unsubMono.defaultIfEmpty(false).flatMap(unsubscribed -> {
                    if (Boolean.TRUE.equals(unsubscribed)) {
                        log.info("跳过发送前已退订的收件人: {}", email);
                        return Mono.empty();
                    }
                    return setting.get()
                    .flatMap(cfg -> unsubscribeService.unsubscribeUrl(email, cfg.getSiteBaseUrl())
                        .map(url -> new String[]{url, nz(cfg.getUnsubscribeMailText()), nz(cfg.getUnsubscribeHint())}))
                    .defaultIfEmpty(new String[]{"", "", ""})
                    .flatMap(pair -> {
                        var personalized = personalize(bodyText, spec, pair[0], pair[1], pair.length > 2 ? pair[2] : "");
                        var html = rawHtml ? personalized : wrapHtml(title, personalized);
                        return smtpMailService.sendOne(email, mailSubject, html, school)
                            .flatMap(smtpOutcome -> {
                                if (smtpOutcome.delivered()) {
                                    return Mono.just(true);
                                }
                                // 结果未知（超时/发送中断）：服务器可能已收信，绝不换 Halo 邮箱或通知中心重发
                                if (!smtpOutcome.fallbackAllowed()) {
                                    log.warn("独立 SMTP 发信结果未知（{}），不回退其它通道以避免重复投递", email);
                                    return Mono.just(false);
                                }
                                // 未配置或确认未投递：尝试 Halo「系统 → 邮件」原样 SMTP
                                return haloMailService.send(email, mailSubject, html)
                                    .flatMap(haloOutcome -> {
                                        if (haloOutcome.delivered()) {
                                            return Mono.just(true);
                                        }
                                        if (!haloOutcome.fallbackAllowed()) {
                                            log.warn("Halo 邮箱发信结果未知（{}），不回落通知中心以避免重复投递", email);
                                            return Mono.just(false);
                                        }
                                        // Halo 系统邮箱已配置却投递失败：绝不换通知中心重发，如实记失败供补发
                                        if (dedicated || haloConfigured) {
                                            return Mono.just(false);
                                        }
                                        // 两条 SMTP 均未配置/确认未投递：保留原通知中心兜底
                                        return emitOne(email, mailSubject, personalized, rawHtml)
                                            .thenReturn(true)
                                            .onErrorResume(error -> {
                                                log.warn("晚安邮件派发失败（{}）: {}", email, error.toString());
                                                return Mono.just(false);
                                            });
                                    });
                            })
                            .onErrorResume(error -> {
                                log.warn("晚安邮件派发失败（{}）: {}", email, error.toString());
                                return Mono.just(false);
                            })
                            .map(ok -> Map.entry(email, Boolean.TRUE.equals(ok)));
                    })
                    .doOnNext(outcome -> {
                        if (onOutcome != null) {
                            try {
                                onOutcome.accept(outcome.getKey(), Boolean.TRUE.equals(outcome.getValue()));
                            } catch (RuntimeException e) {
                                log.warn("逐封状态回写回调异常（{}）: {}", email, e.toString());
                            }
                        }
                    })
                    .flatMap(outcome -> {
                        if (index >= total - 1) return Mono.just(outcome);
                        long gap = ThreadLocalRandom.current()
                            .nextLong(SEND_GAP_MIN_MS, SEND_GAP_MAX_MS + 1);
                        return Mono.delay(Duration.ofMillis(gap)).thenReturn(outcome);
                    });
                });
            })
            .doOnNext(outcome -> completed.put(outcome.getKey(), Boolean.TRUE.equals(outcome.getValue())))
            .collectMap(Map.Entry::getKey, Map.Entry::getValue)
            .map(outcomes -> {
                int sent = 0;
                int failed = 0;
                for (var ok : outcomes.values()) {
                    if (Boolean.TRUE.equals(ok)) {
                        sent++;
                    } else {
                        failed++;
                    }
                }
                return new SendResult(sent, failed, outcomes);
            }))
            .subscribeOn(Schedulers.boundedElastic())
            // HALO-210：内层整批超时略小于 reconciler 7h 外层，避免底层仍在发送时外层先超时误判；
            // 超大名单分片仍为后续架构改造项
            .timeout(Duration.ofMinutes(410))
            .onErrorResume(error -> {
                log.warn("批量发信超时或异常中断，保留已完成结果: {}", error.toString());
                Map<String, Boolean> outcomes = new LinkedHashMap<>();
                int sent = 0;
                int failed = 0;
                for (var email : emailToSpec.keySet()) {
                    Boolean ok = completed.get(email);
                    if (ok == null) {
                        outcomes.put(email, false);
                        failed++;
                    } else {
                        outcomes.put(email, ok);
                        if (ok) sent++; else failed++;
                    }
                }
                return Mono.just(new SendResult(sent, failed, outcomes));
            });
    }

    /** 供补发前检查：独立 SMTP 或 Halo 系统邮箱任一配置了可用发信账号即可。 */
    public Mono<Boolean> hasDirectMailChannel() {
        Mono<Boolean> s = smtpMailService.isAvailable();
        if (s == null) s = Mono.just(false);
        Mono<Boolean> h = haloMailService.isConfigured();
        if (h == null) h = Mono.just(false);
        return Mono.zip(s.defaultIfEmpty(false), h.defaultIfEmpty(false))
            .map(t -> Boolean.TRUE.equals(t.getT1()) || Boolean.TRUE.equals(t.getT2()));
    }

    /**
     * 补发专用单封投递：只走已配置的 SMTP 原样通道（独立 SMTP 优先，其次 Halo 系统邮箱），
     * 绝不回落通知中心模板、也不在两条 SMTP 之间连环重试，失败原因如实返回用于界面展示。
     */
    /** 补发单封投递（带完整 SignupSpec，保留昵称/学校/寄语等占位符替换）。 */
    public Mono<SmtpMailService.DeliveryResult> sendOneForResend(Signup signup, String subject,
                                                String body, boolean rawHtml) {
        var spec = signup.getSpec();
        var email = spec.getEmail().trim().toLowerCase(java.util.Locale.ROOT);
        var school = spec.getSchool();
        var bodyText = body == null ? "" : body;
        var title = subject == null || subject.isBlank() ? DEFAULT_SUBJECT : subject;
        var mailSubject = MailSubject.sanitizeOrDefault(title);
        return hasDirectMailChannel().flatMap(anyAvailable -> {
            if (!Boolean.TRUE.equals(anyAvailable)) {
                return Mono.just(new SmtpMailService.DeliveryResult(false, "独立 SMTP 与 Halo 系统邮箱均未配置可用发信账号"));
            }
            return setting.get()
                .flatMap(cfg -> unsubscribeService.unsubscribeUrl(email, cfg.getSiteBaseUrl())
                    .map(url -> new String[]{url, nz(cfg.getUnsubscribeMailText()), nz(cfg.getUnsubscribeHint())}))
                .defaultIfEmpty(new String[]{"", "", ""})
                .flatMap(pair -> {
                    var personalized = personalize(bodyText, spec, pair[0], pair[1], pair[2]);
                    var html = rawHtml ? personalized : wrapHtml(title, personalized);
                    return deliverViaSmtpChannels(email, school, mailSubject, html);
                });
        }).timeout(RESEND_SINGLE_TIMEOUT).onErrorResume(error -> Mono.just(new SmtpMailService.DeliveryResult(
            false, error.getMessage() == null ? error.toString() : error.getMessage())));
    }

    private Mono<SmtpMailService.DeliveryResult> deliverViaSmtpChannels(String email, String school,
                                                       String mailSubject, String html) {
        Mono<Boolean> sAvail = smtpMailService.isAvailable();
        if (sAvail == null) sAvail = Mono.just(false);
        return sAvail.defaultIfEmpty(false).flatMap(smtpReady -> {
            Mono<SmtpMailService.DeliveryResult> viaHalo = haloMailService.send(email, mailSubject, html)
                .map(haloOutcome -> haloOutcome.delivered()
                    ? new SmtpMailService.DeliveryResult(true, "")
                    : new SmtpMailService.DeliveryResult(false,
                        haloOutcome == MailOutcome.UNKNOWN
                            ? "Halo 系统邮箱发信结果未知（服务器可能已收信，请先核对收件箱再决定是否补发）"
                            : "Halo 系统邮箱投递失败（确认未投递，可重试补发）"))
                .onErrorResume(e -> Mono.just(new SmtpMailService.DeliveryResult(false, briefErr(e))));
            if (!Boolean.TRUE.equals(smtpReady)) {
                return viaHalo;
            }
            return smtpMailService.sendOne(email, mailSubject, html, school)
                .flatMap(smtpOutcome -> {
                    if (smtpOutcome.delivered()) {
                        return Mono.just(new SmtpMailService.DeliveryResult(true, ""));
                    }
                    if (!smtpOutcome.fallbackAllowed()) {
                        return Mono.just(new SmtpMailService.DeliveryResult(false,
                            "独立 SMTP 发信结果未知（服务器可能已收信，请先核对收件箱再决定是否补发）"));
                    }
                    // 独立 SMTP 未配置或确认未投递：安全回退 Halo 系统邮箱
                    return viaHalo.map(result -> result.success() ? result
                        : new SmtpMailService.DeliveryResult(false,
                            "独立 SMTP 投递失败（确认未投递），Halo 系统邮箱也未投递成功"));
                })
                .onErrorResume(e -> Mono.just(new SmtpMailService.DeliveryResult(false, briefErr(e))));
        });
    }

    private static String briefErr(Throwable e) {
        var m = e.getMessage() == null ? e.toString() : e.getMessage();
        return m.length() > 200 ? m.substring(0, 200) : m;
    }


    /** 把后台填写的正文包装成完整 HTML 邮件；正文本身即为 HTML，原样保留。 */
    static String wrapHtml(String title, String body) {
        var out = new StringBuilder(MAIL_TEMPLATE.length() + (body == null ? 0 : body.length()));
        var matcher = MAIL_TOKEN.matcher(MAIL_TEMPLATE);
        while (matcher.find()) {
            var replacement = "TITLE".equals(matcher.group(1))
                ? escapeHtml(title)
                : (body == null ? "" : body);
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String escapeHtml(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;");
    }

    /** 按报名记录替换运营正文里的个性化占位符（无退订链接，兼容旧调用/测试）。 */
    static String personalize(String body, Signup.SignupSpec spec) {
        return personalize(body, spec, "", "", "");
    }

    /** 四参兼容重载（无提示文案）。 */
    static String personalize(String body, Signup.SignupSpec spec,
                              String unsubscribeUrl, String unsubscribeText) {
        return personalize(body, spec, unsubscribeUrl, unsubscribeText, "");
    }

    /** 按报名记录替换个性化占位符；退订链接与文案按当前收件人注入。 */
    static String personalize(String body, Signup.SignupSpec spec,
                              String unsubscribeUrl, String unsubscribeText, String unsubscribeHint) {
        if (body == null) {
            return "";
        }
        var name = spec == null ? "" : nz(spec.getNickname());
        var school = spec == null ? "" : nz(spec.getSchool());
        var email = spec == null ? "" : nz(spec.getEmail());
        var wall = spec == null ? "" : nz(spec.getWall());
        var wish = spec == null ? "" : nz(spec.getWish());
        var out = new StringBuilder(body.length());
        var matcher = PERSONAL_TOKEN.matcher(body);
        while (matcher.find()) {
            var value = switch (matcher.group(1)) {
                case "NAME" -> name;
                case "SCHOOL" -> school;
                case "EMAIL" -> email;
                case "WALL" -> wall;
                case "WISH" -> wish;
                // 退订链接本身是 URL，不做 HTML 转义（& 在 href 里合法且 QQ 邮箱可识别）
                case "UNSUB_URL" -> unsubscribeUrl;
                case "UNSUB_TEXT" -> escapeHtml(nz(unsubscribeText));
                case "UNSUB_HINT" -> escapeHtml(nz(unsubscribeHint));
                default -> "";
            };
            var rendered = "UNSUB_URL".equals(matcher.group(1)) ? value : escapeHtml(value);
            matcher.appendReplacement(out, Matcher.quoteReplacement(rendered));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    /** 回退链路：Halo 通知中心。rawHtml=true 走原样模板（不套信封、不转义），否则走普通信封模板。 */
    private Mono<Void> emitOne(String email, String title, String body, boolean rawHtml) {
        // 最后一道保护：调用方通常已净化并兜底，这里再兜一次，保证 title 与 mailSubject 同值且非空
        var safeTitle = MailSubject.sanitizeOrDefault(title);
        var reasonType = rawHtml ? MAIL_RAW_REASON : MAIL_REASON;
        var interest = new Subscription.InterestReason();
        interest.setReasonType(reasonType);
        interest.setExpression("props.%s == '%s'".formatted(
            RECEIPT_EMAIL_ATTR, email.replace("'", "''")));
        var subscriber = new Subscription.Subscriber();
        subscriber.setName(UserIdentity.anonymousWithEmail(email).name());

        var subject = Reason.Subject.builder()
            .apiVersion("goodnight.plugin.halo.run/v1alpha1")
            .kind("Signup")
            .name("goodnight-mail-" + email)
            .title(safeTitle)
            .build();
        Map<String, Object> attributes = new java.util.HashMap<>();
        attributes.put(RECEIPT_EMAIL_ATTR, email);
        attributes.put("email", email);
        attributes.put("mailSubject", safeTitle);
        attributes.put("mailBody", body);

        return notificationCenter.subscribe(subscriber, interest)
            .then(notificationReasonEmitter.emit(reasonType, builder -> builder
                .author(UserIdentity.anonymousWithEmail(email))
                .subject(subject)
                .attributes(attributes)))
            .then();
    }

    /**
     * 按指定任务的完整内容发一封测试邮件到运营填的邮箱，用于核对主题/正文/HTML 模式是否设置到位。
     * rawHtml=true 时正文原样发送，不套信封外壳。
     */
    public Mono<Boolean> sendLetterTest(String email, String school, String subject,
                                        String body, boolean rawHtml) {
        return sendLetterTest(email, school, null, subject, body, rawHtml);
    }

    /**
     * 同上，testName 用于预览 {{NAME}} 抬头；留空时用「同学」。
     */
    public Mono<Boolean> sendLetterTest(String email, String school, String testName,
                                        String subject, String body, boolean rawHtml) {
        return sendLetterTest(email, school, testName, subject, body, rawHtml, false);
    }

    /** dedicated=true 时只用独立 SMTP，发不出去直接返回 false，不静默改走 Halo 模板。 */
    public Mono<Boolean> sendLetterTest(String email, String school, String testName,
                                        String subject, String body, boolean rawHtml,
                                        boolean dedicated) {
        if (!isEmail(email)) {
            return Mono.just(false);
        }
        var to = email.trim().toLowerCase();
        // 正文标题留原样进 HTML；邮件主题先净化再判空回退（同 sendBatch，避免空主题发出）
        var title = subject == null || subject.isBlank() ? DEFAULT_SUBJECT : subject;
        var mailSubject = MailSubject.sanitizeOrDefault(title);
        var spec = new Signup.SignupSpec();
        spec.setEmail(to);
        spec.setSchool(school);
        spec.setNickname(testName == null || testName.isBlank() ? "同学" : testName.trim());
        // 测试邮件也走真实占位符替换，管理员能直接看到退订链接/文案是否正常。
        return setting.get()
            .flatMap(cfg -> unsubscribeService.unsubscribeUrl(to, cfg.getSiteBaseUrl())
                .defaultIfEmpty("")
                .map(url -> new String[]{url, nz(cfg.getUnsubscribeMailText()), nz(cfg.getUnsubscribeHint())}))
            .defaultIfEmpty(new String[]{"", "", ""})
            .flatMap(unsub -> {
                var content = personalize(body == null ? "" : body, spec,
                    unsub[0], unsub[1], unsub[2]);
                var html = rawHtml ? content : wrapHtml(title, content);
                return smtpMailService.sendOne(to, mailSubject, html, school)
                    .flatMap(smtpOutcome -> {
                        if (smtpOutcome.delivered()) {
                            return Mono.just(true);
                        }
                        if (!smtpOutcome.fallbackAllowed()) {
                            return Mono.just(false);
                        }
                        // 与正式群发保持同一条链路：独立 SMTP 未配置/确认未投递时，复用 Halo「系统 → 邮件」
                        return haloMailService.send(to, mailSubject, html)
                            .flatMap(haloOutcome -> {
                                if (haloOutcome.delivered()) {
                                    return Mono.just(true);
                                }
                                if (!haloOutcome.fallbackAllowed() || dedicated) {
                                    return Mono.just(false);
                                }
                                return emitOne(to, mailSubject, content, rawHtml)
                                    .subscribeOn(Schedulers.boundedElastic())
                                    .timeout(SEND_TIMEOUT)
                                    .thenReturn(true)
                                    .onErrorResume(error -> {
                                        log.warn("定时信测试邮件派发失败: {}", error.toString());
                                        return Mono.just(false);
                                    });
                            });
                    });
            })
            .onErrorResume(error -> {
                log.warn("定时信测试邮件派发失败: {}", error.toString());
                return Mono.just(false);
            });
    }

    /** 发测试邮件：优先独立 SMTP。 */
    public Mono<Boolean> sendTest(String email, String school) {
        if (!isEmail(email)) {
            return Mono.just(false);
        }
        var to = email.trim().toLowerCase();
        var html = wrapHtml("测试邮件", "<p>这是一封测试邮件，收到即表示发信配置正常。</p>");
        return smtpMailService.sendOne(to, "晚安计划 · 测试邮件", html, school)
            .flatMap(smtpOutcome -> {
                if (smtpOutcome.delivered()) {
                    return Mono.just(true);
                }
                if (!smtpOutcome.fallbackAllowed()) {
                    return Mono.just(false);
                }
                // 与群发一致：独立 SMTP 未配置/确认未投递时改走 Halo 系统邮件配置原样发 HTML
                return haloMailService.send(to, "晚安计划 · 测试邮件", html)
                    .flatMap(haloOutcome -> {
                        if (haloOutcome.delivered()) {
                            return Mono.just(true);
                        }
                        if (!haloOutcome.fallbackAllowed()) {
                            return Mono.just(false);
                        }
                        return emitOne(to, "晚安计划 · 测试邮件", "这是一封来自「晚安计划」插件的测试邮件，收到即表示邮件配置正常。", false)
                            .subscribeOn(Schedulers.boundedElastic())
                            .timeout(SEND_TIMEOUT)
                            .thenReturn(true)
                            .onErrorResume(error -> {
                                log.warn("晚安测试邮件派发失败: {}", error.toString());
                                return Mono.just(false);
                            });
                    });
            })
            .onErrorResume(error -> {
                log.warn("晚安测试邮件派发失败: {}", error.toString());
                return Mono.just(false);
            });
    }

    private static boolean isEmail(String value) {
        return value != null && EMAIL_PATTERN.matcher(value.trim()).matches();
    }
}
